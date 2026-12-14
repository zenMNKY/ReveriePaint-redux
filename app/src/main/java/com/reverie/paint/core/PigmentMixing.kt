// SPDX-License-Identifier: GPL-3.0-or-later
package com.reverie.paint.core

import android.content.Context
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Pigment mixing switch for the Color Smudge engine (test version: one setting for all brushes). */
object PigmentMixing {
    private const val PREFS = "pigment_mixing"
    private const val KEY = "enabled_v2"

    var enabled by mutableStateOf(false)
        private set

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

    /** Call once the Krita libraries are loaded. */
    fun onEngineLoaded(context: Context) {
        enabled = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, false)
        apply()
    }

    fun update(context: Context, value: Boolean) {
        enabled = value
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY, value).apply()
        apply()
    }

    /** 0 calls, 1 mixed, 2 other colour format, 3 other blend mode, 4 locked channel. */
    fun stat(which: Int): Long = if (loaded && available) PigmentNative.nativeStat(which) else 0L

    /** Format and blend mode names of the first blend that was not mixed. */
    fun rejected(): String {
        fun unpack(v: Long) = (0 until 8).map { ((v shr (8 * it)) and 0xff).toInt() }
            .takeWhile { it != 0 }.map { it.toChar() }.joinToString("")
        if (stat(2) + stat(3) == 0L) return ""
        return "\nformat: ${unpack(stat(5))}, blend: ${unpack(stat(6))}"
    }

    private fun apply() {
        available = loaded && PigmentNative.nativeSetEnabled(enabled)
    }
}
