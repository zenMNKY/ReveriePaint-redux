// SPDX-License-Identifier: GPL-3.0-or-later
package com.reverie.paint.core;

/** Bindings for libreverie_pigment.so, which is built separately from the prebuilt JNI library. */
final class PigmentNative {
    static native boolean nativeSetEnabled(boolean enabled);

    static native long nativeStat(int which);

    private PigmentNative() {}
}
