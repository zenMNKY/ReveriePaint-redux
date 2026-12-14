// SPDX-License-Identifier: GPL-3.0-only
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
#include "pigment_mix.h"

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
using RegistryFn = void *(*)();
using Rgb8Fn = const void *(*)(void *, const void *);

CompositeFn gOriginal = nullptr;
IdFn gId = nullptr;
SpaceFn gSpace = nullptr;
RegistryFn gRegistry = nullptr;
Rgb8Fn gRgb8 = nullptr;

std::atomic<bool> gEnabled{false};
std::atomic<bool> gInstalled{false};
std::atomic<long long> gBlends{0};
std::mutex gMutex;

enum Kind { OTHER = 0, OVER = 1, COPY = 2 };

Kind classify(const void *op) {
    static const void *ops[64];
    static Kind kinds[64];
    static int count = 0;
    std::lock_guard<std::mutex> lock(gMutex);
    for (int i = 0; i < count; ++i)
        if (ops[i] == op) return kinds[i];

    Kind kind = OTHER;
    void *registry = gRegistry();
    if (registry && gSpace(op) == gRgb8(registry, nullptr)) {
        // id() is read once per op; its string reference is deliberately not released.
        QtArray id = gId(op);
        auto is = [&](const char16_t *s, int n) {
            return id.size == n && id.ptr && std::memcmp(id.ptr, s, n * 2) == 0;
        };
        if (is(u"normal", 6)) kind = OVER;
        else if (is(u"copy", 4)) kind = COPY;
    }
    if (count < 64) { ops[count] = op; kinds[count] = kind; ++count; }
    return kind;
}

// Converting sRGB to a spectrum is the slow part, so remember recent colours.
const pigment::State &stateOf(const uint8_t *bgr) {
    struct Entry { uint32_t key = 0xffffffffu; pigment::State state; };
    static thread_local Entry cache[1024];
    uint32_t key = bgr[0] | (bgr[1] << 8) | (bgr[2] << 16);
    Entry &e = cache[(key * 2654435761u) >> 22];
    if (e.key != key) {
        e.key = key;
        e.state = pigment::encode(bgr[2] / 255.f, bgr[1] / 255.f, bgr[0] / 255.f);
    }
    return e.state;
}

inline uint8_t byteOf(float v) { return (uint8_t)(pigment::clamp01(v) * 255.f + 0.5f); }

// Pixels are 8-bit BGRA with straight alpha. A source stride of 0 means one
// colour used for the whole rectangle.
void blendRect(Kind kind, uint8_t *dst, int dstStride, const uint8_t *src, int srcStride,
               const uint8_t *mask, int maskStride, int rows, int cols, float opacity) {
    const int srcStep = srcStride == 0 ? 0 : 4;
    uint32_t lastDst = 0, lastSrc = 0;
    float lastT = -1.f;
    uint8_t lastOut[3] = {0, 0, 0};

    for (int y = 0; y < rows; ++y) {
        uint8_t *d = dst + (ptrdiff_t)y * dstStride;
        const uint8_t *s = src + (ptrdiff_t)y * srcStride;
        const uint8_t *m = mask ? mask + (ptrdiff_t)y * maskStride : nullptr;
        for (int x = 0; x < cols; ++x, d += 4, s += srcStep) {
            float f = opacity * (m ? m[x] / 255.f : 1.f);
            if (f <= 0.f) continue;
            float sa = s[3] / 255.f, da = d[3] / 255.f;
            float outA, t;
            if (kind == OVER) {
                float a = sa * f;
                if (a <= 0.f) continue;
                outA = a + da * (1.f - a);
                t = a / outA;
            } else { // COPY: interpolate everything, including alpha
                outA = da + (sa - da) * f;
                if (outA <= 0.f) { d[3] = 0; continue; }
                t = sa * f / outA;
            }
            t = pigment::clamp01(t);
            if (t >= 0.998f) {
                d[0] = s[0]; d[1] = s[1]; d[2] = s[2];
            } else if (t > 0.002f && (d[0] != s[0] || d[1] != s[1] || d[2] != s[2])) {
                uint32_t dk = d[0] | (d[1] << 8) | (d[2] << 16);
                uint32_t sk = s[0] | (s[1] << 8) | (s[2] << 16);
                if (dk != lastDst || sk != lastSrc || t != lastT) {
                    float rgb[3];
                    pigment::State a = stateOf(d); // copy: the next lookup may reuse the slot
                    pigment::mix(a, stateOf(s), t, rgb);
                    lastOut[0] = byteOf(rgb[2]); lastOut[1] = byteOf(rgb[1]); lastOut[2] = byteOf(rgb[0]);
                    lastDst = dk; lastSrc = sk; lastT = t;
                }
                d[0] = lastOut[0]; d[1] = lastOut[1]; d[2] = lastOut[2];
            }
            d[3] = byteOf(outA);
        }
    }
}

void hookedComposite(const void *self, uint8_t *dst, int dstStride,
                     const uint8_t *src, int srcStride,
                     const uint8_t *mask, int maskStride,
                     int rows, int cols, float opacity, const QtArray &flags) {
    // Channel locks (non-empty flags) are left to Krita.
    if (gEnabled.load(std::memory_order_relaxed) && flags.size == 0 && dst && src) {
        Kind kind = classify(self);
        if (kind != OTHER) {
            gBlends.fetch_add(1, std::memory_order_relaxed);
            blendRect(kind, dst, dstStride, src, srcStride, mask, maskStride,
                      rows, cols, pigment::clamp01(opacity));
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
    gRegistry = (RegistryFn)dlsym(lib, "_ZN20KoColorSpaceRegistry8instanceEv");
    gRgb8 = (Rgb8Fn)dlsym(lib, "_ZN20KoColorSpaceRegistry4rgb8EPK14KoColorProfile");
    if (!gOriginal || !gId || !gSpace || !gRegistry || !gRgb8) { LOGI("symbol missing"); return false; }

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

extern "C" JNIEXPORT jboolean JNICALL
Java_com_reverie_paint_core_PigmentNative_nativeSetEnabled(JNIEnv *, jclass, jboolean enabled) {
    gEnabled = enabled == JNI_TRUE;
    return install() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_reverie_paint_core_PigmentNative_nativeBlendCount(JNIEnv *, jclass) {
    return (jlong)gBlends.load();
}
