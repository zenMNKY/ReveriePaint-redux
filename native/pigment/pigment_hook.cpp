// SPDX-License-Identifier: GPL-3.0-or-later
// Redirects the blend call made by Krita's Color Smudge engine to pigment mixing.
// Only the call slot inside libkritacolorsmudgepaintop.so is changed, so other
// brush engines, layer blending and filters are not affected.
// Needs no Krita or Qt headers: it matches the exported symbols of the prebuilt libraries.
#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <link.h>
#include <sys/mman.h>
#include <unistd.h>
#include <atomic>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <mutex>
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
enum Mode { MODE_OFF = 0, MODE_PIGMENT = 1 };
std::atomic<int> gMode{MODE_OFF};
std::atomic<float> gBrightness{0.0f};   // 0..1, how far the mix is lightened
std::atomic<float> gWetness{1.0f};      // 0..1, how strongly the brush paint counts in the mix
std::atomic<float> gRichness{1.0f};     // 0..1 slider; 0 = plain-ish blend, 1 = full pigment mixing
std::atomic<float> gPressure{1.0f};     // latest pen pressure, 0..1
std::atomic<bool> gWetDynamics{false};  // wetness follows its pressure curve
std::atomic<bool> gRichDynamics{false}; // richness follows its pressure curve
std::atomic<uint32_t> gBrushRgb{0x01000000u}; // 0x00RRGGBB; bit 24 set = unknown
std::atomic<float> gDirtiness{0.0f};    // 0..1, how fast the brush gets dirty (0 = stays clean)
std::atomic<bool> gPreserve{true};      // true: each stroke starts with the main colour; false: it starts with the dirty colour
std::atomic<bool> gAlphaFade{false};    // test switch: plain mixing on nearly transparent pixels
std::atomic<bool> gDirtDynamics{false}; // dirtiness follows its pressure curve
float gCurveWet[33], gCurveRich[33], gCurveDirty[33]; // pressure curves, evenly spaced samples
constexpr int CURVE_SAMPLES = 33;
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
float curveAt(const float *curve) {
    const float p = clamp01f(gPressure.load(std::memory_order_relaxed)) * (CURVE_SAMPLES - 1);
    const int i = std::min((int)p, CURVE_SAMPLES - 2);
    return curve[i] + (curve[i + 1] - curve[i]) * (p - i);
}

// Wetness of the brush paint for this dab (pressure curve applied).
float paintWetness() {
    float w = gWetness.load(std::memory_order_relaxed);
    if (gWetDynamics.load(std::memory_order_relaxed)) w *= curveAt(gCurveWet);
    return std::max(0.05f, w);
}

