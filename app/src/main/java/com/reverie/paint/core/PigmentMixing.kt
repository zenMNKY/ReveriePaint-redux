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
    val dirtinessDynamics: DynamicOptionConfig = DynamicOptionConfig(optionKey = "PigmentDirtiness"),
    /**
     * With the Dirty Brush dynamics on: at high values of the sensor (pressure, tilt, rotation, ...) the brush
     * deposits the colour it is loaded with (the main colour, or the colour it carried with Clean Reload off).
     * Off: the dynamics only change how strongly the brush gets dirty.
     */
    val depositLoaded: Boolean = false,
)

/** Pigment mixing for the Color Smudge engine, saved per brush. */
object PigmentMixing {
    private const val PREFS = "pigment_mixing"
    private const val KEY_SETTINGS = "settings_v3"
    private const val KEY_OLD_ENABLED = "brushes"
    private const val KEY_EDGE = "edge_fix_v2" // the first version of this setting was a test switch; start from on
    private const val KEY_EDGE_STATE = "edge_fix_state" // 0 untested, 1 trying, 2 worked, 3 crashed

    /** Brightness steps: how far each blend moves towards the average luminance of its two colours. */
    val BRIGHTNESS_LEVELS = floatArrayOf(0f, 0.05f, 0.10f, 0.18f, 0.25f)

    private var settings by mutableStateOf<Map<String, PigmentSettings>>(emptyMap())
    private var currentId: String? = null
    private var currentDulling = false
    private var brushRgb: Int = 0x01000000 // bit 24 set = colour unknown

    private var appContext: Context? = null
    private var edgeState = 0
    private var strokesSeen = 0

    /** Linear-light soft edges and new smudge engine support (all brushes). */
    var edgeFixEnabled by mutableStateOf(true)
        private set

    /** The edge fix switched itself off because the app did not survive a stroke with it. */
    var edgeFixBlocked by mutableStateOf(false)
        private set

    // Motion of the current stroke, for the speed, angle, distance, fade and time sensors.
    private var strokeNs = 0L
    private var prevNs = 0L
    private var prevX = 0f
    private var prevY = 0f
    private var distance = 0f
    private var speed = 0f
    private var angle = 0f
    private var fuzzyStroke = 0.5f
    private val random = java.util.Random()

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

    /** Shows the blend-call report in Brush Studio and records it. Off in releases; turn on to debug the hook. */
    const val SHOW_DIAGNOSTICS = false

    fun settingsFor(brushId: String?): PigmentSettings = settings[brushId] ?: PigmentSettings()

    private fun changeCurrent(change: (PigmentSettings) -> PigmentSettings): PigmentSettings? {
        val context = appContext ?: return null
        val id = currentId ?: return null
        update(context, id, change)
        return settingsFor(id)
    }

    private fun stepped(value: Float, delta: Float) = (Math.round((value + delta) * 100f) / 100f).coerceIn(0f, 1f)

    /** Hotkeys: step a setting of the current brush by [delta]. Return the new value (0..1), or null without a brush. */
    fun stepWetness(delta: Float): Float? = changeCurrent { it.copy(wetness = stepped(it.wetness, delta)) }?.wetness

    fun stepRichness(delta: Float): Float? = changeCurrent { it.copy(richness = stepped(it.richness, delta)) }?.richness

    fun stepDirtiness(delta: Float): Float? = changeCurrent { it.copy(dirtiness = stepped(it.dirtiness, delta)) }?.dirtiness

    /** Hotkey: toggles Preserve Loaded on the current brush. Returns the new state, or null without a brush. */
    fun togglePreserveLoaded(): Boolean? = changeCurrent { it.copy(preserveLoaded = !it.preserveLoaded) }?.preserveLoaded

    /** Whether pigment mixing is on for this brush, given its smudge mode (Dulling = on by default). */
    fun isOn(brushId: String?, dulling: Boolean): Boolean = settingsFor(brushId).on ?: dulling

