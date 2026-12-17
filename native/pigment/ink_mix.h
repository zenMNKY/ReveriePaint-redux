// SPDX-License-Identifier: GPL-3.0-only
// C++ port of the CPU pigment model in Ink Studio
// (crates/ink-engine/src/natural_paint/pigment.rs), Copyright (C) 2026 Sora, GPL-3.0.
// https://github.com/praisesora/inkstudio
// Modified for Reverie Paint (2026-12): translated from Rust to C++.
// No Android, Qt or Krita dependencies.
#pragma once
#include <algorithm>
#include <cmath>

namespace inkmix {

constexpr int BANDS = 8;
constexpr float K1 = 0.0052f, K2 = 0.38f;
constexpr float FLOOR_R = 0.0004f, SPAN_R = 0.999f - FLOOR_R;
constexpr float SCATTER_FLOOR = 0.12f;

constexpr float W_R[BANDS] = {0, 0, 0, 0, 0, 0.34f, 0.48f, 0.18f};
constexpr float W_G[BANDS] = {0, 0, 0.06f, 0.56f, 0.38f, 0, 0, 0};
constexpr float W_B[BANDS] = {0.26f, 0.66f, 0.08f, 0, 0, 0, 0, 0};

constexpr float B_R[BANDS] = {0.24f, 0.014f, 0.001f, 0.001f, 0.13f, 0.96f, 1.0f, 1.0f};
constexpr float B_G[BANDS] = {0.001f, 0.001f, 0.08f, 0.995f, 1.0f, 0.65f, 0.015f, 0.001f};
constexpr float B_B[BANDS] = {1.0f, 1.0f, 0.96f, 0.52f, 0.028f, 0.001f, 0.001f, 0.06f};
constexpr float B_C[BANDS] = {0.85f, 0.995f, 1.0f, 0.995f, 0.62f, 0.002f, 0.001f, 0.001f};
constexpr float B_M[BANDS] = {1.0f, 0.995f, 0.08f, 0.001f, 0.003f, 0.85f, 1.0f, 1.0f};
constexpr float B_Y[BANDS] = {0.004f, 0.004f, 0.02f, 0.98f, 1.0f, 1.0f, 1.0f, 1.0f};

struct State { float u[BANDS]; float s, rr, rg, rb; float rgb[3]; /* original sRGB */ };

inline float clamp01(float v) { return std::min(1.0f, std::max(0.0f, v)); }
inline float toLinear(float c) {
    float v = clamp01(c);
    return v <= 0.04045f ? v / 12.92f : std::pow((v + 0.055f) / 1.055f, 2.4f);
}
inline float toSrgb(float c) {
    float v = clamp01(c);
    return v <= 0.0031308f ? v * 12.92f : 1.055f * std::pow(v, 1.0f / 2.4f) - 0.055f;
}
inline float toInternal(float rm) {
    float x = rm > K1 ? (rm - K1) / (1.0f - K1) : 0.0f;
    return FLOOR_R + (x / ((1.0f - K2) + K2 * x)) * SPAN_R;
}
inline float toMeasured(float ri) {
    float r = clamp01((ri - FLOOR_R) / SPAN_R);
    float x = ((1.0f - K2) * r) / std::max(1.0f - K2 * r, 1e-5f);
    return K1 + (1.0f - K1) * x;
}
inline float reflectance(float ks) {
    float k = std::max(ks, 0.0f);
    return 1.0f / (1.0f + k + std::sqrt(k * k + 2.0f * k));
}

inline State encode(float sr, float sg, float sb) {
    float lr = toLinear(sr), lg = toLinear(sg), lb = toLinear(sb);
    float rr = toInternal(lr), gg = toInternal(lg), bb = toInternal(lb);
    float lum = clamp01(0.2126f * lr + 0.7152f * lg + 0.0722f * lb);
    float mn = clamp01(std::min(lr, std::min(lg, lb)));
    float mx = clamp01(std::max(lr, std::max(lg, lb)));
    float scatter = SCATTER_FLOOR + 0.12f * std::sqrt(lum) + 0.66f * std::cbrt(mx) + 0.18f * std::sqrt(mn);

    float w, c, p;
    const float *sec, *pri;
    if (rr <= gg && rr <= bb) {
        w = rr; sec = B_C;
        if (gg <= bb) { c = gg - rr; p = bb - gg; pri = B_B; }
        else          { c = bb - rr; p = gg - bb; pri = B_G; }
    } else if (gg <= rr && gg <= bb) {
        w = gg; sec = B_M;
        if (rr <= bb) { c = rr - gg; p = bb - rr; pri = B_B; }
        else          { c = bb - gg; p = rr - bb; pri = B_R; }
    } else {
        w = bb; sec = B_Y;
        if (rr <= gg) { c = rr - bb; p = gg - rr; pri = B_G; }
        else          { c = gg - bb; p = rr - gg; pri = B_R; }
    }

    State st;
    float br = 0, bg = 0, bl = 0;
    for (int i = 0; i < BANDS; ++i) {
        float rc = std::min(0.9995f, std::max(FLOOR_R, w + c * sec[i] + p * pri[i]));
        float rm = toMeasured(rc);
        br += rm * W_R[i]; bg += rm * W_G[i]; bl += rm * W_B[i];
        float om = 1.0f - rc;
        st.u[i] = scatter * std::cbrt((om * om) / (2.0f * rc));
    }
    st.s = scatter; st.rr = lr - br; st.rg = lg - bg; st.rb = lb - bl;
    st.rgb[0] = sr; st.rgb[1] = sg; st.rgb[2] = sb;
    return st;
}

// Mixes two encoded colours; t = amount of b. Writes sRGB 0..1.
inline void mix(const State &a, const State &b, float t, float out[3]) {
    float wa = 1.0f - t;
    float inv = 1.0f / std::max(a.s * wa + b.s * t, 1e-6f);
    float r = 0, g = 0, bl = 0;
    for (int i = 0; i < BANDS; ++i) {
        float u = std::max((a.u[i] * wa + b.u[i] * t) * inv, 0.0f);
        float rm = toMeasured(reflectance(u * u * u));
        r += rm * W_R[i]; g += rm * W_G[i]; bl += rm * W_B[i];
    }
    out[0] = toSrgb(r + a.rr * wa + b.rr * t);
    out[1] = toSrgb(g + a.rg * wa + b.rg * t);
    out[2] = toSrgb(bl + a.rb * wa + b.rb * t);
}

// Ink Studio's `strength`: 1 = full pigment mixing, 0 = plain sRGB blend.
inline void mixStrength(const State &a, const State &b, float t, float strength, float out[3]) {
    mix(a, b, t, out);
    if (strength >= 0.995f) return;
    const float s = std::max(0.0f, strength);
    for (int k = 0; k < 3; ++k) {
        const float lin = a.rgb[k] + (b.rgb[k] - a.rgb[k]) * t;
        out[k] = clamp01(lin + (out[k] - lin) * s);
    }
}

} // namespace inkmix
