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
    /** Dab engines: how dark the soft edge of a stroke may get. 1 = natural pigment darkness, 0 = never darker than the paint around it. */
    val edgeDarkness: Float = 0.35f,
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

    /** What kind of painting engine the current brush uses, as far as pigment mixing is concerned. */
    enum class Engine { NONE, SMUDGE, DAB }

    private var currentEngine = Engine.SMUDGE

    /**
     * SMUDGE: Colour Smudge (mixes by default in Dulling mode). DAB: the engines that write dabs
     * straight onto the layer (pixel, bristle, sketch, spray, particle, hatching, curve, grid);
     * pigment mixing is experimental there and off until switched on per brush. NONE: not supported.
     */
    fun engineOf(paintOpId: String): Engine = when (com.reverie.paint.core.brushstore.PaintOpIds.canonical(paintOpId)) {
        com.reverie.paint.core.brushstore.PaintOpIds.COLOR_SMUDGE -> Engine.SMUDGE
        com.reverie.paint.core.brushstore.PaintOpIds.PAINTBRUSH,
        com.reverie.paint.core.brushstore.PaintOpIds.SPRAY,
        com.reverie.paint.core.brushstore.PaintOpIds.SKETCH,
        com.reverie.paint.core.brushstore.PaintOpIds.HAIRY,
        com.reverie.paint.core.brushstore.PaintOpIds.HATCHING,
        com.reverie.paint.core.brushstore.PaintOpIds.CURVE,
        com.reverie.paint.core.brushstore.PaintOpIds.PARTICLE,
        com.reverie.paint.core.brushstore.PaintOpIds.GRID -> Engine.DAB
        else -> Engine.NONE
    }

    /** Call whenever the current brush's painting engine changes. */
    fun setEngine(paintOpId: String) {
        currentEngine = engineOf(paintOpId)
        push()
    }

    private fun isOn(s: PigmentSettings): Boolean = when (currentEngine) {
        Engine.NONE -> false
        Engine.SMUDGE -> s.on ?: currentDulling
        Engine.DAB -> s.on ?: false
    }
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
    const val SHOW_DIAGNOSTICS = true // on in this test branch: the report shows how dab engines were recognised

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
    fun isOn(brushId: String?, dulling: Boolean): Boolean {
        val s = settingsFor(brushId)
        return when (currentEngine) {
            Engine.NONE -> false
            Engine.SMUDGE -> s.on ?: dulling
            Engine.DAB -> s.on ?: false
        }
    }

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
        if (!isOn(s)) return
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
        PigmentNative.nativeSetFactors(factor(s.wetnessDynamics), factor(s.richnessDynamics), factor(s.dirtinessDynamics))
    }

    fun update(context: Context, brushId: String, change: (PigmentSettings) -> PigmentSettings) {
        settings = settings + (brushId to change(settingsFor(brushId)))
        save(context)
        push()
    }

    private fun save(context: Context) {
        val root = JSONObject()
        for ((id, s) in settings) root.put(id, encode(s))
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_SETTINGS, root.toString()).apply()
    }

    // ---- Export, import, backup and sync. None of this touches the native library.

    /** Name of the property in a .kpp preset that carries a brush's pigment settings. */
    const val PRESET_KEY = "ReveriePigment"

    /** The saved settings of one brush as JSON, to go into its exported preset; null when it has none. */
    fun exportSettings(brushId: String): String? = settings[brushId]?.let { encode(it).toString() }

    /** Applies settings that came with an imported preset to the new brush. */
    fun importSettings(brushId: String, json: String): Boolean {
        val context = appContext ?: return false
        val imported = try { decode(JSONObject(json)) } catch (e: Exception) { return false }
        update(context, brushId) { imported }
        return true
    }

    /** A duplicated brush starts with the same pigment settings. */
    fun copySettings(fromId: String, toId: String) {
        val context = appContext ?: return
        val from = settings[fromId] ?: return
        update(context, toId) { from }
    }

    /** A deleted brush takes its settings with it. */
    fun forget(brushId: String) {
        val context = appContext ?: return
        if (brushId !in settings) return
        settings = settings - brushId
        save(context)
        if (brushId == currentId) push()
    }

    /** What is saved on disk, as JSON keyed by brush id (includes brushes from the first, switch-only version). */
    private fun storedJson(context: Context): JSONObject {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val root = JSONObject()
        prefs.getStringSet(KEY_OLD_ENABLED, emptySet())?.forEach { root.put(it, encode(PigmentSettings(on = true))) }
        prefs.getString(KEY_SETTINGS, null)?.let { text ->
            try {
                val saved = JSONObject(text)
                for (id in saved.keys()) root.put(id, saved.getJSONObject(id))
            } catch (e: Exception) {
                // unreadable: nothing to add
            }
        }
        return root
    }

    /** Every brush's saved settings as one JSON object keyed by brush id, for backups and sync; null when there are none. */
    fun backupJson(context: Context): String? {
        val root = storedJson(context)
        return if (root.length() == 0) null else root.toString()
    }

    /**
     * Merges settings from a backup or from sync. A brush that already has settings keeps them unless
     * [overwrite]. Returns how many brushes were added or replaced.
     */
    fun mergeBackupJson(context: Context, json: String, overwrite: Boolean): Int {
        val incoming = try { JSONObject(json) } catch (e: Exception) { return 0 }
        val stored = storedJson(context)
        val changed = HashMap<String, PigmentSettings>()
        for (id in incoming.keys()) {
            val entry = incoming.optJSONObject(id) ?: continue
            if (!overwrite && stored.has(id)) continue
            val parsed = try { decode(entry) } catch (e: Exception) { continue }
            stored.put(id, encode(parsed))
            changed[id] = parsed
        }
        if (changed.isEmpty()) return 0
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_SETTINGS, stored.toString()).apply()
        if (appContext != null) { // the engine is running: use the new settings right away
            settings = settings + changed
            push()
        }
        return changed.size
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
        val on = isOn(s)
        val edge = edgeFixEnabled && !edgeFixBlocked
        if (on && edge && edgeState == 0) { // remember that we are about to try it, in case it crashes
            edgeState = 1
            appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.putInt(KEY_EDGE_STATE, 1)?.commit()
        }
        available = PigmentNative.nativeSetParams(
            if (!on) 0 else if (currentEngine == Engine.DAB) 2 else 1,
            BRIGHTNESS_LEVELS[s.brightness.coerceIn(0, 4)],
            s.wetness.coerceIn(0f, 1f),
            s.richness.coerceIn(0f, 1f),
            s.dirtiness.coerceIn(0f, 1f),
            s.preserveLoaded,
            true, // alpha fade: mixing falls back to a plain blend on nearly transparent pixels
            on && edge,
            brushRgb,
        )
        if (loaded) PigmentNative.nativeSetEdgeDarkness(s.edgeDarkness.coerceIn(0f, 1f))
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
            .put("dynDirt", encodeDyn(s.dirtinessDynamics))
            .put("edgeDark", s.edgeDarkness.toDouble())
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
            dirtinessDynamics = decodeDyn(o.optJSONObject("dynDirt"), base.dirtinessDynamics),
            edgeDarkness = o.optDouble("edgeDark", base.edgeDarkness.toDouble()).toFloat().coerceIn(0f, 1f),
        )
    }
}
