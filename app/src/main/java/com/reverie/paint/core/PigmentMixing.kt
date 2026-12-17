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
    /** Ink Studio's mixing model. At most one of [ink] and [mypaint] is on. */
    val ink: Boolean = false,
    /** libmypaint's pigment mixing. */
    val mypaint: Boolean = false,
    /** 0..4, index into [PigmentMixing.BRIGHTNESS_LEVELS] (Ink Studio only). */
    val brightness: Int = 0,
    /** How strongly the brush paint counts in the mix, 0..1 (Ink Studio only). */
    val intensity: Float = 1f,
    /** Ink Studio's own strength: 1 = pigment mixing, 0 = plain blend. */
    val mixing: Float = 1f,
    /** How much mixing fades to a plain blend where the canvas is nearly transparent. */
    val alphaFade: Float = 1f,
    /** How pen pressure changes the intensity. */
    val dynamics: DynamicOptionConfig = DynamicOptionConfig(optionKey = "PigmentStrength"),
)

/** Pigment mixing for the Color Smudge engine, saved per brush. */
object PigmentMixing {
    private const val PREFS = "pigment_mixing"
    private const val KEY_SETTINGS = "settings_v3"
    private const val KEY_OLD_ENABLED = "brushes"
    private const val CURVE_SAMPLES = 33

    /** Brightness steps: how far each blend's OKLCH lightness moves towards the average lightness of the two colours. */
    val BRIGHTNESS_LEVELS = floatArrayOf(0f, 0.12f, 0.24f, 0.38f, 0.5f)

    private var settings by mutableStateOf<Map<String, PigmentSettings>>(emptyMap())
    private var currentId: String? = null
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

    /** Call once the Krita libraries are loaded. */
    fun onEngineLoaded(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val loadedSettings = HashMap<String, PigmentSettings>()
        // Brushes switched on by the first build keep working (they now use Ink Studio's model).
        prefs.getStringSet(KEY_OLD_ENABLED, emptySet())?.forEach {
            loadedSettings[it] = PigmentSettings(ink = true)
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
        currentId = brushId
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

    private fun push() {
        if (!loaded) {
            available = false
            return
        }
        val s = settingsFor(currentId)
        val dyn = s.dynamics
        val usePressure = s.ink && dyn.enabled && dyn.sensorId == BrushSensor.PRESSURE.id
        val curve = if (usePressure) FloatArray(CURVE_SAMPLES) { dyn.evaluate(it / (CURVE_SAMPLES - 1f)) } else null
        pressureActive = usePressure
        available = PigmentNative.nativeSetParams(
            if (s.mypaint) 2 else if (s.ink) 1 else 0,
            BRIGHTNESS_LEVELS[s.brightness.coerceIn(0, 4)],
            s.intensity.coerceIn(0f, 1f),
            s.mixing.coerceIn(0f, 1f),
            s.alphaFade.coerceIn(0f, 1f),
            curve,
            brushRgb,
        )
    }

    private fun encode(s: PigmentSettings) = JSONObject()
        .put("ink", s.ink)
        .put("mypaint", s.mypaint)
        .put("brightness", s.brightness)
        .put("intensity", s.intensity.toDouble())
        .put("mixing", s.mixing.toDouble())
        .put("alphaFade", s.alphaFade.toDouble())
        .put(
            "dyn",
            JSONObject()
                .put("on", s.dynamics.enabled)
                .put("sensor", s.dynamics.sensorId)
                .put("strength", s.dynamics.strength.toDouble())
                .put(
                    "points",
                    JSONArray().also { arr ->
                        s.dynamics.points.forEach { arr.put(JSONArray().put(it.x.toDouble()).put(it.y.toDouble())) }
                    },
                ),
        )

    private fun decode(o: JSONObject): PigmentSettings {
        val base = PigmentSettings()
        // Earlier builds saved the removed spectral.js switch as "on"; those brushes now use Ink Studio.
        val ink = o.optBoolean("ink") || o.optBoolean("on")
        val d = o.optJSONObject("dyn")
        val pts = d?.optJSONArray("points")?.let { arr ->
            (0 until arr.length()).map {
                CurvePoint(arr.getJSONArray(it).getDouble(0).toFloat(), arr.getJSONArray(it).getDouble(1).toFloat())
            }
        }
        return base.copy(
            ink = ink,
            mypaint = o.optBoolean("mypaint") && !ink,
            brightness = o.optInt("brightness", 0),
            intensity = o.optDouble("intensity", 1.0).toFloat().coerceIn(0f, 1f),
            mixing = o.optDouble("mixing", 1.0).toFloat(),
            alphaFade = o.optDouble("alphaFade", 1.0).toFloat(),
            dynamics = if (d == null) {
                base.dynamics
            } else {
                base.dynamics.copy(
                    enabled = d.optBoolean("on"),
                    sensorId = d.optString("sensor", base.dynamics.sensorId),
                    strength = d.optDouble("strength", 1.0).toFloat(),
                    points = if (pts.isNullOrEmpty()) base.dynamics.points else pts,
                )
            },
        )
    }
}
