// SPDX-License-Identifier: GPL-3.0-or-later
package com.reverie.paint.core;

/** Bindings for libreverie_pigment.so, which is built separately from the prebuilt JNI library. */
final class PigmentNative {
    /**
     * mode: 0 off, 1 pigment mixing. wetness: how strongly the brush paint counts, 0..1.
     * richness: slider value 0..1 (the library maps it to a mixing strength of 0.35..1).
     * dirtiness: 0..1, how fast the brush gets dirty. preserve: true = every stroke starts with the
     * main colour, false = it starts with the colour the brush has become. alphaFade: plain mixing on
     * nearly transparent pixels. edgeFix: linear-light soft edges and new smudge engine support.
     * rgb: brush colour as 0xRRGGBB.
     */
    static native boolean nativeSetParams(
            int mode, float brightness, float wetness, float richness, float dirtiness,
            boolean preserve, boolean alphaFade, boolean edgeFix, int rgb);

    /** How the pen scales wetness, richness and dirtiness right now (curves already evaluated). */
    static native void nativeSetFactors(float wet, float rich, float dirt);

    /** A new stroke begins (see preserve). */
    static native void nativeStrokeStart();

    /** Washes the brush: it forgets everything it has picked up. */
    static native void nativeCleanBrush();

    /**
     * 0 calls, 1 mixed, 2 other format, 3 other mode, 4 locked channels, 5/6 packed names,
     * 7 edge-fix final writes, 8 new-engine steps, 9 edge-fix status,
     * 10 final writes that arrived through the smudge engine's own call and were faded in linear light,
     * 11 16-bit final writes (new smudge engine) faded in linear light.
     */
    static native long nativeStat(int which);

    /** Text report of what the blend calls of the last stroke looked like. clear: start a new report. */
    static native String nativeDiagDump(boolean clear);

    /** diag: record the report. fixFinalViaA: fade the final writes of the new engine in linear light. Both start on. */
    static native void nativeSetDebug(boolean diag, boolean fixFinalViaA);

    /** How dark the soft edge of a dab engine's pigment mix may get, 0..1 (see gEdgeDarkness in the hook). */
    static native void nativeSetEdgeDarkness(float darkness);

    private PigmentNative() {}
}
