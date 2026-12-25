// SPDX-License-Identifier: GPL-3.0-or-later
// Redirects blend calls to pigment mixing: the call made by Krita's Color Smudge engine, and
// (experimental) the dab writes of the other painting engines (pixel, bristle, sketch, spray,
// particle, hatching, curve, grid). Layer blending and filters are not affected: a write is only
// mixed when the engine's code is found on the calling thread's stack.
// Needs no Krita or Qt headers: it matches the exported symbols of the prebuilt libraries.
#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <link.h>
#include <sys/mman.h>
#include <time.h>
#include <unistd.h>
#include <unwind.h>
#include <atomic>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <algorithm>
#include <cmath>
#include <mutex>
#include <string>
#include <thread>
#include <vector>
#include "ink_mix.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "ReveriePigment", __VA_ARGS__)

namespace {

const char *SMUDGE_LIB = "libkritacolorsmudgepaintop.so";
const char *PIGMENT_LIB = "libkritapigment.so";
const char *SYM_COMPOSITE = "_ZNK13KoCompositeOp9compositeEPhiPKhiS2_iiifRK9QBitArray";

// Layout of Qt 6 QString / QByteArray. The destructor keeps the same
// return convention as the real QString.
struct QtArray { void *d; const char16_t *ptr; long long size; ~QtArray() {} };

using CompositeFn = void (*)(const void *self, uint8_t *dst, int dstStride,
                             const uint8_t *src, int srcStride,
                             const uint8_t *mask, int maskStride,
                             int rows, int cols, float opacity, const QtArray &flags);
using IdFn = QtArray (*)(const void *);
using SpaceFn = const void *(*)(const void *);
using SpaceIdFn = QtArray (*)(const void *);

CompositeFn gOriginal = nullptr;
IdFn gId = nullptr;
SpaceFn gSpace = nullptr;
SpaceIdFn gSpaceId = nullptr;

// 0 = off, 1 = pigment mixing (Ink Studio's model)
// 2 = dab mode: the other painting engines, whose dabs are written straight onto the layer
enum Mode { MODE_OFF = 0, MODE_PIGMENT = 1, MODE_DAB = 2 };
std::atomic<int> gMode{MODE_OFF};
std::atomic<float> gBrightness{0.0f};   // 0..1, how far the mix is lightened
std::atomic<float> gWetness{1.0f};      // 0..1, how strongly the brush paint counts in the mix
std::atomic<float> gRichness{1.0f};     // 0..1 slider; 0 = plain-ish blend, 1 = full pigment mixing
// How the pen (pressure, tilt, speed, ...) scales each slider right now. The app evaluates the
// dynamics curves and sends the results with every batch of stroke input.
std::atomic<float> gFactorWet{1.0f}, gFactorRich{1.0f}, gFactorDirt{1.0f};
std::atomic<long long> gActiveUntilNs{0}; // a stroke is being drawn until this time
std::atomic<uint32_t> gBrushRgb{0x01000000u}; // 0x00RRGGBB; bit 24 set = unknown
std::atomic<float> gDirtiness{0.0f};    // 0..1, how fast the brush gets dirty (0 = stays clean)
std::atomic<bool> gPreserve{true};      // true: each stroke starts with the main colour; false: it starts with the dirty colour
std::atomic<bool> gAlphaFade{true};     // plain mixing on nearly transparent pixels (libmypaint's alpha fade)
std::atomic<bool> gEdgeFix{true};       // linear-light soft edges and new smudge engine support
constexpr float MIN_RICHNESS = 0.35f;    // richness slider 0..1 maps to strength 0.35..1
std::atomic<bool> gInstalled{false};
// Shown in Brush Studio, to see on the device where a blend call ends up.
enum Stat { CALLS, MIXED, OTHER_FORMAT, OTHER_MODE, LOCKED, STATS };
std::atomic<long long> gStats[STATS];
std::mutex gMutex;

// The *16 kinds are the same blends on 16 bits per channel.
enum Kind { BAD_FORMAT, BAD_MODE, OVER, COPY, OVER16, COPY16 };

// Names seen on the first rejected blend, up to 8 ASCII characters packed into
// a number so they can be read through nativeStat (5 = format, 6 = blend mode).
std::atomic<long long> gSeenFormat{0}, gSeenMode{0};

long long pack(const QtArray &text) {
    unsigned long long out = 0;
    for (int i = 0; i < 8 && i < text.size && text.ptr; ++i)
        out |= (unsigned long long)(text.ptr[i] & 0x7f) << (8 * i);
    return (long long)out;
}

Kind classify(const void *op) {
    static const void *ops[64];
    static Kind kinds[64];
    static int count = 0;
    std::lock_guard<std::mutex> lock(gMutex);
    for (int i = 0; i < count; ++i)
        if (ops[i] == op) return kinds[i];

    auto equals = [](const QtArray &a, const char16_t *s, int n) {
        return a.size == n && a.ptr && std::memcmp(a.ptr, s, n * 2) == 0;
    };
    Kind kind = BAD_FORMAT;
    // Any 8-bit RGBA colour space, whatever its profile. String references
    // returned here are read once per op and deliberately not released.
    const void *space = gSpace(op);
    QtArray id = gId(op);
    QtArray format = space ? gSpaceId(space) : QtArray{nullptr, u"none", 4};
    const bool bits8 = equals(format, u"RGBA", 4) || equals(format, u"RGBA8", 5);
    const bool bits16 = equals(format, u"RGBA16", 6);
    if (bits8 || bits16) {
        if (equals(id, u"normal", 6)) kind = bits16 ? OVER16 : OVER;
        else if (equals(id, u"copy", 4)) kind = bits16 ? COPY16 : COPY;
        else kind = BAD_MODE;
    }
    if ((kind == BAD_FORMAT || kind == BAD_MODE) && gSeenFormat.load() == 0) {
        gSeenMode = pack(id);
        gSeenFormat = pack(format);
    }
    if (count < 64) { ops[count] = op; kinds[count] = kind; ++count; }
    return kind;
}

// Ink Studio's mixing model (wetness weights the brush paint, strength is the richness).
struct InkModel {
    using State = inkmix::State;
    static State encode(float r, float g, float b) { return inkmix::encode(r, g, b); }
    static void mix(const State &a, const State &b, float t, float out[3], float intensity, float strength) {
        if (intensity != 1.0f) { // weaker paint counts for less, like a smaller amount of it
            const float w = intensity * intensity * t;
            t = w / (w + (1.0f - t));
        }
        inkmix::mixStrength(a, b, t, strength, out);
    }
};

inline float clamp01f(float v) { return std::min(1.0f, std::max(0.0f, v)); }

template <typename T> constexpr float MAX = (float)(T)~(T)0;

template <typename T> inline uint64_t keyOf(const T *p) {
    return (uint64_t)p[0] | ((uint64_t)p[1] << 16) | ((uint64_t)p[2] << 32);
}

// Converting sRGB to a spectrum is the slow part, so remember recent colours.
template <typename M, typename T> const typename M::State &stateOf(const T *bgr) {
    struct Entry { uint64_t key = ~0ull; typename M::State state; };
    static thread_local Entry cache[2048];
    const uint64_t key = keyOf(bgr);
    Entry &e = cache[(key * 0x9E3779B97F4A7C15ull) >> 53];
    if (e.key != key) {
        e.key = key;
        e.state = M::encode(bgr[2] / MAX<T>, bgr[1] / MAX<T>, bgr[0] / MAX<T>);
    }
    return e.state;
}

template <typename T> inline T channelOf(float v) {
    return (T)(std::min(1.0f, std::max(0.0f, v)) * MAX<T> + 0.5f);
}

// Pixels are BGRA with straight alpha, 8 or 16 bits per channel; the mask is
// always 8-bit and strides are in bytes. A source stride of 0 means one colour
// used for the whole rectangle.
// Wetness of the brush paint for this dab (pen dynamics applied).
float paintWetness() {
    return std::max(0.05f, gWetness.load(std::memory_order_relaxed) * gFactorWet.load(std::memory_order_relaxed));
}

// Ink Studio's mixing strength: the richness slider (pen dynamics applied) mapped to 0.35..1.
float mixingStrength() {
    const float r = gRichness.load(std::memory_order_relaxed) * gFactorRich.load(std::memory_order_relaxed);
    return MIN_RICHNESS + (1.0f - MIN_RICHNESS) * clamp01f(r);
}

// A single-colour source that equals the brush colour is fresh paint from the
// brush; anything else is paint already on the canvas.
template <typename T>
bool isBrushPaint(const T *s, int srcStride) {
    const uint32_t brush = gBrushRgb.load(std::memory_order_relaxed);
    if (srcStride != 0 || (brush >> 24) != 0) return false;
    const int shift = sizeof(T) == 2 ? 8 : 0;
    const int r = s[2] >> shift, g = s[1] >> shift, b = s[0] >> shift;
    return std::abs(r - (int)((brush >> 16) & 255)) <= 2 && std::abs(g - (int)((brush >> 8) & 255)) <= 2 &&
           std::abs(b - (int)(brush & 255)) <= 2;
}

inline float toLin(float c) {
    return c <= 0.04045f ? c / 12.92f : std::pow((c + 0.055f) / 1.055f, 2.4f);
}
inline float toSrgbF(float c) {
    c = clamp01f(c);
    return c <= 0.0031308f ? c * 12.92f : 1.055f * std::pow(c, 1.0f / 2.4f) - 0.055f;
}

// libmypaint's alpha fade: at low canvas alpha mixing falls back to a plain
// (linear-light) blend; it becomes full pigment mixing as the canvas fills up.
inline float spectralBlendFactor(float alpha) {
    const float b = alpha * 8.0f - 3.0f;
    return clamp01f(0.5f + b / (1.0f + std::fabs(b) * 1.65f));
}

// rgb: mixed colour (sRGB, r g b). dc / sc: the two source colours. t: amount of sc.
inline void fadeToPlain(float rgb[3], const float dc[3], const float sc[3], float t, float keep) {
    for (int k = 0; k < 3; ++k) {
        const float plain = toLin(dc[k]) + (toLin(sc[k]) - toLin(dc[k])) * t;
        const float lin = plain + (toLin(rgb[k]) - plain) * keep;
        rgb[k] = toSrgbF(lin);
    }
}

// Lightens the mix: its luminance moves towards the average luminance of the two
// colours (never more than 2x), with a little desaturation as it gets lighter.
inline void brighten(float rgb[3], const float dc[3], const float sc[3], float t, float k) {
    auto luma = [](const float c[3]) { return 0.2126f * c[0] + 0.7152f * c[1] + 0.0722f * c[2]; };
    const float ld[3] = {toLin(dc[0]), toLin(dc[1]), toLin(dc[2])};
    const float ls[3] = {toLin(sc[0]), toLin(sc[1]), toLin(sc[2])};
    float lin[3] = {toLin(rgb[0]), toLin(rgb[1]), toLin(rgb[2])};
    const float target = (1.0f - t) * luma(ld) + t * luma(ls);
    const float current = luma(lin);
    if (current > 1e-6f) {
        const float gain = std::min(2.0f, std::max(1.0f, (current + k * (target - current)) / current));
        for (int c = 0; c < 3; ++c) lin[c] *= gain;
        const float grey = luma(lin);
        for (int c = 0; c < 3; ++c) lin[c] += (grey - lin[c]) * 0.10f * k;
    }
    for (int c = 0; c < 3; ++c) rgb[c] = toSrgbF(lin[c]);
}

// What the brush has picked up. It is kept across dabs and strokes until the brush changes.
struct DirtState { float weight = 0.0f; float rgb[3] = {0, 0, 0}; };
DirtState gDirt;
// "Preserve loaded" off: the colour the brush was loaded with at the start of this stroke,
// already mixed with the dirt of the strokes before.
struct Loaded { bool valid = false; float rgb[3] = {0, 0, 0}; };
Loaded gLoaded;
std::mutex gDirtMutex;

// The dirty brush, after Paintstorm Studio's dirty mode. The brush has a loaded colour: what it paints
// with. It starts out as the base colour (the main colour, or after a clean reload) and, dab by dab,
// takes on the colour it picks up from the canvas under it: slowly at a low dirty strength, within a
// few dabs at the maximum, but never completely (WMAX), so some of the colour the stroke started with
// always shows. "Clean reload" starts every stroke from the main colour again; without it the stroke
// starts from the colour the brush ended the last one with, even when the main colour has been
// changed in between. The loaded colour also contaminates the picked-up colour of every dab (so it
// shows through Dulling too), at this weight:
constexpr float LOAD_WEIGHT = 0.65f, WMAX = 0.8f, PICK_BLEND = 0.35f;
struct Carry {
    bool lastValid = false;
    float last[3] = {0, 0, 0};  // the loaded colour after the latest dab
};
Carry gCarry;
struct Dirty {
    bool baseValid = false;
    float base[3] = {0, 0, 0};  // colour the stroke started with (when not the main colour)
    bool pickValid = false;
    float pick[3] = {0, 0, 0};  // the canvas colour picked up so far (a running average)
    float w = 0.0f;             // how far the loaded colour has moved from base towards pick
};
Dirty gBrush;

// Deposit Loaded (with the Dirty Brush dynamics on): how much of the colour the brush is loaded with it
// deposits right now, 0..1, from whichever sensor the curve uses. At 1 the dab gets the base colour
// (the main colour, or what the brush carried over with clean reload off), at 0 the contaminated one.
std::atomic<float> gDepositF{0.0f};

// How far the dirty weight moves towards its maximum in one dab, for a dirty strength 0..1.
inline float driftRate(float amount) {
    return amount <= 0.0f ? 0.0f : 0.2f * std::min(1.0f, amount);
}

// Average colour of a dab buffer, weighted by alpha, as the colour the brush ends the dab with.
template <typename T>
void recordLastColour(const uint8_t *dst, int dstStride, int rows, int cols) {
    float sum[3] = {0, 0, 0}, sumA = 0;
    const int stepY = std::max(1, rows / 8), stepX = std::max(1, cols / 8);
    for (int y = 0; y < rows; y += stepY) {
        const T *p = (const T *)(dst + (ptrdiff_t)y * dstStride);
        for (int x = 0; x < cols; x += stepX) {
            const float a = p[x * 4 + 3] / MAX<T>;
            sum[0] += p[x * 4 + 2] / MAX<T> * a; sum[1] += p[x * 4 + 1] / MAX<T> * a;
            sum[2] += p[x * 4 + 0] / MAX<T> * a; sumA += a;
        }
    }
    if (sumA <= 0.0f) return;
    std::lock_guard<std::mutex> lock(gDirtMutex);
    for (int k = 0; k < 3; ++k) gCarry.last[k] = sum[k] / sumA;
    gCarry.lastValid = true;
}

// Called for the dab that adds the loaded paint. The brush picks up the colour of the canvas
// it is on and gets dirtier by `dirtiness`; the dirt contaminates the picked-up colour (dst),
// mixed with the pigment method. Returns the paint colour to use: the main colour, or the
// colour the stroke was started with when "preserve loaded" is off.
template <typename T>
const T *applyDirt(uint8_t *dst, int dstStride, int rows, int cols, const T *paint, T out[4]) {
    float amount = gDirtiness.load(std::memory_order_relaxed);
    amount *= gFactorDirt.load(std::memory_order_relaxed);
    float load[3] = {0, 0, 0};
    {
        std::lock_guard<std::mutex> lock(gDirtMutex);
        if (amount <= 0.0f && !gBrush.baseValid) return paint; // not dirty, nothing carried: plain paint
        const float strength = mixingStrength();
        const float mainRgb[3] = {paint[2] / MAX<T>, paint[1] / MAX<T>, paint[0] / MAX<T>};
        const float *base = gBrush.baseValid ? gBrush.base : mainRgb;
        auto loadedNow = [&](float rgb[3]) {
            if (!gBrush.pickValid || gBrush.w <= 0.0f) { for (int k = 0; k < 3; ++k) rgb[k] = base[k]; return; }
            InkModel::mix(InkModel::encode(base[0], base[1], base[2]),
                          InkModel::encode(gBrush.pick[0], gBrush.pick[1], gBrush.pick[2]), gBrush.w, rgb, 1.0f, strength);
        };
        {
            float contaminated[3];
            loadedNow(contaminated);
            const float dep = std::min(1.0f, std::max(0.0f, gDepositF.load(std::memory_order_relaxed)));
            if (dep > 0.0f && gBrush.pickValid && gBrush.w > 0.0f) // press hard: the loaded colour comes through
                InkModel::mix(InkModel::encode(contaminated[0], contaminated[1], contaminated[2]),
                              InkModel::encode(base[0], base[1], base[2]), dep, load, 1.0f, strength);
            else
                for (int k = 0; k < 3; ++k) load[k] = contaminated[k];
        } // this dab is painted with the colour the brush has now
        if (amount > 0.0f) { // what it picks up from the canvas under it only changes the dabs that follow
            float sum[3] = {0, 0, 0}, sumA = 0;
            const int stepY = std::max(1, rows / 8), stepX = std::max(1, cols / 8);
            for (int y = 0; y < rows; y += stepY) {
                const T *p = (const T *)(dst + (ptrdiff_t)y * dstStride);
                for (int x = 0; x < cols; x += stepX) {
                    const float a = p[x * 4 + 3] / MAX<T>;
                    sum[0] += p[x * 4 + 2] / MAX<T> * a; sum[1] += p[x * 4 + 1] / MAX<T> * a;
                    sum[2] += p[x * 4 + 0] / MAX<T> * a; sumA += a;
                }
            }
            if (sumA > 0.0f) {
                const float c[3] = {sum[0] / sumA, sum[1] / sumA, sum[2] / sumA};
                if (!gBrush.pickValid) {
                    for (int k = 0; k < 3; ++k) gBrush.pick[k] = c[k];
                    gBrush.pickValid = true;
                } else {
                    float mixed[3];
                    InkModel::mix(InkModel::encode(gBrush.pick[0], gBrush.pick[1], gBrush.pick[2]),
                                  InkModel::encode(c[0], c[1], c[2]), PICK_BLEND, mixed, 1.0f, strength);
                    for (int k = 0; k < 3; ++k) gBrush.pick[k] = mixed[k];
                }
                gBrush.w += (WMAX - gBrush.w) * driftRate(amount);
            }
        }
        float next[3];
        loadedNow(next); // what the brush will carry into the next dab, and the next stroke (not the pressure-dependent deposit)
        for (int k = 0; k < 3; ++k) gCarry.last[k] = next[k];
        gCarry.lastValid = true;
    }
    // The loaded colour contaminates the picked-up colour (dst), mixed with the pigment method.
    const typename InkModel::State contaminant = InkModel::encode(load[0], load[1], load[2]);
    const float strength = mixingStrength();
    for (int y = 0; y < rows; ++y) {
        T *p = (T *)(dst + (ptrdiff_t)y * dstStride);
        for (int x = 0; x < cols; ++x) {
            T *px = p + x * 4;
            if (px[3] == 0) continue;
            float rgb[3];
            InkModel::mix(stateOf<InkModel>(px), contaminant, LOAD_WEIGHT, rgb, 1.0f, strength);
            px[2] = channelOf<T>(rgb[0]); px[1] = channelOf<T>(rgb[1]); px[0] = channelOf<T>(rgb[2]);
        }
    }
    out[2] = channelOf<T>(load[0]); out[1] = channelOf<T>(load[1]); out[0] = channelOf<T>(load[2]);
    out[3] = paint[3];
    return out;
}

// Edge darkness of the dab engines, 0..1 (per brush). At the soft edge of a dab only part of the
// paint covers the pixel, and for colours that mix dark (red into cyan or blue) the mix passes
// through a dark middle: a ring around the stroke that is darker than the paint on either side.
// The edge keeps its pigment colours but may not get darker than the darker of the canvas colour
// and the colour at the full strength of the same dab, scaled by (1 - edge darkness): 1 leaves the
// natural pigment darkness alone, 0 never lets an edge get darker than the darker side.
std::atomic<float> gEdgeDarkness{0.35f};

inline float lumaLin(const float lin[3]) { return 0.2126f * lin[0] + 0.7152f * lin[1] + 0.0722f * lin[2]; }

template <typename M, typename T>
void blendRows(bool over, uint8_t *dst, int dstStride, const uint8_t *src, int srcStride,
               const uint8_t *mask, int maskStride, int rows, int cols, float opacity,
               bool brushPaint, float edgeLimit) {
    const float brightness = gBrightness.load(std::memory_order_relaxed);
    const float mixStrength = mixingStrength();
    const bool alphaFade = gAlphaFade.load(std::memory_order_relaxed);
    const float srcTint = brushPaint ? paintWetness() : 1.0f;
    const int srcStep = srcStride == 0 ? 0 : 4;
    // Colours closer than a quarter of an 8-bit step are averaged directly.
    const int close = sizeof(T) == 2 ? 64 : 0;
    uint64_t lastDst = ~0ull, lastSrc = ~0ull;
    float lastT = -1.f, lastFade = -1.f, lastFull = -1.f;
    T lastOut[3] = {0, 0, 0};

    for (int y = 0; y < rows; ++y) {
        T *d = (T *)(dst + (ptrdiff_t)y * dstStride);
        const T *s = (const T *)(src + (ptrdiff_t)y * srcStride);
        const uint8_t *m = mask ? mask + (ptrdiff_t)y * maskStride : nullptr;
        for (int x = 0; x < cols; ++x, d += 4, s += srcStep) {
            float f = opacity * (m ? m[x] / 255.f : 1.f);
            if (f <= 0.f) continue;
            float sa = s[3] / MAX<T>, da = d[3] / MAX<T>;
            float outA, t;
            if (over) {
                float a = sa * f;
                if (a <= 0.f) continue;
                outA = a + da * (1.f - a);
                t = a / outA;
            } else { // COPY: interpolate everything, including alpha
                outA = da + (sa - da) * f;
                if (outA <= 0.f) { d[3] = 0; continue; }
                t = sa * f / outA;
            }
            t = clamp01f(t);
            const int db = (int)s[0] - d[0], dg = (int)s[1] - d[1], dr = (int)s[2] - d[2];
            if (t >= 0.9999f) {
                d[0] = s[0]; d[1] = s[1]; d[2] = s[2];
            } else if (db >= -close && db <= close && dg >= -close && dg <= close &&
                       dr >= -close && dr <= close) {
                d[0] = (T)(d[0] + db * t + 0.5f);
                d[1] = (T)(d[1] + dg * t + 0.5f);
                d[2] = (T)(d[2] + dr * t + 0.5f);
            } else {
                const float keep = alphaFade ? spectralBlendFactor(da) : 1.0f;
                const uint64_t dk = keyOf(d), sk = keyOf(s);
                // The ratio the same dab would have at full alpha and without the mask (soft edges only).
                float tFull = t;
                if (edgeLimit > 0.0f && (sa < 0.999f || (m && m[x] < 255))) {
                    if (over) {
                        const float a2 = opacity, o2 = a2 + da * (1.f - a2);
                        tFull = o2 > 0.f ? a2 / o2 : 1.f;
                    } else {
                        const float o2 = da + (1.f - da) * opacity;
                        tFull = o2 > 0.f ? opacity / o2 : 1.f;
                    }
                    tFull = clamp01f(std::max(tFull, t));
                }
                if (dk != lastDst || sk != lastSrc || t != lastT || keep != lastFade || tFull != lastFull) {
                    float rgb[3];
                    typename M::State a = stateOf<M>(d); // copy: the next lookup may reuse the slot
                    M::mix(a, stateOf<M>(s), t, rgb, srcTint, mixStrength);
                    const float dc[3] = {d[2] / MAX<T>, d[1] / MAX<T>, d[0] / MAX<T>};
                    const float sc[3] = {s[2] / MAX<T>, s[1] / MAX<T>, s[0] / MAX<T>};
                    if (keep < 1.0f) fadeToPlain(rgb, dc, sc, t, keep);
                    if (brightness > 0.0f) brighten(rgb, dc, sc, t, brightness);
                    if (tFull > t + 1e-4f) { // soft edge: no ring darker than the paint around it
                        float core[3] = {sc[0], sc[1], sc[2]};
                        if (tFull < 0.9999f) {
                            typename M::State a2 = stateOf<M>(d);
                            M::mix(a2, stateOf<M>(s), tFull, core, srcTint, mixStrength);
                            if (keep < 1.0f) fadeToPlain(core, dc, sc, tFull, keep);
                            if (brightness > 0.0f) brighten(core, dc, sc, tFull, brightness);
                        }
                        const float ld[3] = {toLin(dc[0]), toLin(dc[1]), toLin(dc[2])};
                        const float lc[3] = {toLin(core[0]), toLin(core[1]), toLin(core[2])};
                        float lp[3] = {toLin(rgb[0]), toLin(rgb[1]), toLin(rgb[2])};
                        const float allowed = std::min(lumaLin(ld), lumaLin(lc)) * edgeLimit;
                        const float yp = lumaLin(lp);
                        if (yp < allowed && yp > 1e-6f) {
                            const float gain = std::min(4.0f, allowed / yp);
                            for (int k = 0; k < 3; ++k) rgb[k] = toSrgbF(std::min(1.0f, lp[k] * gain));
                        }
                    }
                    lastOut[0] = channelOf<T>(rgb[2]);
                    lastOut[1] = channelOf<T>(rgb[1]);
                    lastOut[2] = channelOf<T>(rgb[0]);
                    lastDst = dk; lastSrc = sk; lastT = t; lastFade = keep; lastFull = tFull;
                }
                d[0] = lastOut[0]; d[1] = lastOut[1]; d[2] = lastOut[2];
            }
            d[3] = channelOf<T>(outA);
        }
    }
}

// Large dabs are mixed by a few threads at once, rows split between them: every pixel is independent
// and each part has its own colour cache. A big brush otherwise holds up the engine for long enough
// that the screen falls behind (tiles of the canvas arrive late).
template <typename M, typename T>
void blendRect(bool over, uint8_t *dst, int dstStride, const uint8_t *src, int srcStride,
               const uint8_t *mask, int maskStride, int rows, int cols, float opacity,
               bool brushPaint, float edgeLimit = 0.0f) {
    // At least 4 parts; on devices with more cores, all but one (the rest is left to the system and other apps).
    static const int cores = std::max(4, (int)std::thread::hardware_concurrency() - 1);
    const long long pixels = (long long)rows * cols;
    const int parts = pixels < 30000 || rows < 8 ? 1 : (int)std::min<long long>({(long long)cores, pixels / 15000, (long long)rows / 4});
    if (parts <= 1) {
        blendRows<M, T>(over, dst, dstStride, src, srcStride, mask, maskStride, rows, cols, opacity, brushPaint, edgeLimit);
        return;
    }
    const int per = (rows + parts - 1) / parts;
    std::vector<std::thread> workers;
    workers.reserve(parts - 1);
    for (int w = 1; w < parts; ++w) {
        const int r0 = w * per, r1 = std::min(rows, r0 + per);
        if (r0 >= r1) break;
        try {
            workers.emplace_back([=] {
                blendRows<M, T>(over, dst + (ptrdiff_t)r0 * dstStride, dstStride, src + (ptrdiff_t)r0 * srcStride, srcStride,
                                mask ? mask + (ptrdiff_t)r0 * maskStride : nullptr, maskStride, r1 - r0, cols, opacity,
                                brushPaint, edgeLimit);
            });
        } catch (...) { // no thread available: this part is done below
            blendRows<M, T>(over, dst + (ptrdiff_t)r0 * dstStride, dstStride, src + (ptrdiff_t)r0 * srcStride, srcStride,
                            mask ? mask + (ptrdiff_t)r0 * maskStride : nullptr, maskStride, r1 - r0, cols, opacity,
                            brushPaint, edgeLimit);
        }
    }
    blendRows<M, T>(over, dst, dstStride, src, srcStride, mask, maskStride, std::min(rows, per), cols, opacity, brushPaint, edgeLimit);
    for (std::thread &t : workers) t.join();
}

// Qt 6 QBitArray: byte 0 counts the unused bits of the last byte.
bool allChannels(const QtArray &flags) {
    if (flags.size == 0) return true;
    const uint8_t *bytes = (const uint8_t *)flags.ptr;
    const long long bits = (flags.size - 1) * 8 - bytes[0];
    for (long long i = 0; i < bits; ++i)
        if (!(bytes[1 + i / 8] & (1 << (i % 8)))) return false;
    return true;
}

long long nowNs() {
    timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long long)ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

// Set by this thread each time it mixes: the final write of the dab follows shortly after.
thread_local long long tlLastPigmentNs = 0;

// Mixes one blend call with the pigment model. `kind` must be a valid OVER/COPY kind.
void pigmentBlend(Kind kind, uint8_t *dst, int dstStride, const uint8_t *src, int srcStride,
                  const uint8_t *mask, int maskStride, int rows, int cols, float opacity) {
    gStats[MIXED].fetch_add(1, std::memory_order_relaxed);
    const bool wide = kind >= OVER16;
    const auto blend = wide ? &blendRect<InkModel, uint16_t> : &blendRect<InkModel, uint8_t>;
    const bool paint = wide ? isBrushPaint((const uint16_t *)src, srcStride)
                            : isBrushPaint((const uint8_t *)src, srcStride);
    const uint8_t *paintSrc = src;
    uint16_t paint16[4];
    uint8_t paint8[4];
    if (paint) { // the dab that adds the loaded paint: let the brush's dirt act on it
        paintSrc = wide ? (const uint8_t *)applyDirt<uint16_t>(dst, dstStride, rows, cols, (const uint16_t *)src, paint16)
                        : (const uint8_t *)applyDirt<uint8_t>(dst, dstStride, rows, cols, (const uint8_t *)src, paint8);
    }
    blend(kind == OVER || kind == OVER16, dst, dstStride, paintSrc, srcStride, mask,
          maskStride, rows, cols, clamp01f(opacity), paint, 0.0f);
    tlLastPigmentNs = nowNs();
}


std::atomic<int> gEdgeStatus{0}; // 0 not tried, 1 active, 2 Krita not ready, 3 layout check failed, 4 self-test failed
std::atomic<long long> gFinalBlends{0}, gNewSteps{0};
std::atomic<long long> gFinal16{0};   // 16-bit final writes (the new smudge engine) faded in linear light
std::atomic<long long> gFinalViaA{0}; // final writes that arrived through hook A and were faded in linear light
// Fade the final write of a dab in linear light (8 bit through hook A, 16 bit through hook B).
std::atomic<bool> gFixFinalViaA{true};

// ---- Diagnostic ------------------------------------------------------------------------------
// Records what every blend call looks like and which branch handled it, for both hooks:
//   A = the call slot inside libkritacolorsmudgepaintop.so (hookedComposite)
//   B = the vtable slot of composite(ParameterInfo const &) (hookedVirtual)
// Counters per branch and a ring of the soft-edged calls of the last stroke, with one sample
// pixel (before, source, mask, after) next to what a gamma and a linear-light blend would give.
// Read it with nativeDiagDump; the app writes it to a file at the start of every stroke.
void linearBlend8(bool over, uint8_t *dst, int dstStride, const uint8_t *src, int srcStride,
                  const uint8_t *mask, int maskStride, int rows, int cols, float opacity);
bool smudgeOnStack();
enum StackKind : unsigned { SK_SMUDGE = 1, SK_ENGINE = 2, SK_STROKE = 4, SK_COMPOSITE = 8 };
unsigned stackKinds();

enum Branch { BR_A_PIGMENT, BR_A_LINEAR, BR_A_PASS, BR_B_LINEAR, BR_B_PIGMENT, BR_B_PASS, BR_B_DAB, BR_B_DABPASS, BR_COUNT };
const char *const kBranchName[BR_COUNT] = {"A>pigment", "A>linear ", "A>orig   ", "B>linear ", "B>pigment", "B>orig   ", "B>dab    ", "B>dabpass"};

struct DiagRow {
    std::atomic<long long> calls{0}, soft{0}, solid{0}, fromPrev{0}, fresh{0}, onStack{0};
};
DiagRow gDiagRows[BR_COUNT][2]; // [branch][0 = 8 bit, 1 = 16 bit]
std::atomic<bool> gDiagOn{false}; // the app turns it on for debugging (PigmentMixing.SHOW_DIAGNOSTICS)
constexpr int DIAG_RING = 48, DIAG_LINE = 230;
char gDiagRing[DIAG_RING][DIAG_LINE];
int gDiagCount = 0;          // lines recorded this stroke
int gDiagPlain = 0;          // of which calls without a soft edge
long long gDiagStrokeNs = 0;
std::mutex gDiagMutex;

// The last call on this thread: a blend whose source is the previous call's destination is
// the write of a result that was just mixed.
thread_local const uint8_t *tlPrevDst = nullptr;
thread_local long long tlPrevBytes = 0;

struct DiagCall {
    bool pathA = false, over = false, wide = false;
    int rows = 0, cols = 0;
    float opacity = 0, flow = 1.0f;
    bool solid = false, hasMask = false, soft = false, fromPrev = false, fresh = false, drawing = false;
    bool onStack = false, onStackKnown = false, watch = false;
    unsigned sk = 0;        // what the call stack held, when it has been scanned
    bool skKnown = false;
    // one pixel from the soft part of the call
    bool haveSample = false;
    uint8_t *samplePx = nullptr;
    int sampleMask = 255;
    int before[4] = {0, 0, 0, 0}, srcPx[4] = {0, 0, 0, 0};
};

inline int px8(const uint8_t *p, int i, bool wide) { return wide ? ((const uint16_t *)p)[i] >> 8 : p[i]; }

void diagBegin(DiagCall &c, bool pathA, Kind kind, uint8_t *dst, int dstStride, const uint8_t *src,
               int srcStride, const uint8_t *mask, int maskStride, int rows, int cols, float opacity) {
    c.pathA = pathA;
    c.over = kind == OVER || kind == OVER16;
    c.wide = kind >= OVER16;
    c.rows = rows;
    c.cols = cols;
    c.opacity = opacity;
    c.solid = srcStride == 0;
    c.hasMask = mask != nullptr;
    const long long now = nowNs();
    c.fresh = now - tlLastPigmentNs < 100000000LL;
    c.drawing = now < gActiveUntilNs.load(std::memory_order_relaxed);
    c.fromPrev = tlPrevDst && src >= tlPrevDst && src < tlPrevDst + tlPrevBytes;
    if (!gDiagOn.load(std::memory_order_relaxed)) return;
    if (!c.drawing && !c.fresh) return; // layer compositing and the like: not interesting
    c.watch = true;
    if (c.drawing) { c.sk = stackKinds(); c.skKnown = true; c.onStack = (c.sk & SK_SMUDGE) != 0; c.onStackKnown = true; }
    // Is there a soft edge? Sample the mask, and pick a pixel in the middle row to show.
    c.soft = !mask && opacity < 0.999f;
    if (mask) {
        const int stepY = std::max(1, rows / 32), stepX = std::max(1, cols / 32);
        for (int y = 0; y < rows && !c.soft; y += stepY) {
            const uint8_t *m = mask + (ptrdiff_t)y * maskStride;
            for (int x = 0; x < cols; x += stepX)
                if (m[x] > 0 && m[x] < 255) { c.soft = true; break; }
        }
    }
    const int bytes = c.wide ? 2 : 1;
    const int y = rows / 2;
    for (int x = 0; x < cols; ++x) {
        const int mv = mask ? mask[(ptrdiff_t)y * maskStride + x] : 255;
        if (mask && (mv < 8 || mv > 247)) continue;
        uint8_t *d = dst + (ptrdiff_t)y * dstStride + (ptrdiff_t)x * 4 * bytes;
        const uint8_t *s = src + (ptrdiff_t)y * srcStride + (c.solid ? 0 : (ptrdiff_t)x * 4 * bytes);
        if (px8(d, 3, c.wide) == 0) continue;
        c.haveSample = true; c.samplePx = d; c.sampleMask = mv;
        for (int k = 0; k < 4; ++k) { c.before[k] = px8(d, k, c.wide); c.srcPx[k] = px8(s, k, c.wide); }
        break;
    }
}

void diagEnd(DiagCall &c, Branch br, uint8_t *dst, int dstStride) {
    tlPrevDst = dst;
    tlPrevBytes = (long long)dstStride * c.rows;
    if (!c.watch) return;
    DiagRow &row = gDiagRows[br][c.wide ? 1 : 0];
    row.calls.fetch_add(1, std::memory_order_relaxed);
    if (c.soft) row.soft.fetch_add(1, std::memory_order_relaxed);
    if (c.solid) row.solid.fetch_add(1, std::memory_order_relaxed);
    if (c.fromPrev) row.fromPrev.fetch_add(1, std::memory_order_relaxed);
    if (c.fresh) row.fresh.fetch_add(1, std::memory_order_relaxed);
    if (c.onStack) row.onStack.fetch_add(1, std::memory_order_relaxed);

    std::lock_guard<std::mutex> lock(gDiagMutex);
    if (gDiagCount >= DIAG_RING || (!c.soft && gDiagPlain >= 12)) return;
    if (!c.soft) ++gDiagPlain;
    char *out = gDiagRing[gDiagCount++];
    int n = std::snprintf(out, DIAG_LINE, "%4lldms t%d %s %db %dx%d op%.2f fl%.2f %s%s%s%s%s%s%s",
                          (nowNs() - (gDiagStrokeNs ? gDiagStrokeNs : (gDiagStrokeNs = nowNs()))) / 1000000LL, (int)gettid(), kBranchName[br],
                          c.wide ? 16 : 8, c.cols, c.rows, c.opacity, c.flow, c.over ? "over" : "copy",
                          c.solid ? " solid" : " buf", c.hasMask ? (c.soft ? " m:soft" : " m:hard") : " nomask",
                          c.fromPrev ? " fromPrev" : "", c.fresh ? " fresh" : "", c.onStack ? " stack" : "",
                          c.drawing ? "" : " idle");
    if (c.haveSample && n > 0 && n < DIAG_LINE) {
        const int a[4] = {px8(c.samplePx, 0, c.wide), px8(c.samplePx, 1, c.wide), px8(c.samplePx, 2, c.wide), px8(c.samplePx, 3, c.wide)};
        const float f = c.opacity * c.sampleMask / 255.0f;
        const float sa = c.srcPx[3] / 255.0f, da = c.before[3] / 255.0f;
        float t = 0;
        if (c.over) { const float al = sa * f, oa = al + da * (1 - al); t = oa > 0 ? al / oa : 0; }
        else { const float oa = da + (sa - da) * f; t = oa > 0 ? sa * f / oa : 0; }
        t = clamp01f(t);
        int gam[3], lin[3]; // R, G, B
        for (int k = 0; k < 3; ++k) { // k = 0 is blue in memory
            const float d = c.before[k] / 255.0f, s = c.srcPx[k] / 255.0f;
            gam[2 - k] = (int)((d + (s - d) * t) * 255.0f + 0.5f);
            lin[2 - k] = (int)(toSrgbF(toLin(d) + (toLin(s) - toLin(d)) * t) * 255.0f + 0.5f);
        }
        std::snprintf(out + n, DIAG_LINE - n, " | m%d t%.2f dst(%d,%d,%d,a%d) src(%d,%d,%d,a%d) got(%d,%d,%d) gamma(%d,%d,%d) linear(%d,%d,%d)",
                      c.sampleMask, t, c.before[2], c.before[1], c.before[0], c.before[3],
                      c.srcPx[2], c.srcPx[1], c.srcPx[0], c.srcPx[3], a[2], a[1], a[0],
                      gam[0], gam[1], gam[2], lin[0], lin[1], lin[2]);
    }
}

std::string dabDiagText(bool clear);

std::string diagText(bool clear) {
    std::string out;
    char line[320];
    out += "calls per branch (8 bit / 16 bit): n soft solid fromPrev fresh onStack\n";
    for (int b = 0; b < BR_COUNT; ++b) {
        for (int w = 0; w < 2; ++w) {
            DiagRow &r = gDiagRows[b][w];
            const long long n = r.calls.load();
            if (n == 0) continue;
            std::snprintf(line, sizeof line, "%s %2db: %lld %lld %lld %lld %lld %lld\n", kBranchName[b], w ? 16 : 8, n,
                          r.soft.load(), r.solid.load(), r.fromPrev.load(), r.fresh.load(), r.onStack.load());
            out += line;
            if (clear) {
                r.calls = 0; r.soft = 0; r.solid = 0; r.fromPrev = 0; r.fresh = 0; r.onStack = 0;
            }
        }
    }
    std::snprintf(line, sizeof line, "edge darkness %.2f, edge status %d, mode %d, final writes via B %lld (16 bit %lld), via A %lld, new-engine steps %lld\n",
                  gEdgeDarkness.load(), gEdgeStatus.load(), gMode.load(), gFinalBlends.load(), gFinal16.load(), gFinalViaA.load(), gNewSteps.load());
    out += line;
    out += dabDiagText(clear);
    std::lock_guard<std::mutex> lock(gDiagMutex);
    out += "calls of the last stroke:\n";
    for (int i = 0; i < gDiagCount; ++i) { out += gDiagRing[i]; out += '\n'; }
    if (clear) { gDiagCount = 0; gDiagPlain = 0; gDiagStrokeNs = nowNs(); }
    return out;
}

void hookedComposite(const void *self, uint8_t *dst, int dstStride,
                     const uint8_t *src, int srcStride,
                     const uint8_t *mask, int maskStride,
                     int rows, int cols, float opacity, const QtArray &flags) {
    gStats[CALLS].fetch_add(1, std::memory_order_relaxed);
    const int mode = gMode.load(std::memory_order_relaxed);
    if (mode != MODE_OFF && dst && src) {
        const Kind kind = classify(self);
        if (kind == BAD_FORMAT) {
            gStats[OTHER_FORMAT].fetch_add(1, std::memory_order_relaxed);
        } else if (kind == BAD_MODE) {
            gStats[OTHER_MODE].fetch_add(1, std::memory_order_relaxed);
        } else if (!allChannels(flags)) {
            gStats[LOCKED].fetch_add(1, std::memory_order_relaxed);
        } else {
            DiagCall dc;
            diagBegin(dc, true, kind, dst, dstStride, src, srcStride, mask, maskStride, rows, cols, opacity);
            // The write of a result this thread has just mixed, on an 8-bit canvas, is the final
            // write of the dab. Fade it in linear light like hook B does, instead of mixing it again.
            if (kind < OVER16 && dc.fresh && dc.fromPrev && gEdgeFix.load(std::memory_order_relaxed) &&
                gFixFinalViaA.load(std::memory_order_relaxed) && gEdgeStatus.load() == 1) {
                linearBlend8(kind == OVER, dst, dstStride, src, srcStride, mask, maskStride, rows, cols,
                             clamp01f(opacity));
                gFinalViaA.fetch_add(1, std::memory_order_relaxed);
                diagEnd(dc, BR_A_LINEAR, dst, dstStride);
            } else {
                pigmentBlend(kind, dst, dstStride, src, srcStride, mask, maskStride, rows, cols, opacity);
                diagEnd(dc, BR_A_PIGMENT, dst, dstStride);
            }
            return;
        }
    }
    gOriginal(self, dst, dstStride, src, srcStride, mask, maskStride, rows, cols, opacity, flags);
}

// ---- Edge fix ------------------------------------------------------------------------------
// Krita writes every dab with KoCompositeOp::composite(ParameterInfo const &), a virtual call.
// For 8-bit canvases it fades the soft edge of a dab by averaging gamma-encoded numbers, which
// makes in-between colours darker than either colour. We replace that write, only while a
// smudge stroke is on this thread, with the same blend done in linear light. With the new
// smudge engine the same call carries the engine's own blend steps, which get pigment mixing.
using VirtualFn = void (*)(const void *self, const void *params);

// Offsets inside KoCompositeOp::ParameterInfo, decoded from the library's own wrapper code.
constexpr int PI_DST = 0, PI_DST_STRIDE = 8, PI_SRC = 16, PI_SRC_STRIDE = 24, PI_MASK = 32,
              PI_MASK_STRIDE = 40, PI_ROWS = 44, PI_COLS = 48, PI_OPACITY = 52, PI_FLAGS = 72;
constexpr int VTABLE_SLOT = 2; // composite(ParameterInfo const &) is the third virtual function

struct VtEntry { void **vtable; VirtualFn original; };
VtEntry gVt[16];
int gVtCount = 0;
uintptr_t gSmudgeTextBegin = 0, gSmudgeTextEnd = 0;

template <typename V> V readAt(const void *base, int offset) {
    V v;
    std::memcpy(&v, (const char *)base + offset, sizeof v);
    return v;
}

VirtualFn originalFor(const void *self) {
    void **vt = *(void ***)self;
    for (int i = 0; i < gVtCount; ++i)
        if (gVt[i].vtable == vt) return gVt[i].original;
    return nullptr;
}

struct UnwindContext { bool found = false; int depth = 0; };

_Unwind_Reason_Code unwindStep(struct _Unwind_Context *context, void *arg) {
    UnwindContext *u = (UnwindContext *)arg;
    const uintptr_t ip = (uintptr_t)_Unwind_GetIP(context);
    if (ip >= gSmudgeTextBegin && ip < gSmudgeTextEnd) { u->found = true; return _URC_END_OF_STACK; }
    return ++u->depth > 28 ? _URC_END_OF_STACK : _URC_NO_REASON;
}

thread_local long long tlNoSmudgeUntilNs = 0;

// Is the smudge engine's code somewhere up this thread's call stack?
bool smudgeOnStack() {
    const long long now = nowNs();
    if (now < tlNoSmudgeUntilNs) return false;
    UnwindContext u;
    _Unwind_Backtrace(unwindStep, &u);
    if (!u.found) tlNoSmudgeUntilNs = now + 20000000LL; // do not look again on this busy thread for 20 ms
    return u.found;
}

// ---- Other painting engines (dab mode) -----------------------------------------------------
// Those engines write each dab with the same virtual call. To tell a dab from layer compositing
// the engine's code is looked for on the calling thread's stack: the separate engine libraries by
// their code range, and the pixel brush (linked into libreverie_core.so, no exported name for the brush itself) by a
// stroke frame of that library (ReverieCore::flushStrokeBatch / touchStroke*); a write made from
// the layer compositing code (compositeLayersRange and friends) is never a dab.
const char *const ENGINE_LIBS[] = {
    "libkritahairypaintop.so", "libkritasketchpaintop.so", "libkritaspraypaintop.so",
    "libkritaparticlepaintop.so", "libkritahatchingpaintop.so", "libkritacurvepaintop.so",
    "libkritagridpaintop.so",
};
const char *const CORE_LIB = "libreverie_core.so";
constexpr int MAX_ENGINE_RANGES = 12;
struct CodeRange { uintptr_t begin = 0, end = 0; };
CodeRange gEngineRanges[MAX_ENGINE_RANGES];
std::atomic<int> gEngineRangeCount{0};
uintptr_t gCoreBegin = 0, gCoreEnd = 0;
std::atomic<long long> gEngineScanNs{0};

int collectEngineLibs(struct dl_phdr_info *info, size_t, void *) {
    if (!info->dlpi_name) return 0;
    bool engine = false;
    for (const char *lib : ENGINE_LIBS) engine = engine || std::strstr(info->dlpi_name, lib) != nullptr;
    const bool core = std::strstr(info->dlpi_name, CORE_LIB) != nullptr;
    if (!engine && !core) return 0;
    uintptr_t lo = ~(uintptr_t)0, hi = 0;
    for (int i = 0; i < info->dlpi_phnum; ++i) {
        const ElfW(Phdr) &ph = info->dlpi_phdr[i];
        if (ph.p_type != PT_LOAD || !(ph.p_flags & PF_X)) continue;
        lo = std::min<uintptr_t>(lo, info->dlpi_addr + ph.p_vaddr);
        hi = std::max<uintptr_t>(hi, info->dlpi_addr + ph.p_vaddr + ph.p_memsz);
    }
    if (lo >= hi) return 0;
    if (core) { gCoreBegin = lo; gCoreEnd = hi; }
    else {
        const int n = gEngineRangeCount.load();
        if (n < MAX_ENGINE_RANGES) { gEngineRanges[n] = {lo, hi}; gEngineRangeCount.store(n + 1); }
    }
    return 0;
}

// Finds the code ranges of the engine libraries (they are loaded by the app, not by us).
void refreshEngineRanges() {
    const long long now = nowNs();
    if (gEngineRangeCount.load() > 0 && now - gEngineScanNs.load() < 5000000000LL) return;
    std::lock_guard<std::mutex> lock(gMutex);
    gEngineScanNs = now;
    gEngineRangeCount.store(0);
    gCoreBegin = gCoreEnd = 0;
    dl_iterate_phdr(collectEngineLibs, nullptr);
}

// Names of exported functions of the core library, looked up once per return address and thread.
struct IpFlags { uintptr_t ip = 0; unsigned flags = 0; };
thread_local IpFlags tlIpCache[256];

unsigned coreFrameFlags(uintptr_t ip) {
    IpFlags &e = tlIpCache[(ip >> 2) & 255];
    if (e.ip == ip) return e.flags;
    unsigned flags = 0;
    Dl_info info;
    if (dladdr((void *)ip, &info) && info.dli_sname) {
        const char *n = info.dli_sname;
        if (std::strstr(n, "flushStrokeBatch") || std::strstr(n, "touchStroke")) flags |= SK_STROKE;
        if (std::strstr(n, "compositeLayers") || std::strstr(n, "compositeDirty") ||
            std::strstr(n, "beginTileFrame") || std::strstr(n, "bakeStaticUnderlay"))
            flags |= SK_COMPOSITE;
    }
    e.ip = ip;
    e.flags = flags;
    return flags;
}

struct StackScan { unsigned kinds = 0; int depth = 0; };

_Unwind_Reason_Code scanStep(struct _Unwind_Context *context, void *arg) {
    StackScan *s = (StackScan *)arg;
    const uintptr_t ip = (uintptr_t)_Unwind_GetIP(context);
    if (ip >= gSmudgeTextBegin && ip < gSmudgeTextEnd) { s->kinds |= SK_SMUDGE; return _URC_END_OF_STACK; }
    const int n = gEngineRangeCount.load(std::memory_order_relaxed);
    for (int i = 0; i < n; ++i)
        if (ip >= gEngineRanges[i].begin && ip < gEngineRanges[i].end) { s->kinds |= SK_ENGINE; return _URC_END_OF_STACK; }
    if (gCoreEnd != 0 && ip >= gCoreBegin && ip < gCoreEnd) {
        const unsigned f = coreFrameFlags(ip);
        if (f) { s->kinds |= f; return _URC_END_OF_STACK; } // the first named frame says what this is
    }
    return ++s->depth > 40 ? _URC_END_OF_STACK : _URC_NO_REASON;
}

unsigned stackKinds() {
    StackScan scan;
    _Unwind_Backtrace(scanStep, &scan);
    return scan.kinds;
}

// What the call stack of a few dab-like writes looks like, so the pixel brush can be recognised
// better from a report. Names are cut to fit.
std::mutex gProbeMutex;
std::string gProbeText;
int gProbeCount = 0, gProbeSkipped = 0;

struct ProbeScan { std::string *out; int depth; };
_Unwind_Reason_Code probeStep(struct _Unwind_Context *context, void *arg) {
    ProbeScan *p = (ProbeScan *)arg;
    const uintptr_t ip = (uintptr_t)_Unwind_GetIP(context);
    Dl_info info;
    char line[96];
    if (p->depth < 3) { ++p->depth; return _URC_NO_REASON; } // the hook and the blit itself
    if (dladdr((void *)ip, &info) && info.dli_fname) {
        const char *base = std::strrchr(info.dli_fname, '/');
        base = base ? base + 1 : info.dli_fname;
        if (info.dli_sname) std::snprintf(line, sizeof line, " %d:%s:%.36s", p->depth, base, info.dli_sname);
        else std::snprintf(line, sizeof line, " %d:%s+%lx", p->depth, base, (unsigned long)(ip - (uintptr_t)info.dli_fbase));
    } else std::snprintf(line, sizeof line, " %d:?", p->depth);
    *p->out += line;
    return ++p->depth > 14 ? _URC_END_OF_STACK : _URC_NO_REASON;
}

// What a write looked like and whether it was taken for a dab: two of each are kept per report.
void probeStack(int rows, int cols, unsigned kinds, bool accepted) {
    std::lock_guard<std::mutex> lock(gProbeMutex);
    int &count = accepted ? gProbeCount : gProbeSkipped;
    if (count >= 2) return;
    ++count;
    char head[72];
    std::snprintf(head, sizeof head, "%s %dx%d kinds=%u:", accepted ? "dab" : "skip", cols, rows, kinds);
    std::string text = head;
    ProbeScan scan{&text, 0};
    _Unwind_Backtrace(probeStep, &scan);
    gProbeText += text;
    gProbeText += '\n';
}

// Which blend ids were written while drawing in dab mode: the first few distinct ones, with counts.
struct OpSeen { long long id = 0; long long count = 0; };
OpSeen gOpsSeen[6];
std::mutex gOpsMutex;
void noteOp(long long id) {
    std::lock_guard<std::mutex> lock(gOpsMutex);
    for (OpSeen &o : gOpsSeen) {
        if (o.count > 0 && o.id == id) { ++o.count; return; }
        if (o.count == 0) { o.id = id; o.count = 1; return; }
    }
}
std::string unpack(long long id) {
    std::string s;
    for (int i = 0; i < 8; ++i) { const char c = (char)((id >> (8 * i)) & 0x7f); if (c) s += c; }
    return s;
}

std::atomic<long long> gDabMixed{0};

// The dab-mode part of the report: what was mixed, which blend ids were written, what stacks looked like.
std::string dabDiagText(bool clear) {
    std::string out;
    if (gDabMixed.load() == 0 && gProbeCount == 0 && gProbeSkipped == 0) return out;
    char line[160];
    std::snprintf(line, sizeof line, "dab mode: %lld mixed, engine ranges %d, core lib %s\n", gDabMixed.load(),
                  gEngineRangeCount.load(), gCoreEnd ? "found" : "missing");
    out += line;
    out += "blend ids written while drawing:";
    {
        std::lock_guard<std::mutex> ol(gOpsMutex);
        for (OpSeen &o : gOpsSeen) {
            if (o.count == 0) continue;
            std::snprintf(line, sizeof line, " %s x%lld", unpack(o.id).c_str(), o.count);
            out += line;
            if (clear) o = OpSeen();
        }
    }
    out += "\n";
    std::lock_guard<std::mutex> pl(gProbeMutex);
    out += gProbeText;
    if (clear) { gProbeText.clear(); gProbeCount = 0; gProbeSkipped = 0; gDabMixed = 0; }
    return out;
}

// sRGB byte <-> linear light tables.
struct Tables {
    float toLinear[256];
    uint8_t toByte[16384];
    Tables() {
        for (int i = 0; i < 256; ++i) toLinear[i] = toLin(i / 255.0f);
        for (int i = 0; i < 16384; ++i)
            toByte[i] = (uint8_t)(toSrgbF(i / 16383.0f) * 255.0f + 0.5f);
    }
};
const Tables &tables() {
    static const Tables t;
    return t;
}

// The same blend Krita's copy / normal ops do on BGRA 8-bit pixels, in linear light.
void linearBlend8(bool over, uint8_t *dst, int dstStride, const uint8_t *src, int srcStride,
                  const uint8_t *mask, int maskStride, int rows, int cols, float opacity) {
    const Tables &T = tables();
    const int srcStep = srcStride == 0 ? 0 : 4;
    for (int y = 0; y < rows; ++y) {
        uint8_t *d = dst + (ptrdiff_t)y * dstStride;
        const uint8_t *s = src + (ptrdiff_t)y * srcStride;
        const uint8_t *m = mask ? mask + (ptrdiff_t)y * maskStride : nullptr;
        for (int x = 0; x < cols; ++x, d += 4, s += srcStep) {
            const float f = opacity * (m ? m[x] * (1.0f / 255.0f) : 1.0f);
            if (f <= 0.0f) continue;
            const float sa = s[3] * (1.0f / 255.0f), da = d[3] * (1.0f / 255.0f);
            float outA, t;
            if (over) {
                const float a = sa * f;
                if (a <= 0.0f) continue;
                outA = a + da * (1.0f - a);
                t = a / outA;
            } else {
                outA = da + (sa - da) * f;
                if (outA <= 0.0f) { d[3] = 0; continue; }
                t = sa * f / outA;
            }
            t = clamp01f(t);
            if (t >= 0.9999f) {
                d[0] = s[0]; d[1] = s[1]; d[2] = s[2];
            } else if (t > 0.0001f) {
                for (int c = 0; c < 3; ++c) {
                    if (d[c] == s[c]) continue;
                    const float lin = T.toLinear[d[c]] + (T.toLinear[s[c]] - T.toLinear[d[c]]) * t;
                    d[c] = T.toByte[(int)(clamp01f(lin) * 16383.0f + 0.5f)];
                }
            }
            d[3] = (uint8_t)(outA * 255.0f + 0.5f);
        }
    }
}

// 16-bit version of the above, for canvases and dab buffers with 16 bits per channel.
struct Tables16 {
    float toLinear[65536];
    uint16_t toWord[65536];
    Tables16() {
        for (int i = 0; i < 65536; ++i) {
            toLinear[i] = toLin(i / 65535.0f);
            toWord[i] = (uint16_t)(toSrgbF(i / 65535.0f) * 65535.0f + 0.5f);
        }
    }
};
const Tables16 &tables16() {
    static const Tables16 t;
    return t;
}

void linearBlend16(bool over, uint8_t *dst, int dstStride, const uint8_t *src, int srcStride,
                   const uint8_t *mask, int maskStride, int rows, int cols, float opacity) {
    const Tables16 &T = tables16();
    const int srcStep = srcStride == 0 ? 0 : 4;
    for (int y = 0; y < rows; ++y) {
        uint16_t *d = (uint16_t *)(dst + (ptrdiff_t)y * dstStride);
        const uint16_t *s = (const uint16_t *)(src + (ptrdiff_t)y * srcStride);
        const uint8_t *m = mask ? mask + (ptrdiff_t)y * maskStride : nullptr;
        for (int x = 0; x < cols; ++x, d += 4, s += srcStep) {
            const float f = opacity * (m ? m[x] * (1.0f / 255.0f) : 1.0f);
            if (f <= 0.0f) continue;
            const float sa = s[3] * (1.0f / 65535.0f), da = d[3] * (1.0f / 65535.0f);
            float outA, t;
            if (over) {
                const float a = sa * f;
                if (a <= 0.0f) continue;
                outA = a + da * (1.0f - a);
                t = a / outA;
            } else {
                outA = da + (sa - da) * f;
                if (outA <= 0.0f) { d[3] = 0; continue; }
                t = sa * f / outA;
            }
            t = clamp01f(t);
            if (t >= 0.9999f) {
                d[0] = s[0]; d[1] = s[1]; d[2] = s[2];
            } else if (t > 0.0001f) {
                for (int c = 0; c < 3; ++c) {
                    if (d[c] == s[c]) continue;
                    const float lin = T.toLinear[d[c]] + (T.toLinear[s[c]] - T.toLinear[d[c]]) * t;
                    d[c] = T.toWord[(int)(clamp01f(lin) * 65535.0f + 0.5f)];
                }
            }
            d[3] = (uint16_t)(outA * 65535.0f + 0.5f);
        }
    }
}

// ---- Dab mode: the other painting engines ---------------------------------------------------
// The dab is paint from the brush: Wetness is how strongly it counts in the mix. The dirty brush
// picks up the colour of the canvas under the dab and contaminates the dab's paint with it (a
// brush with a coloured RGBA tip has a colour per pixel; each one is contaminated the same way).
// "Preserve loaded" off only applies to single-colour dabs.
template <typename T>
void dabBlendT(bool over, uint8_t *dst, int dstStride, const uint8_t *src, int srcStride,
               const uint8_t *mask, int maskStride, int rows, int cols, float opacity) {
    const T *useSrc = (const T *)src;
    int useStride = srcStride;
    T solid[4];
    static thread_local std::vector<T> tmp;
    float amount = gDirtiness.load(std::memory_order_relaxed) * gFactorDirt.load(std::memory_order_relaxed);
    float weight = 0.0f, dirtRgb[3] = {0, 0, 0}, loadedRgb[3] = {0, 0, 0};
    bool useLoaded = false;
    {
        std::lock_guard<std::mutex> lock(gDirtMutex);
        if (amount > 0.0f) { // pick up the canvas colour under the dab
            float sum[3] = {0, 0, 0}, sumA = 0;
            const int stepY = std::max(1, rows / 8), stepX = std::max(1, cols / 8);
            for (int y = 0; y < rows; y += stepY) {
                const T *p = (const T *)(dst + (ptrdiff_t)y * dstStride);
                for (int x = 0; x < cols; x += stepX) {
                    const float a = p[x * 4 + 3] / MAX<T>;
                    sum[0] += p[x * 4 + 2] / MAX<T> * a; sum[1] += p[x * 4 + 1] / MAX<T> * a;
                    sum[2] += p[x * 4 + 0] / MAX<T> * a; sumA += a;
                }
            }
            if (sumA > 0.0f) {
                const float c[3] = {sum[0] / sumA, sum[1] / sumA, sum[2] / sumA};
                if (gDirt.weight < 0.001f) {
                    for (int k = 0; k < 3; ++k) gDirt.rgb[k] = c[k];
                } else {
                    float mixed[3];
                    InkModel::mix(InkModel::encode(gDirt.rgb[0], gDirt.rgb[1], gDirt.rgb[2]),
                                  InkModel::encode(c[0], c[1], c[2]), 0.25f, mixed, 1.0f, mixingStrength());
                    for (int k = 0; k < 3; ++k) gDirt.rgb[k] = mixed[k];
                }
                gDirt.weight += (1.0f - gDirt.weight) * std::min(1.0f, amount) * 0.15f;
            }
        }
        weight = gDirt.weight;
        for (int k = 0; k < 3; ++k) { dirtRgb[k] = gDirt.rgb[k]; loadedRgb[k] = gLoaded.rgb[k]; }
        useLoaded = gLoaded.valid;
    }
    const bool dirty = amount > 0.0f && weight >= 0.003f;
    if (srcStride == 0 && (dirty || useLoaded)) { // one colour for the whole dab
        const T *s = (const T *)src;
        float base[3] = {s[2] / MAX<T>, s[1] / MAX<T>, s[0] / MAX<T>};
        if (useLoaded) for (int k = 0; k < 3; ++k) base[k] = loadedRgb[k];
        float rgb[3] = {base[0], base[1], base[2]};
        if (dirty)
            InkModel::mix(InkModel::encode(base[0], base[1], base[2]),
                          InkModel::encode(dirtRgb[0], dirtRgb[1], dirtRgb[2]), weight, rgb, 1.0f, mixingStrength());
        solid[2] = channelOf<T>(rgb[0]); solid[1] = channelOf<T>(rgb[1]); solid[0] = channelOf<T>(rgb[2]);
        solid[3] = s[3];
        useSrc = solid;
    } else if (srcStride != 0 && dirty) { // a colour per pixel
        const float strength = mixingStrength();
        const typename InkModel::State dirt = InkModel::encode(dirtRgb[0], dirtRgb[1], dirtRgb[2]);
        tmp.resize((size_t)rows * cols * 4);
        uint64_t lastKey = ~0ull;
        T lastOut[3] = {0, 0, 0};
        for (int y = 0; y < rows; ++y) {
            const T *sp = (const T *)(src + (ptrdiff_t)y * srcStride);
            T *o = tmp.data() + (size_t)y * cols * 4;
            for (int x = 0; x < cols; ++x, sp += 4, o += 4) {
                o[0] = sp[0]; o[1] = sp[1]; o[2] = sp[2]; o[3] = sp[3];
                if (sp[3] == 0) continue;
                const uint64_t key = keyOf(sp);
                if (key != lastKey) {
                    float rgb[3];
                    InkModel::mix(stateOf<InkModel>(sp), dirt, weight, rgb, 1.0f, strength);
                    lastOut[0] = channelOf<T>(rgb[2]); lastOut[1] = channelOf<T>(rgb[1]); lastOut[2] = channelOf<T>(rgb[0]);
                    lastKey = key;
                }
                o[0] = lastOut[0]; o[1] = lastOut[1]; o[2] = lastOut[2];
            }
        }
        useSrc = tmp.data();
        useStride = cols * 4 * (int)sizeof(T);
    }
    blendRect<InkModel, T>(over, dst, dstStride, (const uint8_t *)useSrc, useStride, mask, maskStride, rows, cols,
                           clamp01f(opacity), true, 1.0f - clamp01f(gEdgeDarkness.load(std::memory_order_relaxed)));
}

void dabBlend(Kind kind, uint8_t *dst, int dstStride, const uint8_t *src, int srcStride,
              const uint8_t *mask, int maskStride, int rows, int cols, float opacity) {
    gStats[MIXED].fetch_add(1, std::memory_order_relaxed);
    gDabMixed.fetch_add(1, std::memory_order_relaxed);
    const bool over = kind == OVER || kind == OVER16;
    if (kind >= OVER16) dabBlendT<uint16_t>(over, dst, dstStride, src, srcStride, mask, maskStride, rows, cols, opacity);
    else dabBlendT<uint8_t>(over, dst, dstStride, src, srcStride, mask, maskStride, rows, cols, opacity);
    tlLastPigmentNs = nowNs();
}

void hookedVirtual(const void *self, const void *params) {
    const VirtualFn original = originalFor(self);
    if (!original) return; // cannot happen: only patched vtables lead here
    if (gMode.load(std::memory_order_relaxed) == MODE_OFF || !gEdgeFix.load(std::memory_order_relaxed) ||
        readAt<long long>(params, PI_FLAGS + 16) != 0) { // channel flags set: leave to Krita
        original(self, params);
        return;
    }
    uint8_t *dst = readAt<uint8_t *>(params, PI_DST);
    const uint8_t *src = readAt<const uint8_t *>(params, PI_SRC);
    const int dstStride = readAt<int>(params, PI_DST_STRIDE), srcStride = readAt<int>(params, PI_SRC_STRIDE);
    const int rows = readAt<int>(params, PI_ROWS), cols = readAt<int>(params, PI_COLS);
    const float opacity = readAt<float>(params, PI_OPACITY);
    const int maskStride = readAt<int>(params, PI_MASK_STRIDE);
    const uint8_t *mask = readAt<const uint8_t *>(params, PI_MASK);
    const bool sane = dst && src && rows >= 1 && rows <= 16384 && cols >= 1 && cols <= 16384 &&
                      dstStride > 0 && dstStride < (1 << 26) && srcStride >= 0 && srcStride < (1 << 26) &&
                      maskStride >= 0 && maskStride < (1 << 26) && opacity >= 0.0f && opacity <= 1.0001f;
    if (!sane) { original(self, params); return; }
    const Kind kind = classify(self);
    const bool dabMode = gMode.load(std::memory_order_relaxed) == MODE_DAB;
    if (dabMode) {
        // Krita's own blend multiplies opacity by flow (ParameterInfo.flow follows opacity); so do we.
        const float flowField = readAt<float>(params, PI_OPACITY + 4);
        const float flow = flowField > 0.0f && flowField <= 1.0001f ? flowField : 1.0f;
        const float dabOpacity = opacity * flow;
        const bool drawing = nowNs() < gActiveUntilNs.load(std::memory_order_relaxed);
        if (drawing) noteOp(kind == OVER || kind == OVER16 ? 0x6c616d726f6eLL /* "normal" */
                            : kind == COPY || kind == COPY16 ? 0x79706f63LL /* "copy" */
                            : gId ? pack(gId(self)) : 0);
        if (kind == BAD_FORMAT || kind == BAD_MODE || !drawing) { original(self, params); return; }
        DiagCall dc;
        diagBegin(dc, false, kind, dst, dstStride, src, srcStride, mask, maskStride, rows, cols, dabOpacity);
        dc.flow = flow;
        const unsigned sk = dc.skKnown ? dc.sk : stackKinds();
        const bool engine = ((sk & SK_ENGINE) || (sk & SK_STROKE)) && !(sk & SK_COMPOSITE);
        if (gDiagOn.load(std::memory_order_relaxed) && rows * cols <= 1024 * 1024) probeStack(rows, cols, sk, engine);
        dc.onStack = engine; dc.onStackKnown = true;
        if (!engine) {
            original(self, params);
            diagEnd(dc, BR_B_DABPASS, dst, dstStride);
            return;
        }
        dabBlend(kind, dst, dstStride, src, srcStride, mask, maskStride, rows, cols, dabOpacity);
        diagEnd(dc, BR_B_DAB, dst, dstStride);
        return;
    }
    if (kind == BAD_FORMAT || kind == BAD_MODE) { original(self, params); return; }

    DiagCall dc;
    diagBegin(dc, false, kind, dst, dstStride, src, srcStride, mask, maskStride, rows, cols, opacity);
    const bool fresh = dc.fresh; // this thread just mixed a dab
    const bool drawing = dc.drawing;
    // Only the writes of the stroke itself are changed, never layer or tile compositing: that runs on
    // this thread too, right after a dab, and Krita's own blend must be left to do it.
    auto stack = [&]() -> unsigned {
        if (!dc.skKnown) { dc.sk = stackKinds(); dc.skKnown = true; dc.onStack = (dc.sk & SK_SMUDGE) != 0; dc.onStackKnown = true; }
        return dc.sk;
    };
    if (kind < OVER16) {
        // 8-bit write: the final write of a dab (old engine), or a blend step of the new engine.
        bool strokeWrite = false;
        if (fresh || drawing) {
            const unsigned k = stack();
            strokeWrite = !(k & SK_COMPOSITE) && ((k & (SK_SMUDGE | SK_STROKE)) || (fresh && dc.fromPrev));
        }
        if (!strokeWrite) {
            original(self, params);
            diagEnd(dc, BR_B_PASS, dst, dstStride);
            return;
        }
        linearBlend8(kind == OVER, dst, dstStride, src, srcStride, mask, maskStride, rows, cols, opacity);
        gFinalBlends.fetch_add(1, std::memory_order_relaxed);
        diagEnd(dc, BR_B_LINEAR, dst, dstStride);
    } else {
        // 16-bit. Right after a mixing step, a write whose source is that step's result is the final
        // write of a dab of the new engine (the diagnostic shows these arriving here as soft-edged
        // copies). Krita's own blend fades the edge in gamma space and darkens it: fade in linear light.
        if (fresh && dc.fromPrev && gFixFinalViaA.load(std::memory_order_relaxed)) {
            linearBlend16(kind == OVER16, dst, dstStride, src, srcStride, mask, maskStride, rows, cols, opacity);
            gFinal16.fetch_add(1, std::memory_order_relaxed);
            diagEnd(dc, BR_B_LINEAR, dst, dstStride);
            return;
        }
        // Any other 16-bit blend step of the new engine.
        if (fresh || !drawing || !(stack() & SK_SMUDGE) || (dc.sk & SK_COMPOSITE)) {
            original(self, params);
            diagEnd(dc, BR_B_PASS, dst, dstStride);
            return;
        }
        pigmentBlend(kind, dst, dstStride, src, srcStride, mask, maskStride, rows, cols, opacity);
        gNewSteps.fetch_add(1, std::memory_order_relaxed);
        diagEnd(dc, BR_B_PIGMENT, dst, dstStride);
    }
}

#if defined(__aarch64__)
// The vtable slot and parameter layout were read from this exact library. Make sure the library
// we are running against still has the code they came from.
bool wrapperMatchesDecoded() {
    const uint32_t *w = (const uint32_t *)gOriginal;
    for (int i = 0; i < 64; ++i) {
        if (w[i] != 0xf9400908u) continue; // ldr x8, [x8, #16]
        for (int j = i + 1; j < i + 7; ++j)
            if (w[j] == 0xd63f0100u) return true; // blr x8
    }
    return false;
}
#endif

// Runs Krita's own copy op through the slot with our assumed layout and checks the result.
bool layoutSelfTest(const void *op, VirtualFn fn) {
    alignas(16) unsigned char pi[192];
    std::memset(pi, 0, sizeof pi);
    uint8_t dst[4] = {10, 20, 30, 255};
    const uint8_t src[4] = {110, 120, 130, 255};
    auto put = [&](int off, auto v) { std::memcpy(pi + off, &v, sizeof v); };
    put(PI_DST, (uint8_t *)dst); put(PI_DST_STRIDE, (int)4);
    put(PI_SRC, (const uint8_t *)src); put(PI_SRC_STRIDE, (int)4);
    put(PI_MASK, (const uint8_t *)nullptr); put(PI_MASK_STRIDE, (int)0);
    put(PI_ROWS, (int)1); put(PI_COLS, (int)1);
    put(PI_OPACITY, 0.5f); put(PI_OPACITY + 4, 1.0f); put(PI_OPACITY + 8, 1.0f);
    float *lastOpacity = (float *)(pi + PI_OPACITY);
    put(64, lastOpacity);
    fn(op, pi);
    return std::abs((int)dst[0] - 60) <= 1 && std::abs((int)dst[1] - 70) <= 1 &&
           std::abs((int)dst[2] - 80) <= 1 && dst[3] == 255;
}

int protectionOf(uintptr_t addr);

// Returns the status code (1 = active).
int installEdgeFix() {
    if (gEdgeStatus.load() == 1) return 1;
    void *lib = dlopen(PIGMENT_LIB, RTLD_NOW | RTLD_NOLOAD);
    if (!lib || !gOriginal || gSmudgeTextEnd == 0) return gEdgeStatus = 2;
    using InstanceFn = void *(*)();
    using SpaceOfFn = const void *(*)(void *, const void *);
    using OpOfFn = const void *(*)(const void *, const QtArray &, const void *);
    InstanceFn instance = (InstanceFn)dlsym(lib, "_ZN20KoColorSpaceRegistry8instanceEv");
    SpaceOfFn rgb8 = (SpaceOfFn)dlsym(lib, "_ZN20KoColorSpaceRegistry4rgb8EPK14KoColorProfile");
    SpaceOfFn rgb16 = (SpaceOfFn)dlsym(lib, "_ZN20KoColorSpaceRegistry5rgb16EPK14KoColorProfile");
    OpOfFn opOf = (OpOfFn)dlsym(lib, "_ZNK12KoColorSpace11compositeOpERK7QStringPKS_");
    if (!instance || !rgb8 || !rgb16 || !opOf) return gEdgeStatus = 2;
#if defined(__aarch64__)
    if (!wrapperMatchesDecoded()) return gEdgeStatus = 3;
#endif
    void *registry = instance();
    if (!registry) return gEdgeStatus = 2;
    const void *spaces[2] = {rgb8(registry, nullptr), rgb16(registry, nullptr)};
    const QtArray copyId{nullptr, u"copy", 4}, normalId{nullptr, u"normal", 6};
    const void *testOp = nullptr;
    VtEntry found[16];
    int count = 0;
    for (const void *space : spaces) {
        if (!space) continue;
        for (const QtArray *id : {&copyId, &normalId}) {
            const void *op = opOf(space, *id, nullptr);
            if (!op) continue;
            void **vt = *(void ***)op;
            bool known = false;
            for (int i = 0; i < count; ++i) known = known || found[i].vtable == vt;
            if (known || count >= 16) continue;
            found[count++] = {vt, (VirtualFn)vt[VTABLE_SLOT]};
            if (!testOp && space == spaces[0] && id == &copyId) testOp = op;
        }
    }
    if (count == 0 || !testOp) return gEdgeStatus = 2;
    if (!layoutSelfTest(testOp, found[0].original)) {
        // found[0] is the 8-bit copy op's vtable when it was found first, which it is by construction above
        return gEdgeStatus = 4;
    }
    const size_t pageSize = (size_t)sysconf(_SC_PAGESIZE);
    for (int i = 0; i < count; ++i) {
        gVt[i] = found[i];
        const uintptr_t page = (uintptr_t)&found[i].vtable[VTABLE_SLOT] & ~((uintptr_t)pageSize - 1);
        const int old = protectionOf(page);
        if (mprotect((void *)page, pageSize, PROT_READ | PROT_WRITE) != 0) continue;
        gVtCount = i + 1;
        __atomic_store_n(&found[i].vtable[VTABLE_SLOT], (void *)&hookedVirtual, __ATOMIC_SEQ_CST);
        mprotect((void *)page, pageSize, old);
    }
    LOGI("edge fix active on %d op classes", gVtCount);
    return gEdgeStatus = gVtCount > 0 ? 1 : 2;
}

// Protection of the page holding addr, so it can be restored after writing.
int protectionOf(uintptr_t addr) {
    FILE *f = std::fopen("/proc/self/maps", "r");
    if (!f) return PROT_READ;
    char line[512];
    int prot = PROT_READ;
    while (std::fgets(line, sizeof line, f)) {
        unsigned long lo, hi;
        char p[5];
        if (std::sscanf(line, "%lx-%lx %4s", &lo, &hi, p) == 3 && addr >= lo && addr < hi) {
            prot = (p[0] == 'r' ? PROT_READ : 0) | (p[1] == 'w' ? PROT_WRITE : 0);
            break;
        }
    }
    std::fclose(f);
    return prot;
}

struct Search { void **slot; uintptr_t textBegin; uintptr_t textEnd; };

int findSlot(struct dl_phdr_info *info, size_t, void *data) {
    if (!info->dlpi_name || !std::strstr(info->dlpi_name, SMUDGE_LIB)) return 0;
    const ElfW(Dyn) *dyn = nullptr;
    for (int i = 0; i < info->dlpi_phnum; ++i)
        if (info->dlpi_phdr[i].p_type == PT_DYNAMIC)
            dyn = (const ElfW(Dyn) *)(info->dlpi_addr + info->dlpi_phdr[i].p_vaddr);
    if (!dyn) return 0;
    for (int i = 0; i < info->dlpi_phnum; ++i) { // the smudge engine's code, to recognise it on a call stack
        const ElfW(Phdr) &ph = info->dlpi_phdr[i];
        if (ph.p_type == PT_LOAD && (ph.p_flags & PF_X)) {
            ((Search *)data)->textBegin = info->dlpi_addr + ph.p_vaddr;
            ((Search *)data)->textEnd = info->dlpi_addr + ph.p_vaddr + ph.p_memsz;
        }
    }

    // Android leaves these addresses unrelocated; glibc (used in host tests) does not.
    auto at = [&](ElfW(Addr) p) { return p < info->dlpi_addr ? info->dlpi_addr + p : p; };
    const ElfW(Sym) *symtab = nullptr;
    const char *strtab = nullptr;
    const ElfW(Rela) *rel = nullptr;
    size_t relSize = 0;
    for (; dyn->d_tag != DT_NULL; ++dyn) {
        if (dyn->d_tag == DT_SYMTAB) symtab = (const ElfW(Sym) *)at(dyn->d_un.d_ptr);
        else if (dyn->d_tag == DT_STRTAB) strtab = (const char *)at(dyn->d_un.d_ptr);
        else if (dyn->d_tag == DT_JMPREL) rel = (const ElfW(Rela) *)at(dyn->d_un.d_ptr);
        else if (dyn->d_tag == DT_PLTRELSZ) relSize = dyn->d_un.d_val;
    }
    if (!symtab || !strtab || !rel) return 0;
    for (size_t i = 0; i < relSize / sizeof(ElfW(Rela)); ++i) {
        const char *name = strtab + symtab[ELF64_R_SYM(rel[i].r_info)].st_name;
        if (std::strcmp(name, SYM_COMPOSITE) == 0) {
            ((Search *)data)->slot = (void **)(info->dlpi_addr + rel[i].r_offset);
            return 1;
        }
    }
    return 0;
}

bool install() {
    std::lock_guard<std::mutex> lock(gMutex);
    if (gInstalled) return true;
    // RTLD_NOLOAD: never load Krita ourselves; wait until the app has done it.
    void *smudge = dlopen(SMUDGE_LIB, RTLD_NOW | RTLD_NOLOAD);
    void *lib = dlopen(PIGMENT_LIB, RTLD_NOW | RTLD_NOLOAD);
    if (!smudge || !lib) { LOGI("Krita libraries not loaded yet"); return false; }

    gOriginal = (CompositeFn)dlsym(lib, SYM_COMPOSITE);
    gId = (IdFn)dlsym(lib, "_ZNK13KoCompositeOp2idEv");
    gSpace = (SpaceFn)dlsym(lib, "_ZNK13KoCompositeOp10colorSpaceEv");
    gSpaceId = (SpaceIdFn)dlsym(lib, "_ZNK12KoColorSpace2idEv");
    if (!gOriginal || !gId || !gSpace || !gSpaceId) { LOGI("symbol missing"); return false; }

    Search search{nullptr, 0, 0};
    dl_iterate_phdr(findSlot, &search);
    if (!search.slot) { LOGI("call slot not found"); return false; }

    const uintptr_t page = (uintptr_t)search.slot & ~((uintptr_t)sysconf(_SC_PAGESIZE) - 1);
    const size_t len = (size_t)sysconf(_SC_PAGESIZE);
    const int old = protectionOf(page);
    if (mprotect((void *)page, len, PROT_READ | PROT_WRITE) != 0) { LOGI("mprotect failed"); return false; }
    __atomic_store_n(search.slot, (void *)&hookedComposite, __ATOMIC_SEQ_CST);
    mprotect((void *)page, len, old);
    gSmudgeTextBegin = search.textBegin;
    gSmudgeTextEnd = search.textEnd;
    gInstalled = true;
    LOGI("hook installed");
    return true;
}

} // namespace

