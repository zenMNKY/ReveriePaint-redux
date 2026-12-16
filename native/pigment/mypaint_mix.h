// SPDX-License-Identifier: ISC
// libmypaint's pigment ("spectral") colour mixing, ported to C++.
// Tables and method from libmypaint (helpers.c): linear sRGB is upsampled to 10
// spectral values and two colours are mixed by weighted geometric mean.
// Only the colour mixing is ported, not libmypaint's alpha handling.
//
// libmypaint - The MyPaint Brush Library
// Copyright (C) 2007-2014 Martin Renold <martinxyz@gmx.ch> et. al
// https://github.com/mypaint/libmypaint
//
// Permission to use, copy, modify, and/or distribute this software for any
// purpose with or without fee is hereby granted, provided that the above
// copyright notice and this permission notice appear in all copies.
//
// THE SOFTWARE IS PROVIDED "AS IS" AND THE AUTHOR DISCLAIMS ALL WARRANTIES
// WITH REGARD TO THIS SOFTWARE INCLUDING ALL IMPLIED WARRANTIES OF
// MERCHANTABILITY AND FITNESS. IN NO EVENT SHALL THE AUTHOR BE LIABLE FOR
// ANY SPECIAL, DIRECT, INDIRECT, OR CONSEQUENTIAL DAMAGES OR ANY DAMAGES
// WHATSOEVER RESULTING FROM LOSS OF USE, DATA OR PROFITS, WHETHER IN AN
// ACTION OF CONTRACT, NEGLIGENCE OR OTHER TORTIOUS ACTION, ARISING OUT OF
// OR IN CONNECTION WITH THE USE OR PERFORMANCE OF THIS SOFTWARE.
//
// Changes for Reverie Paint (2026-12): translated to C++; the logarithm of each
// colour is kept so that mixing needs only exp(), not pow().
#pragma once
#include <algorithm>
#include <cmath>

namespace mypaintmix {

constexpr int BANDS = 10;
constexpr float EPSILON = 0.001f; // libmypaint's WGM_EPSILON

constexpr float SPEC_R[BANDS] = {0.009281362787953f, 0.009732627042016f, 0.011254252737167f,
    0.015105578649573f, 0.024797924177217f, 0.083622585502406f, 0.977865045723212f,
    1.000000000000000f, 0.999961046144372f, 0.999999992756822f};
constexpr float SPEC_G[BANDS] = {0.002854127435775f, 0.003917589679914f, 0.012132151699187f,
    0.748259205918013f, 1.000000000000000f, 0.865695937531795f, 0.037477469241101f,
    0.022816789725717f, 0.021747419446456f, 0.021384940572308f};
constexpr float SPEC_B[BANDS] = {0.537052150373386f, 0.546646402401469f, 0.575501819073983f,
    0.258778829633924f, 0.041709923751716f, 0.012662638828324f, 0.007485593127390f,
    0.006766900622462f, 0.006699764779016f, 0.006676219883241f};

constexpr float T_MATRIX[3][BANDS] = {
    {0.026595621243689f, 0.049779426257903f, 0.022449850859496f, -0.218453689278271f,
     -0.256894883201278f, 0.445881722194840f, 0.772365886289756f, 0.194498761382537f,
     0.014038157587820f, 0.007687264480513f},
    {-0.032601672674412f, -0.061021043498478f, -0.052490001018404f, 0.206659098273522f,
     0.572496335158169f, 0.317837248815438f, -0.021216624031211f, -0.019387668756117f,
     -0.001521339050858f, -0.000835181622534f},
    {0.339475473216284f, 0.635401374177222f, 0.771520797089589f, 0.113222640692379f,
     -0.055251113343776f, -0.048222578468680f, -0.012966666339586f, -0.001523814504223f,
     -0.000094718948810f, -0.000051604594741f}};

struct State { float logSpec[BANDS]; };

inline float clamp01(float v) { return std::min(1.0f, std::max(0.0f, v)); }
inline float toLinear(float c) {
    float v = clamp01(c);
    return v <= 0.04045f ? v / 12.92f : std::pow((v + 0.055f) / 1.055f, 2.4f);
}
inline float toSrgb(float c) {
    float v = clamp01(c);
    return v <= 0.0031308f ? v * 12.92f : 1.055f * std::pow(v, 1.0f / 2.4f) - 0.055f;
}

inline State encode(float sr, float sg, float sb) {
    const float off = 1.0f - EPSILON;
    const float r = toLinear(sr) * off + EPSILON;
    const float g = toLinear(sg) * off + EPSILON;
    const float b = toLinear(sb) * off + EPSILON;
    State st;
    for (int i = 0; i < BANDS; ++i)
        st.logSpec[i] = std::log(SPEC_R[i] * r + SPEC_G[i] * g + SPEC_B[i] * b);
    return st;
}

// Mixes two encoded colours; t = amount of b. Writes sRGB 0..1.
inline void mix(const State &a, const State &b, float t, float out[3]) {
    const float wa = 1.0f - t;
    float tmp[3] = {0, 0, 0};
    for (int i = 0; i < BANDS; ++i) {
        const float s = std::exp(a.logSpec[i] * wa + b.logSpec[i] * t);
        for (int k = 0; k < 3; ++k) tmp[k] += T_MATRIX[k][i] * s;
    }
    const float off = 1.0f - EPSILON;
    for (int k = 0; k < 3; ++k) out[k] = toSrgb((tmp[k] - EPSILON) / off);
}

} // namespace mypaintmix
