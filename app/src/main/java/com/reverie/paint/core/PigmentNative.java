// SPDX-License-Identifier: GPL-3.0-or-later
package com.reverie.paint.core;

/** Bindings for libreverie_pigment.so, which is built separately from the prebuilt JNI library. */
final class PigmentNative {
    /**
     * mode: 0 off, 1 pigment mixing. wetness: how strongly the brush paint counts, 0..1.
     * richness: slider value 0..1 (the library maps it to a mixing strength of 0.35..1).
     * dirtiness: 0..1, how fast the brush gets dirty. preserve: true = the loaded colour comes
     * through when pressing hard, false = the brush always shows its dirty colour.
     * curveWet / curveRich / curveDirty: null, or 33 pressure-curve samples.
     * rgb: brush colour as 0xRRGGBB.
     */
    static native boolean nativeSetParams(
            int mode, float brightness, float wetness, float richness, float dirtiness,
            boolean preserve, float[] curveWet, float[] curveRich, float[] curveDirty, int rgb);

    /** Washes the brush: it forgets everything it has picked up. */
    static native void nativeCleanBrush();

    static native void nativeSetPressure(float pressure);

    /** 0 calls, 1 mixed, 2 other format, 3 other mode, 4 locked channels, 5/6 packed names. */
    static native long nativeStat(int which);

    private PigmentNative() {}
}
