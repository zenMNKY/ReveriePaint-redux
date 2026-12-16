// SPDX-License-Identifier: GPL-3.0-or-later
package com.reverie.paint.core;

/** Bindings for libreverie_pigment.so, which is built separately from the prebuilt JNI library. */
final class PigmentNative {
    /**
     * mode: 0 off, 1 spectral.js, 2 Ink Studio, 3 libmypaint.
     * curve: null, or 33 pressure-curve samples. rgb: brush colour as 0xRRGGBB.
     */
    static native boolean nativeSetParams(
            int mode, float brightness, float strength, float[] curve, int rgb);

    static native void nativeSetPressure(float pressure);

    private PigmentNative() {}
}
