// SPDX-License-Identifier: GPL-3.0-or-later
package com.reverie.paint.core;

/** Bindings for libreverie_pigment.so, which is built separately from the prebuilt JNI library. */
final class PigmentNative {
    /**
     * mode: 0 off, 1 Ink Studio, 2 libmypaint.
     * strength: intensity of the brush paint. mixStrength: Ink Studio's pigment/plain blend.
     * alphaFade: how much mixing fades to a plain blend on low-alpha pixels.
     * curve: null, or 33 pressure-curve samples. rgb: brush colour as 0xRRGGBB.
     */
    static native boolean nativeSetParams(
            int mode, float brightness, float strength, float mixStrength, float alphaFade,
            float[] curve, int rgb);

    static native void nativeSetPressure(float pressure);

    /** 0 calls, 1 mixed, 2 other format, 3 other mode, 4 locked channels, 5/6 packed names. */
    static native long nativeStat(int which);

    private PigmentNative() {}
}