// mode: 0 off, 1 pigment mixing. rgb: current brush colour as 0xRRGGBB.
// edgeFix: linear-light soft edges and new smudge engine support.
extern "C" JNIEXPORT jboolean JNICALL
Java_com_reverie_paint_core_PigmentNative_nativeSetParams(JNIEnv *, jclass, jint mode,
                                                          jfloat brightness, jfloat wetness,
                                                          jfloat richness, jfloat dirtiness,
                                                          jboolean preserve, jboolean alphaFade,
                                                          jboolean edgeFix, jint rgb) {
    gBrightness = brightness;
    gWetness = wetness;
    gRichness = richness;
    (void)tables16(); // build the 16-bit tables now, not in the middle of the first dab
    gDirtiness = dirtiness;
    gPreserve = preserve == JNI_TRUE;
    gAlphaFade = alphaFade == JNI_TRUE;
    gEdgeFix = edgeFix == JNI_TRUE;
    const uint32_t newRgb = (uint32_t)rgb & 0x01ffffffu;
    if (newRgb != gBrushRgb.load() && preserve) { // clean reload: a new main colour starts clean
        std::lock_guard<std::mutex> lock(gDirtMutex);
        gLoaded = Loaded();
        gCarry = Carry();
        gBrush = Dirty();
    }
    gBrushRgb = newRgb;
    gMode = mode;
    if (mode == MODE_DAB) refreshEngineRanges();
    const bool ok = install();
    if (ok && gEdgeFix && (gEdgeStatus.load() == 0 || gEdgeStatus.load() == 2)) installEdgeFix();
    return ok ? JNI_TRUE : JNI_FALSE;
}

