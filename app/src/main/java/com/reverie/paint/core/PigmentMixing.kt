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
    /** Spectral (spectral.js) mixing. At most one of [enabled], [ink] and [mypaint] is on. */
    val enabled: Boolean = false,
    /** Ink Studio's mixing model. */
    val ink: Boolean = false,
    /** libmypaint's pigment mixing. */
    val mypaint: Boolean = false,
    /** 0..4, index into [PigmentMixing.BRIGHTNESS_LEVELS]. */
    val brightness: Int = 0,
    /** Tinting strength of the brush paint, 0..1 (1 = 100%, spectral.js's default). */
    val intensity: Float = 1f,
    /** How pen pressure changes the pigment strength. */
    val dynamics: DynamicOptionConfig = DynamicOptionConfig(optionKey = "PigmentStrength"),
)

/** Pigment mixing for the Color Smudge engine, saved per brush. */
object PigmentMixing {
    private const val PREFS = "pigment_mixing"
    private const val KEY_SETTINGS = "settings_v3"
    private const val KEY_OLD_ENABLED = "brushes"
    private const val CURVE_SAMPLES = 33

    /**
     * Brightness steps: how far each blend moves towards a plain linear-light average.
     * The lift is applied on every dab, so it builds up while smearing; keep the top step gentle.
     */
    val BRIGHTNESS_LEVELS = floatArrayOf(0f, 0.08f, 0.17f, 0.31f, 0.45f)

    /** The previous build saved five presets instead of a slider value. */
    private val LEGACY_PIGMENT_LEVELS = floatArrayOf(0.5f, 0.75f, 1f, 1.5f, 2f)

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

    fun isEnabled(brushId: String?): Boolean = settingsFor(brushId).enabled

    /** Call once the Krita libraries are loaded. */
    fun onEngineLoaded(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val loadedSettings = HashMap<String, PigmentSettings>()
        // Brushes switched on by the previous build keep working.
        prefs.getStringSet(KEY_OLD_ENABLED, emptySet())?.forEach {
            loadedSettings[it] = PigmentSettings(enabled = true)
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

    private fun push() {
        if (!loaded) {
            available = false
            return
        }
        val s = settingsFor(currentId)
        val dyn = s.dynamics
        val usePressure = s.enabled && dyn.enabled && dyn.sensorId == BrushSensor.PRESSURE.id
        val curve = if (usePressure) FloatArray(CURVE_SAMPLES) { dyn.evaluate(it / (CURVE_SAMPLES - 1f)) } else null
        pressureActive = usePressure
        available = PigmentNative.nativeSetParams(
            if (s.mypaint) 3 else if (s.ink) 2 else if (s.enabled) 1 else 0,
            BRIGHTNESS_LEVELS[s.brightness.coerceIn(0, 4)],
            s.intensity.coerceIn(0f, 1f),
            curve,
            brushRgb,
        )
    }

    private fun encode(s: PigmentSettings) = JSONObject()
        .put("on", s.enabled)
        .put("ink", s.ink)
        .put("mypaint", s.mypaint)
        .put("brightness", s.brightness)
        .put("intensity", s.intensity.toDouble())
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

    private fun readIntensity(o: JSONObject): Float =
        if (o.has("intensity")) {
            o.optDouble("intensity", 1.0).toFloat()
        } else {
            LEGACY_PIGMENT_LEVELS[o.optInt("pigment", 2).coerceIn(0, 4)]
        }

    private fun decode(o: JSONObject): PigmentSettings {
        val base = PigmentSettings()
        val d = o.optJSONObject("dyn") ?: return base.copy(
            enabled = o.optBoolean("on"),
            ink = o.optBoolean("ink"),
            mypaint = o.optBoolean("mypaint"),
            brightness = o.optInt("brightness", 0),
            intensity = readIntensity(o),
        )
        val pts = d.optJSONArray("points")?.let { arr ->
            (0 until arr.length()).map { CurvePoint(arr.getJSONArray(it).getDouble(0).toFloat(), arr.getJSONArray(it).getDouble(1).toFloat()) }
        }
        return base.copy(
            enabled = o.optBoolean("on"),
            ink = o.optBoolean("ink"),
            mypaint = o.optBoolean("mypaint"),
            brightness = o.optInt("brightness", 0),
            intensity = readIntensity(o),
            dynamics = base.dynamics.copy(
                enabled = d.optBoolean("on"),
                sensorId = d.optString("sensor", base.dynamics.sensorId),
                strength = d.optDouble("strength", 1.0).toFloat(),
                points = if (pts.isNullOrEmpty()) base.dynamics.points else pts,
            ),
        )
    }
}