    /** Call once the Krita libraries are loaded. */
    fun onEngineLoaded(context: Context) {
        appContext = context.applicationContext
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        edgeState = prefs.getInt(KEY_EDGE_STATE, 0)
        if (edgeState == 1) {
            // The last start tried the edge fix and the app never reached a second stroke: assume it crashed.
            edgeState = 3
            prefs.edit().putInt(KEY_EDGE_STATE, 3).putBoolean(KEY_EDGE, false).commit()
        }
        edgeFixBlocked = edgeState == 3
        edgeFixEnabled = prefs.getBoolean(KEY_EDGE, true) && !edgeFixBlocked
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
        if (SHOW_DIAGNOSTICS && loaded) PigmentNative.nativeSetDebug(true, true)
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

    /** Switches the edge fix on or off (all brushes). Switching it on again after a crash tries once more. */
    fun setEdgeFix(context: Context, on: Boolean) {
        edgeFixEnabled = on
        if (on) {
            edgeFixBlocked = false
            edgeState = 0
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_EDGE, on).putInt(KEY_EDGE_STATE, edgeState).commit()
        push()
    }

    /** Report on the blend calls of the previous stroke (see the diagnostic in pigment_hook.cpp). */
    var lastDiag by mutableStateOf("")
        private set

    /** Counters and the first few soft-edge calls, short enough for a screenshot. */
    fun diagSummary(): String {
        if (!SHOW_DIAGNOSTICS || lastDiag.isEmpty()) return ""
        val lines = lastDiag.lines()
        val counters = lines.takeWhile { !it.startsWith("calls of the last stroke") }
        val soft = lines.filter { " m:soft" in it && " | " in it }.take(4)
        return "\n" + (counters + soft).joinToString("\n")
    }

    /** Switches the diagnostic and the new-engine final-write fix on or off (both start on). */
    fun setDebug(diag: Boolean, fixFinalViaA: Boolean) {
        if (loaded) PigmentNative.nativeSetDebug(diag, fixFinalViaA)
    }

    private fun saveDiagReport() {
        if (!SHOW_DIAGNOSTICS) return
        val text = try { PigmentNative.nativeDiagDump(true) } catch (e: UnsatisfiedLinkError) { return }
        lastDiag = text
        val dir = appContext?.getExternalFilesDir(null) ?: return
        Thread {
            try {
                java.io.File(dir, "pigment_diag.txt").writeText(text)
            } catch (e: Exception) {
                Log.w("PigmentMixing", "could not save the diagnostic report", e)
            }
        }.start()
    }

    /** Call when a new stroke begins, before its first dab. */
    fun onStrokeStart(x: Float, y: Float, pressure: Float, tiltX: Float, tiltY: Float, rotation: Float) {
        if (loaded && available) {
            saveDiagReport() // the report of the stroke before this one
            PigmentNative.nativeStrokeStart()
        }
        strokeNs = System.nanoTime()
        prevNs = strokeNs
        prevX = x
        prevY = y
        distance = 0f
        speed = 0f
        angle = 0f
        fuzzyStroke = random.nextFloat()
        if (++strokesSeen >= 2 && edgeState == 1) { // the app got through a stroke with the edge fix on
            edgeState = 2
            appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.putInt(KEY_EDGE_STATE, 2)?.apply()
        }
        onSample(x, y, pressure, tiltX, tiltY, rotation)
    }

    /**
     * Pen state at the latest point of the stroke, called just before dabs are painted. Evaluates the
     * dynamics curves of Wetness, Richness and Dirty Brush with whichever sensor each one uses.
     */
    fun onSample(x: Float, y: Float, pressure: Float, tiltX: Float, tiltY: Float, rotation: Float) {
        if (!loaded || !available) return
        val s = settingsFor(currentId)
        if (!(s.on ?: currentDulling)) return
        val now = System.nanoTime()
        val dx = x - prevX
        val dy = y - prevY
        val step = Math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
        if (step > 0.01f) {
            distance += step
            val ms = ((now - prevNs) / 1_000_000f).coerceAtLeast(0.5f)
            speed = step / ms
            angle = Math.toDegrees(Math.atan2(dy.toDouble(), dx.toDouble())).toFloat()
            prevX = x
            prevY = y
            prevNs = now
        }
        fun value(sensorId: String): Float = when (sensorId) {
            BrushSensor.PRESSURE.id -> pressure
            BrushSensor.SPEED.id -> speed / 30f
            BrushSensor.DRAWING_ANGLE.id -> ((angle % 360f) + 360f) % 360f / 360f
            BrushSensor.TILT_ELEVATION.id -> 1f - Math.hypot(tiltX.toDouble(), tiltY.toDouble()).toFloat() / 60f
            BrushSensor.TILT_DIRECTION.id -> ((Math.atan2(tiltY.toDouble(), tiltX.toDouble()) + Math.PI) / (2 * Math.PI)).toFloat()
            BrushSensor.TILT_X.id -> (tiltX / 60f).coerceIn(-1f, 1f) * 0.5f + 0.5f
            BrushSensor.TILT_Y.id -> (tiltY / 60f).coerceIn(-1f, 1f) * 0.5f + 0.5f
            BrushSensor.ROTATION.id -> ((rotation % 360f) + 360f) % 360f / 360f
            BrushSensor.FADE.id -> distance / 1000f
            BrushSensor.DISTANCE.id -> distance / 3000f
            BrushSensor.TIME.id -> (now - strokeNs) / 3_000_000_000f
            BrushSensor.FUZZY.id -> random.nextFloat()
            BrushSensor.FUZZY_STROKE.id -> fuzzyStroke
            else -> 1f // tangential pressure and perspective are not sent by this device
        }.coerceIn(0f, 1f)
        fun factor(d: DynamicOptionConfig): Float = if (d.enabled) d.evaluate(value(d.sensorId)).coerceIn(0f, 1f) else 1f
        val dirtFactor = factor(s.dirtinessDynamics)
        PigmentNative.nativeSetFactors(factor(s.wetnessDynamics), factor(s.richnessDynamics), dirtFactor)
        // The same value, from whichever sensor the curve uses, says how much of the loaded colour is deposited.
        PigmentNative.nativeSetDepositFactor(if (s.depositLoaded && s.dirtinessDynamics.enabled) dirtFactor else 0f)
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

    /** Edge fix state from the native side: 0 off, 1 active, 2 waiting for Krita, 3 layout check failed, 4 self-test failed. */
    fun edgeStatusName(): String = when (if (loaded && available) PigmentNative.nativeStat(9) else 0L) {
        1L -> "active"
        2L -> "waiting for Krita"
        3L -> "layout check failed"
        4L -> "self-test failed"
        else -> "off"
    }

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
        val on = s.on ?: currentDulling
        val edge = edgeFixEnabled && !edgeFixBlocked
        if (on && edge && edgeState == 0) { // remember that we are about to try it, in case it crashes
            edgeState = 1
            appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.putInt(KEY_EDGE_STATE, 1)?.commit()
        }
        available = PigmentNative.nativeSetParams(
            if (on) 1 else 0,
            BRIGHTNESS_LEVELS[s.brightness.coerceIn(0, 4)],
            s.wetness.coerceIn(0f, 1f),
            s.richness.coerceIn(0f, 1f),
            s.dirtiness.coerceIn(0f, 1f),
            s.preserveLoaded,
            true, // alpha fade: mixing falls back to a plain blend on nearly transparent pixels
            on && edge,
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
            .put("keepMain", s.preserveLoaded)
            .put("depositLoaded", s.depositLoaded)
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
            preserveLoaded = o.optBoolean("keepMain", true), // the earlier "preserve" key meant something else
            depositLoaded = o.optBoolean("depositLoaded", false),
            dirtinessDynamics = decodeDyn(o.optJSONObject("dynDirt"), base.dirtinessDynamics),
        )
    }
}