// Ink Studio's mixing strength: the richness slider (pressure curve applied) mapped to 0.35..1.
float mixingStrength() {
    float r = gRichness.load(std::memory_order_relaxed);
    if (gRichDynamics.load(std::memory_order_relaxed)) r *= curveAt(gCurveRich);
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

// Called for the dab that adds the loaded paint. The brush picks up the colour of the canvas
// it is on and gets dirtier by `dirtiness`; the dirt contaminates the picked-up colour (dst),
// mixed with the pigment method. Returns the paint colour to use: the main colour, or the
// colour the stroke was started with when "preserve loaded" is off.
template <typename T>
const T *applyDirt(uint8_t *dst, int dstStride, int rows, int cols, const T *paint, T out[4]) {
    float amount = gDirtiness.load(std::memory_order_relaxed);
    if (amount <= 0.0f) return paint;
    if (gDirtDynamics.load(std::memory_order_relaxed)) amount *= curveAt(gCurveDirty);
    float weight, dirtRgb[3], loadedRgb[3];
    bool useLoaded;
    {
        std::lock_guard<std::mutex> lock(gDirtMutex);
        // Average colour of the canvas under the brush, weighted by alpha.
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
        weight = gDirt.weight;
        for (int k = 0; k < 3; ++k) { dirtRgb[k] = gDirt.rgb[k]; loadedRgb[k] = gLoaded.rgb[k]; }
        useLoaded = gLoaded.valid;
    }
    if (weight >= 0.003f) {
        const float strength = mixingStrength();
        const typename InkModel::State dirt = InkModel::encode(dirtRgb[0], dirtRgb[1], dirtRgb[2]);
        for (int y = 0; y < rows; ++y) {
            T *p = (T *)(dst + (ptrdiff_t)y * dstStride);
            for (int x = 0; x < cols; ++x) {
                T *px = p + x * 4;
                if (px[3] == 0) continue;
                float rgb[3];
                InkModel::mix(stateOf<InkModel>(px), dirt, weight, rgb, 1.0f, strength);
                px[2] = channelOf<T>(rgb[0]); px[1] = channelOf<T>(rgb[1]); px[0] = channelOf<T>(rgb[2]);
            }
        }
    }
    if (!useLoaded) return paint;
    out[2] = channelOf<T>(loadedRgb[0]); out[1] = channelOf<T>(loadedRgb[1]); out[0] = channelOf<T>(loadedRgb[2]);
    out[3] = paint[3];
    return out;
}

template <typename M, typename T>
void blendRect(bool over, uint8_t *dst, int dstStride, const uint8_t *src, int srcStride,
               const uint8_t *mask, int maskStride, int rows, int cols, float opacity,
               bool brushPaint) {
    const float brightness = gBrightness.load(std::memory_order_relaxed);
    const float mixStrength = mixingStrength();
    const bool alphaFade = gAlphaFade.load(std::memory_order_relaxed);
    const float srcTint = brushPaint ? paintWetness() : 1.0f;
    const int srcStep = srcStride == 0 ? 0 : 4;
    // Colours closer than a quarter of an 8-bit step are averaged directly.
    const int close = sizeof(T) == 2 ? 64 : 0;
    uint64_t lastDst = ~0ull, lastSrc = ~0ull;
    float lastT = -1.f, lastFade = -1.f;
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
                if (dk != lastDst || sk != lastSrc || t != lastT || keep != lastFade) {
                    float rgb[3];
                    typename M::State a = stateOf<M>(d); // copy: the next lookup may reuse the slot
                    M::mix(a, stateOf<M>(s), t, rgb, srcTint, mixStrength);
                    const float dc[3] = {d[2] / MAX<T>, d[1] / MAX<T>, d[0] / MAX<T>};
                    const float sc[3] = {s[2] / MAX<T>, s[1] / MAX<T>, s[0] / MAX<T>};
                    if (keep < 1.0f) fadeToPlain(rgb, dc, sc, t, keep);
                    if (brightness > 0.0f) brighten(rgb, dc, sc, t, brightness);
                    lastOut[0] = channelOf<T>(rgb[2]);
                    lastOut[1] = channelOf<T>(rgb[1]);
                    lastOut[2] = channelOf<T>(rgb[0]);
                    lastDst = dk; lastSrc = sk; lastT = t; lastFade = keep;
                }
                d[0] = lastOut[0]; d[1] = lastOut[1]; d[2] = lastOut[2];
            }
            d[3] = channelOf<T>(outA);
        }
    }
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
                  maskStride, rows, cols, clamp01f(opacity), paint);
            return;
        }
    }
    gOriginal(self, dst, dstStride, src, srcStride, mask, maskStride, rows, cols, opacity, flags);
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

struct Search { void **slot; };

int findSlot(struct dl_phdr_info *info, size_t, void *data) {
    if (!info->dlpi_name || !std::strstr(info->dlpi_name, SMUDGE_LIB)) return 0;
    const ElfW(Dyn) *dyn = nullptr;
    for (int i = 0; i < info->dlpi_phnum; ++i)
        if (info->dlpi_phdr[i].p_type == PT_DYNAMIC)
            dyn = (const ElfW(Dyn) *)(info->dlpi_addr + info->dlpi_phdr[i].p_vaddr);
    if (!dyn) return 0;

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

    Search search{nullptr};
    dl_iterate_phdr(findSlot, &search);
    if (!search.slot) { LOGI("call slot not found"); return false; }

    const uintptr_t page = (uintptr_t)search.slot & ~((uintptr_t)sysconf(_SC_PAGESIZE) - 1);
    const size_t len = (size_t)sysconf(_SC_PAGESIZE);
    const int old = protectionOf(page);
    if (mprotect((void *)page, len, PROT_READ | PROT_WRITE) != 0) { LOGI("mprotect failed"); return false; }
    __atomic_store_n(search.slot, (void *)&hookedComposite, __ATOMIC_SEQ_CST);
    mprotect((void *)page, len, old);
    gInstalled = true;
    LOGI("hook installed");
    return true;
}

} // namespace