// How the pen scales the sliders right now (already evaluated from the dynamics curves).
// Called with every batch of stroke input, so it also marks that a stroke is being drawn.
extern "C" JNIEXPORT void JNICALL
Java_com_reverie_paint_core_PigmentNative_nativeSetFactors(JNIEnv *, jclass, jfloat wet, jfloat rich, jfloat dirt) {
    gFactorWet.store(wet, std::memory_order_relaxed);
    gFactorRich.store(rich, std::memory_order_relaxed);
    gFactorDirt.store(dirt, std::memory_order_relaxed);
    gActiveUntilNs.store(nowNs() + 400000000LL, std::memory_order_relaxed);
}

// Washes the brush: forgets everything it has picked up.
extern "C" JNIEXPORT void JNICALL
Java_com_reverie_paint_core_PigmentNative_nativeCleanBrush(JNIEnv *, jclass) {
    std::lock_guard<std::mutex> lock(gDirtMutex);
    gDirt = DirtState();
    gLoaded = Loaded();
    gCarry = Carry();
    gBrush = Dirty();
}

// A new stroke begins. With "clean reload" the brush is loaded with the main colour again; without it,
// the stroke carries on with the colour the last dab of the previous stroke ended with.
extern "C" JNIEXPORT void JNICALL
Java_com_reverie_paint_core_PigmentNative_nativeStrokeStart(JNIEnv *, jclass) {
    if (gMode.load() != MODE_OFF && gEdgeFix.load() && gInstalled && gEdgeStatus.load() == 2) installEdgeFix();
    gActiveUntilNs.store(nowNs() + 400000000LL, std::memory_order_relaxed);
    if (gMode.load() == MODE_DAB) refreshEngineRanges(); // engine libraries may have been loaded since
    std::lock_guard<std::mutex> lock(gDirtMutex);
    gDirt = DirtState();
    gBrush.pickValid = false;  // every stroke picks up afresh, from where the brush stands
    gBrush.w = 0.0f;
    if (gPreserve.load()) { // clean reload: the brush is loaded with the main colour again
        gBrush.baseValid = false;
        gCarry = Carry();
        return;
    }
    // Without it the stroke carries on with the colour the brush ended the previous one with.
    if (gCarry.lastValid) {
        for (int k = 0; k < 3; ++k) gBrush.base[k] = gCarry.last[k];
        gBrush.baseValid = true;
    }
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_reverie_paint_core_PigmentNative_nativeStat(JNIEnv *, jclass, jint which) {
    if (which == 5) return (jlong)gSeenFormat.load();
    if (which == 6) return (jlong)gSeenMode.load();
    if (which == 7) return (jlong)gFinalBlends.load();
    if (which == 8) return (jlong)gNewSteps.load();
    if (which == 9) return (jlong)gEdgeStatus.load();
    if (which == 10) return (jlong)gFinalViaA.load();
    if (which == 11) return (jlong)gFinal16.load();
    return which >= 0 && which < STATS ? (jlong)gStats[which].load() : 0;
}

// Text report of what the blend calls looked like (see the diagnostic section). clear: start a new report.
extern "C" JNIEXPORT jstring JNICALL
Java_com_reverie_paint_core_PigmentNative_nativeDiagDump(JNIEnv *env, jclass, jboolean clear) {
    const std::string text = diagText(clear == JNI_TRUE);
    return env->NewStringUTF(text.c_str());
}

// Turns the diagnostic and the new-engine fix on or off (for comparing the two).
extern "C" JNIEXPORT void JNICALL
Java_com_reverie_paint_core_PigmentNative_nativeSetDebug(JNIEnv *, jclass, jboolean diag, jboolean fixFinalViaA) {
    gDiagOn = diag == JNI_TRUE;
    gFixFinalViaA = fixFinalViaA == JNI_TRUE;
}

// How dark the soft edge of a dab engine's pigment mix may get, 0..1 (see gEdgeDarkness).
extern "C" JNIEXPORT void JNICALL
Java_com_reverie_paint_core_PigmentNative_nativeSetEdgeDarkness(JNIEnv *, jclass, jfloat darkness) {
    gEdgeDarkness = darkness;
}

// How much of the loaded colour the brush deposits now (see gDepositF).
extern "C" JNIEXPORT void JNICALL
Java_com_reverie_paint_core_PigmentNative_nativeSetDepositFactor(JNIEnv *, jclass, jfloat deposit) {
    gDepositF = deposit;
}
