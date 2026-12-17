// SPDX-License-Identifier: GPL-3.0-or-later
package com.reverie.paint.core

import android.content.Context
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.reverie.paint.model.BrushSensor
import com.reverie.paint.model.CurvePoint
import com.reverie.paint.model.DynamicOptionConfig
import org.json.JSONArray
import org.json.JSONObject

/** Pigment settings of one brush. */
data class PigmentSettings(
    /** null = not chosen yet: on for Dulling brushes, off for Smearing brushes. */
    val on: Boolean? = null,
    /** 0..4, index into [PigmentMixing.BRIGHTNESS_LEVELS]. */
    val brightness: Int = 0,
    /** How strongly the brush paint counts in the mix, 0..1. */
    val wetness: Float = 1f,
    /** 0..1 slider; the engine maps it to Ink Studio's mixing strength 0.35..1. */
    val richness: Float = 1f,
    val wetnessDynamics: DynamicOptionConfig = DynamicOptionConfig(optionKey = "PigmentWetness"),
    val richnessDynamics: DynamicOptionConfig = DynamicOptionConfig(optionKey = "PigmentRichness"),
    /** 0..1: how fast the brush picks up canvas colour and gets dirty (0 = stays clean). */
    val dirtiness: Float = 0f,
    /** On: every stroke starts with the main colour. Off: a stroke starts with the colour the brush has become. */
    val preserveLoaded: Boolean = true,
    /** Test switch: mixing falls back to a plain blend on nearly transparent pixels. */
    val alphaFade: Boolean = false,
    val dirtinessDynamics: DynamicOptionConfig = DynamicOptionConfig(optionKey = "PigmentDirtiness"),
)

/** Pigment mixing for the Color Smudge engine, saved per brush. */
object PigmentMixing {
    private const val PREFS = "pigment_mixing"
    private const val KEY_SETTINGS = "settings_v3"
    private const val KEY_OLD_ENABLED = "brushes"
    private const val CURVE_SAMPLES = 33

    /** Brightness steps: how far each blend moves towards the average luminance of its two colours. */
    val BRIGHTNESS_LEVELS = floatArrayOf(0f, 0.05f, 0.10f, 0.18f, 0.25f)

    private var settings by mutableStateOf<Map<String, PigmentSettings>>(emptyMap())
    private var currentId: String? = null
    private var currentDulling = false
    private var brushRgb: Int = 0x01000000 // bit 24 set = colour unknown

    @Volatile
    private var pressureActive = false

    /** False when the library is missing or the hook could not be installed. */
    var available by mutableStateOf(true)
        private set

    private val loaded: Boolean by lazy {
        try {
            System.loadLibrary("reverie_pigment")
            true
        } catch (e: UnsatisfiedLinkError) {
            Log.w("PigmentMixing", "libreverie_pigment not available", e)
            false
        }
    }

    fun settingsFor(brushId: String?): PigmentSettings = settings[brushId] ?: PigmentSettings()

    /** Whether pigment mixing is on for this brush, given its smudge mode (Dulling = on by default). */
    fun isOn(brushId: String?, dulling: Boolean): Boolean = settingsFor(brushId).on ?: dulling

    /** Call once the Krita libraries are loaded. */
    fun onEngineLoaded(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val loadedSettings = HashMap<String, PigmentSettings>()
        prefs.getStringSet(KEY_OLD_ENABLED, emptySet())?.forEach {
            loadedSettings[it] = PigmentSettings(on = true)
        }
        prefs.getString(KEY_SETTINGS, null)?.let { text ->
            try {
                val root = JSONObject(text)
                for (id in root.keys()) loadedSettings[id] = decode(root.getJSONObject(id))
            } catch (e: Exception) {
                Log.w("PigmentMixing", "could not read saved settings", e)
            }
        }
        settings = loadedSettings
        push()
    }

    /** Call whenever another brush becomes the current one. */
    fun selectBrush(brushId: String?) {
        if (brushId != currentId && loaded) PigmentNative.nativeCleanBrush() // a different brush starts clean
        currentId = brushId
        push()
    }

    /** Call whenever the current brush switches between Smearing (false) and Dulling (true). */
    fun setDulling(dulling: Boolean) {
        currentDulling = dulling
        push()
    }

    /** Call whenever the brush colour changes; [hex] looks like "#RRGGBB". */
    fun setBrushColor(hex: String) {
        brushRgb = try {
            android.graphics.Color.parseColor(hex) and 0xFFFFFF
        } catch (e: IllegalArgumentException) {
            0x01000000
        }
        push()
    }

    /** Call when a new stroke begins, before its first dab. */
    fun onStrokeStart() {
        if (loaded && available) PigmentNative.nativeStrokeStart()
    }

    /** Latest pen pressure, called from the stroke input path just before dabs are painted. */
    fun onPressure(pressure: Float) {
        if (pressureActive) PigmentNative.nativeSetPressure(pressure)
    }