// mode: 0 off, 1 pigment mixing.
// curveWet / curveRich / curveDirty: null, or CURVE_SAMPLES floats of a pressure curve (0..1 scale factors).
// rgb: current brush colour as 0xRRGGBB.
extern "C" JNIEXPORT jboolean JNICALL
Java_com_reverie_paint_core_PigmentNative_nativeSetParams(JNIEnv *env, jclass, jint mode,
                                                          jfloat brightness, jfloat wetness,
                                                          jfloat richness, jfloat dirtiness,
                                                          jboolean preserve, jboolean alphaFade,
                                                          jfloatArray curveWet,
                                                          jfloatArray curveRich, jfloatArray curveDirty,
                                                          jint rgb) {
    gBrightness = brightness;
    gWetness = wetness;
    gRichness = richness;
    gDirtiness = dirtiness;
    gPreserve = preserve == JNI_TRUE;
    gAlphaFade = alphaFade == JNI_TRUE;
    const uint32_t newRgb = (uint32_t)rgb & 0x01ffffffu;
    if (newRgb != gBrushRgb.load() || dirtiness <= 0.0f) { // a new main colour starts clean
        std::lock_guard<std::mutex> lock(gDirtMutex);
        gLoaded = Loaded();
    }
    gBrushRgb = newRgb;
    if (curveWet) {
        env->GetFloatArrayRegion(curveWet, 0, CURVE_SAMPLES, gCurveWet);
        gWetDynamics = true;
    } else {
        gWetDynamics = false;
    }
    if (curveRich) {
        env->GetFloatArrayRegion(curveRich, 0, CURVE_SAMPLES, gCurveRich);
        gRichDynamics = true;
    } else {
        gRichDynamics = false;
    }
    if (curveDirty) {
        env->GetFloatArrayRegion(curveDirty, 0, CURVE_SAMPLES, gCurveDirty);
        gDirtDynamics = true;
    } else {
        gDirtDynamics = false;
    }
    gMode = mode;
    return install() ? JNI_TRUE : JNI_FALSE;
}

// Washes the brush: forgets everything it has picked up.
extern "C" JNIEXPORT void JNICALL
Java_com_reverie_paint_core_PigmentNative_nativeCleanBrush(JNIEnv *, jclass) {
    std::lock_guard<std::mutex> lock(gDirtMutex);
    gDirt = DirtState();
    gLoaded = Loaded();
}

// A new stroke begins. With "preserve loaded" the brush is loaded with the main colour again;
// without it, the dirt picked up so far is mixed into the colour the stroke starts with.
extern "C" JNIEXPORT void JNICALL
Java_com_reverie_paint_core_PigmentNative_nativeStrokeStart(JNIEnv *, jclass) {
    std::lock_guard<std::mutex> lock(gDirtMutex);
    if (gPreserve.load()) {
        gDirt = DirtState();
        gLoaded = Loaded();
        return;
    }
    const uint32_t brush = gBrushRgb.load();
    if (gDirt.weight < 0.003f || (brush >> 24) != 0) return;
    float base[3] = {((brush >> 16) & 255) / 255.f, ((brush >> 8) & 255) / 255.f, (brush & 255) / 255.f};
    if (gLoaded.valid) for (int k = 0; k < 3; ++k) base[k] = gLoaded.rgb[k];
    float mixed[3];
    InkModel::mix(InkModel::encode(base[0], base[1], base[2]),
                  InkModel::encode(gDirt.rgb[0], gDirt.rgb[1], gDirt.rgb[2]), gDirt.weight, mixed, 1.0f,
                  mixingStrength());
    for (int k = 0; k < 3; ++k) gLoaded.rgb[k] = mixed[k];
    gLoaded.valid = true;
    gDirt = DirtState(); // the dirt is now part of the colour the brush is loaded with
}

extern "C" JNIEXPORT void JNICALL
Java_com_reverie_paint_core_PigmentNative_nativeSetPressure(JNIEnv *, jclass, jfloat pressure) {
    gPressure.store(pressure, std::memory_order_relaxed);
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_reverie_paint_core_PigmentNative_nativeStat(JNIEnv *, jclass, jint which) {
    if (which == 5) return (jlong)gSeenFormat.load();
    if (which == 6) return (jlong)gSeenMode.load();
    return which >= 0 && which < STATS ? (jlong)gStats[which].load() : 0;
}
