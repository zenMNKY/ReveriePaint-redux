// SPDX-License-Identifier: GPL-3.0-or-later
// Lightness-only adjustment in OKLCH (OKLab by Bjorn Ottosson): raises L and keeps
// chroma and hue; if the result leaves the sRGB gamut, chroma is reduced at the same
// L and hue. No Android, Qt or Krita dependencies.
#pragma once
#include <algorithm>
#include <cmath>

namespace lightness {

struct Lab { float L, a, b; };

inline Lab toOklab(const float lin[3]) {
    const float l = std::cbrt(0.4122214708f * lin[0] + 0.5363325363f * lin[1] + 0.0514459929f * lin[2]);
    const float m = std::cbrt(0.2119034982f * lin[0] + 0.6806995451f * lin[1] + 0.1073969566f * lin[2]);
    const float s = std::cbrt(0.0883024619f * lin[0] + 0.2817188376f * lin[1] + 0.6299787005f * lin[2]);
    return {0.2104542553f * l + 0.7936177850f * m - 0.0040720468f * s,
            1.9779984951f * l - 2.4285922050f * m + 0.4505937099f * s,
            0.0259040371f * l + 0.7827717662f * m - 0.8086757660f * s};
}

inline void fromOklab(const Lab &c, float lin[3]) {
    const float l_ = c.L + 0.3963377774f * c.a + 0.2158037573f * c.b;
    const float m_ = c.L - 0.1055613458f * c.a - 0.0638541728f * c.b;
    const float s_ = c.L - 0.0894841775f * c.a - 1.2914855480f * c.b;
    const float l = l_ * l_ * l_, m = m_ * m_ * m_, s = s_ * s_ * s_;
    lin[0] = 4.0767416621f * l - 3.3077115913f * m + 0.2309699292f * s;
    lin[1] = -1.2684380046f * l + 2.6097574011f * m - 0.3413193965f * s;
    lin[2] = -0.0041960863f * l - 0.7034186147f * m + 1.7076147010f * s;
}

inline bool inGamut(const float c[3]) {
    return c[0] >= -0.0005f && c[0] <= 1.0005f && c[1] >= -0.0005f && c[1] <= 1.0005f &&
           c[2] >= -0.0005f && c[2] <= 1.0005f;
}

// Lightness a colour (linear sRGB) is raised to: from `from` towards `target`
// by `amount` (0..1), never more than `maxRatio` times its own L. Chroma and hue
// are kept. Returns false when nothing changes.
inline bool lift(float lin[3], float target, float amount, float maxRatio) {
    const Lab c = toOklab(lin);
    if (target <= c.L || amount <= 0.0f) return false;
    const float L = std::min(c.L + amount * (target - c.L), c.L * maxRatio);
    Lab out{std::min(L, 1.0f), c.a, c.b};
    fromOklab(out, lin);
    if (inGamut(lin)) return true;
    // Reduce chroma at the same lightness and hue until the colour fits.
    float lo = 0.0f, hi = 1.0f;
    for (int i = 0; i < 12; ++i) {
        const float mid = 0.5f * (lo + hi);
        float t[3];
        fromOklab({out.L, c.a * mid, c.b * mid}, t);
        if (inGamut(t)) lo = mid; else hi = mid;
    }
    fromOklab({out.L, c.a * lo, c.b * lo}, lin);
    for (int k = 0; k < 3; ++k) lin[k] = std::min(1.0f, std::max(0.0f, lin[k]));
    return true;
}

// OKLab lightness of a colour given in linear sRGB.
inline float lightnessOf(const float lin[3]) { return toOklab(lin).L; }

} // namespace lightness