    fun update(context: Context, brushId: String, change: (PigmentSettings) -> PigmentSettings) {
        settings = settings + (brushId to change(settingsFor(brushId)))
        val root = JSONObject()
        for ((id, s) in settings) root.put(id, encode(s))
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_SETTINGS, root.toString()).apply()
        push()
    }

    /** 0 blend calls seen, 1 mixed, 2 other colour format, 3 other blend mode, 4 locked channels. */
    fun stat(which: Int): Long = if (loaded && available) PigmentNative.nativeStat(which) else 0L

    /** Colour format and blend mode names of the first blend call that was not mixed. */
    fun rejectedNames(): Pair<String, String> {
        fun unpack(v: Long) = (0 until 8).map { ((v shr (8 * it)) and 0xff).toInt() }
            .takeWhile { it != 0 }.map { it.toChar() }.joinToString("")
        if (!loaded || !available) return "-" to "-"
        return unpack(PigmentNative.nativeStat(5)).ifEmpty { "-" } to unpack(PigmentNative.nativeStat(6)).ifEmpty { "-" }
    }

    private fun curveOf(dyn: DynamicOptionConfig): FloatArray? =
        if (dyn.enabled && dyn.sensorId == BrushSensor.PRESSURE.id) {
            FloatArray(CURVE_SAMPLES) { dyn.evaluate(it / (CURVE_SAMPLES - 1f)) }
        } else {
            null
        }

    private fun push() {
        if (!loaded) {
            available = false
            return
        }
        val s = settingsFor(currentId)
        val on = s.on ?: currentDulling
        val curveWet = if (on) curveOf(s.wetnessDynamics) else null
        val curveRich = if (on) curveOf(s.richnessDynamics) else null
        val curveDirt = if (on) curveOf(s.dirtinessDynamics) else null
        pressureActive = curveWet != null || curveRich != null || curveDirt != null
        available = PigmentNative.nativeSetParams(
            if (on) 1 else 0,
            BRIGHTNESS_LEVELS[s.brightness.coerceIn(0, 4)],
            s.wetness.coerceIn(0f, 1f),
            s.richness.coerceIn(0f, 1f),
            s.dirtiness.coerceIn(0f, 1f),
            s.preserveLoaded,
            s.alphaFade,
            curveWet,
            curveRich,
            curveDirt,
            brushRgb,
        )
    }

    private fun encodeDyn(d: DynamicOptionConfig) = JSONObject()
        .put("on", d.enabled)
        .put("sensor", d.sensorId)
        .put("strength", d.strength.toDouble())
        .put(
            "points",
            JSONArray().also { arr ->
                d.points.forEach { arr.put(JSONArray().put(it.x.toDouble()).put(it.y.toDouble())) }
            },
        )

    private fun decodeDyn(d: JSONObject?, base: DynamicOptionConfig): DynamicOptionConfig {
        if (d == null) return base
        val pts = d.optJSONArray("points")?.let { arr ->
            (0 until arr.length()).map {
                CurvePoint(arr.getJSONArray(it).getDouble(0).toFloat(), arr.getJSONArray(it).getDouble(1).toFloat())
            }
        }
        return base.copy(
            enabled = d.optBoolean("on"),
            sensorId = d.optString("sensor", base.sensorId),
            strength = d.optDouble("strength", 1.0).toFloat(),
            points = if (pts.isNullOrEmpty()) base.points else pts,
        )
    }

    private fun encode(s: PigmentSettings): JSONObject {
        val o = JSONObject()
        s.on?.let { o.put("on", it) }
        return o
            .put("brightness", s.brightness)
            .put("wetness", s.wetness.toDouble())
            .put("richness", s.richness.toDouble())
            .put("dynWet", encodeDyn(s.wetnessDynamics))
            .put("dynRich", encodeDyn(s.richnessDynamics))
            .put("dirt", s.dirtiness.toDouble())
            .put("preserve", s.preserveLoaded)
            .put("alphaFade", s.alphaFade)
            .put("dynDirt", encodeDyn(s.dirtinessDynamics))
    }

    private fun decode(o: JSONObject): PigmentSettings {
        val base = PigmentSettings()
        // Earlier builds saved "ink" or "on" for the switch; "off" was only the default then, so only "on" is kept.
        val explicitOn = if (o.optBoolean("ink") || o.optBoolean("on")) true else null
        val richness = when {
            o.has("richness") -> o.optDouble("richness", 1.0).toFloat()
            // The earlier Mixing slider ran 0..1 and now maps to 0.35..1.
            o.has("mixing") -> ((o.optDouble("mixing", 1.0).toFloat() - 0.35f) / 0.65f)
            else -> 1f
        }
        return base.copy(
            on = explicitOn,
            brightness = o.optInt("brightness", 0),
            wetness = (if (o.has("wetness")) o.optDouble("wetness", 1.0) else o.optDouble("intensity", 1.0)).toFloat().coerceIn(0f, 1f),
            richness = richness.coerceIn(0f, 1f),
            wetnessDynamics = decodeDyn(o.optJSONObject("dynWet") ?: o.optJSONObject("dyn"), base.wetnessDynamics),
            richnessDynamics = decodeDyn(o.optJSONObject("dynRich"), base.richnessDynamics),
            dirtiness = o.optDouble("dirt", 0.0).toFloat().coerceIn(0f, 1f),
            preserveLoaded = o.optBoolean("preserve", true),
            alphaFade = o.optBoolean("alphaFade", false),
            dirtinessDynamics = decodeDyn(o.optJSONObject("dynDirt"), base.dirtinessDynamics),
        )
    }
}
