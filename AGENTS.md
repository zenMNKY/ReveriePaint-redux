# AGENTS.md — ReveriePaint Development Guidelines

> This document applies to human developers and AI coding agents. Read it before modifying code; the architecture constraints, coding conventions, and change workflow described here are mandatory.
>
> Do not run full Gradle or C++ NDK builds locally in Termux; rely on static code inspection and GitHub Actions CI for compilation.

## 1. Project Overview

ReveriePaint is an Android native painting app built on the **Krita core engine**:

```
Kotlin/Compose UI ──JNI── C++ ReverieCore ── Krita libs (KisImage/KisPainter/KisPaintOp)
```

| Item | Value |
|---|---|
| Package | `com.reverie.paint` |
| Languages | Kotlin 2.4 (Kotlin Gradle plugin 2.4.10) + C++17 (NDK 25.2.9519653) |
| UI | Jetpack Compose (Material3, BOM 2026.05.00), no XML layouts |
| Build system | Gradle 9.5 + AGP 9.x (built-in Kotlin support, no kotlin-android plugin needed) |
| Toolchain | JDK 17, compileSdk 36, targetSdk 35, minSdk 23 |
| ABI | arm64-v8a (default, fully optimized) + armeabi-v7a (Release packaged separately) |
| Krita source | `~/Projects/krita-source` (branch `reverie-android`); patches in `patches/krita/` |
| License | GPL-3.0 (C++ files must carry an SPDX header) |

Current version: `versionCode` 86 / `versionName` 1.15.0 (see `app/build.gradle.kts`).

Gradle property flags:

| Property | Effect |
|---|---|
| `-PbuildNative` | Force C++ rebuild; skip bundled precompiled JNI libs (requires local Qt for Android 6.6.3 + Krita source + KF6) |
| `-PappIdSuffix=.beta` | Build a separate test package (`com.reverie.paint.beta`, versionNameSuffix `-test`) |
| `-Ptelemetry=false` | Build without crash telemetry (pure/offline) |
| `-PtelemetryEndpoint`, `-PtelemetryKey` | Override telemetry endpoint/key |
| `-PAIFADIAN_API_TOKEN`, `-PAIFADIAN_USER_ID` | Override sponsor tokens |

Injection order for secrets/tokens (API token, user id, telemetry endpoint/key): gradle property → environment variable → local.properties.

## 2. Build & Verification Commands

### Build modes

- **Precompiled mode (default)**: use the precompiled dynamic libraries bundled in `third_party/android-native-libs`; no C++ compilation. After cloning, run `./scripts/copy_jni_libs.sh`, then `./gradlew assembleDebug` to build the APK.
- **buildNative mode (developers)**: rebuild the C++ code. Requires local Qt for Android 6.6.3 + Krita source + KF6. Run `./scripts/build_native.sh` or `./gradlew assembleDebug -PbuildNative`.
- **Krita source modification & rebuild**: implementing new features, extending underlying capabilities, or fixing engine defects/assertion crashes is allowed and encouraged to modify the Krita source directly; see §7 for the full workflow.

### Common commands

```bash
./gradlew :app:compileDebugKotlin    # compile Kotlin only (fastest check; required after Kotlin changes)
./gradlew :app:testDebugUnitTest     # run JVM unit tests
./gradlew :app:lintDebug             # Android Lint
./gradlew assembleDebug              # full Debug APK
adb install -r app/build/outputs/apk/debug/app-debug.apk
./gradlew assembleRelease -PappIdSuffix=.beta   # test distribution: standalone release package with id com.reverie.paint.beta (independent of the official package)
./scripts/copy_jni_libs.sh           # copy precompiled arm64-v8a libs into app/src/main/jniLibs/<abi>
./scripts/copy_jni_libs.sh --no-jni # developer mode: skip libreverie_jni.so (use with -PbuildNative)
./scripts/check_jni_symbols.sh       # JNI symbol gate: every ABI's precompiled .so must cover all external fun declared in Kotlin
./scripts/check_native_symbols.sh    # closure ABI gate: undefined symbols in .so files must resolve within the closure or the Android platform libraries
./scripts/check_architecture.sh     # architecture guardrail: dependency direction, JNI boundary encapsulation, C++ SPDX headers
./scripts/check_i18n.sh              # i18n gate: no CJK literals in non-ui/ Kotlin (whitelist in scripts/i18n_cjk_whitelist.txt) / bilingual string keys and placeholders consistent / new persisted keys must be snake_case
./scripts/check_krita_sync.sh       # Krita upstream sync gate
./scripts/build_native.sh [--abi armeabi-v7a]  # full native rebuild; --abi armeabi-v7a rebuilds the 32-bit C++ and refreshes the 32-bit closure
./scripts/refresh-prebuilt-jni.sh   # strip the latest native build outputs and refresh the prebuilt libreverie_jni.so / libreverie_core.so
./scripts/collect_armv7_libs.sh    # refresh the 32-bit (armeabi-v7a) precompiled closure
./scripts/build_release_notes.sh <version>
./scripts/symbolize_crash.sh <crash>
```

**Mandatory verification after changes**: run at least `compileDebugKotlin` after Kotlin changes; run `testDebugUnitTest` after changes to `model/` or pure-logic code; after adding/removing `external fun` declarations in `ReverieCoreBridge.kt` or changing C++, you must run `check_jni_symbols.sh` and refresh the precompiled libs for the affected ABI (otherwise the installed APK crashes with UnsatisfiedLinkError on first call of a new method); after refreshing/replacing any precompiled `.so`, you must also run `check_native_symbols.sh` (it checks .so cross-dependencies, ensuring the closure is complete with no dangling symbols). See `docs/incidents/INCIDENT-1.6.2-CRASHES.md`.

**CI gate order** (`.github/workflows/development.yml`, runs on PRs and main): copy native libs -> JNI symbol coverage -> architecture gate -> i18n gate -> `testDebugUnitTest` -> `lintDebug` -> `assembleDebug`. **A new lint error (not in `lint-baseline.xml`) fails CI**, so run `lintDebug` locally after UI/resource changes.

## 3. Directory Structure

```
app/src/main/java/com/reverie/paint/     # formal (shared with debug) code
├── MainActivity.kt                     # entry point + page routing (Page.HOME/CREATE/PAINTING/REPLAY)
├── core/                              # engine bridge layer (no Compose UI)
│   ├── ReverieCoreBridge.kt          #   JNI external fun declarations (the only JNI boundary)
│   ├── PaintViewModel.kt             #   main ViewModel (UI state + engine calls)
│   ├── PaintViewModel*.kt            #   ViewModel partials, split by domain
│   ├── PaintRecorder.kt              #   stroke recording (compact binary event stream)
│   ├── PlaybackEngine.kt            #   replay session & render thread
│   ├── RecordingEvents.kt           #   event encode/decode (zero-allocation hot path)
│   ├── Abr*.kt                       #   Krita .abr import/export (AbrBlendModes, AbrParser, AbrPresetConverter, AbrSource)
│   ├── KppHelper.kt, FontManager.kt, CrashHandler.kt, DiagnosticsManager.kt, PerfTrace.kt, ...  # supporting engine bindings/helpers
│   └── subpackages: backup, brushstore, collab, export, gl3d, stylus, sync, telemetry
├── model/                            # pure Kotlin data models (no Android dependency, unit-testable)
└── ui/
    ├── theme/                        # Morandi theme (color palette + semantic colors)
    ├── home/                         # main page: recent projects / new entry / settings sub-page
    ├── create/                       # create canvas page (size presets / background color)
    ├── components/                   # cross-page reusable components
    ├── dialog/                       # global dialogs (sponsor/contributors)
    ├── replay/                       # replay page
    └── painting/                     # painting page (split by responsibility)
        ├── PaintingPage.kt          #   page orchestration root (the only entry referenced by MainActivity)
        ├── TopBar.kt / PaintingDialogs.kt / ToolbarCustomizeDialog.kt
        ├── ExportTabPage.kt / ReferenceWindow.kt
        ├── canvas/                   # CanvasView gestures / CanvasOverlay / transform state
        ├── layers/                   # layer tree / layer details / filters page / curve graph / gradient editor
        ├── brush/                    # brush panel + brush studio (BrushStudio)
        ├── panels/                  # toolbar / tool properties / color picker / settings panel / selection popup
        ├── animation/ collab/ quickaction/ quickbrush/ quickcolor/ quicklayer/ quickoklch/ ...

app/src/debug/              # debug-only source set: dev/profiling-only code & copy
                            #   java/.../perf/PerfHud.kt (performance HUD + settings entry), res/values{,-zh-rCN}/strings.xml (not shipped in the official package)
app/src/release/           # release-only source set: same-signature empty implementations of the above (not shipped in the official package)
                            # see docs/architecture/RENDER-OPTIMIZATION.md §6.2

app/src/main/cpp/            # C++ engine (split by domain, mirrors the Kotlin side)
├── ReverieCore.h            # engine main header (SPDX GPL-3.0 required)
├── ReverieCoreInternal.h    # internal shared declarations
├── ReverieCore{Adjustment,Animation,Api,Brush,Collab,ColorSpaceHook,Document,
│   FilterKernels,FilterPlugins,FilterPreview,FilterPreviewFx,FilterRegistry,
│   Filters,Generators,IO,IccData,Inbetween,LayerExtras,LayerIO,LayerOps,
│   Layers,MiscTools,Panel,PatternFill,Render,Selection,SelectionLasso,
│   SelectionTools,Stroke,Transform,UndoStore,WebpAnim}.cpp   # domain implementations
├── ReverieMaskingBrushRenderer.cpp, ReverieCrashHandler.cpp, ReverieInstance.cpp
├── ReverieCore*.h (domain headers), ReverieCrashHandler.h, reverie_core.h
├── Feature headers: AirbrushTickGate.h, BrushDefinitionGuard.h, BrushTipHealth.h,
│   DirtyRectList.h, LiquifyInverseField.h, LiquifyMaterializeBatch.h, LiquifyPixelSampling.h,
│   MirrorLivePolicy.h, PaintOpTraits.h, PixelAlpha.h, PixelRegion.h, PuppetWarpEngine.h,
│   RenderLockGate.h, StrokePaintInfo.h, StrokePresentFastPath.h, StrokeTailFlush.h, StrokeTimeContract.h
├── reverie_jni_common.h     # JNI common utilities (exceptions / bitmap / string conversion)
├── reverie_jni_{core,brush,layers,filters,io,selection,tools,animation,collab,panel,snapshot}.cpp
└── CMakeLists.txt           # links Krita/Qt/KF6

Other directories:
res/       # localization resources: values{,-zh-rCN,-ja,-zh-rTW,-cat} (see §6)
docs/       # classified technical & community docs (master index docs/README.md; subdirs by topic: community / plugin / architecture / canvas / animation / stylus / collab-sync / incidents / plans); research conclusions & experiment records go in the matching category subdir
patches/    # Krita patch set (patches/krita/*.patch and the maintenance README)
scripts/    # build_native.sh / copy_jni_libs.sh / check_*_symbols.sh / check_architecture.sh / check_krita_sync.sh
            #   plus: refresh-prebuilt-jni.sh, collect_armv7_libs.sh, archive_symbols.sh,
            #   build_datachannel_deps.sh, build_easytier_deps.sh, perf-log.sh,
            #   build_release_notes.sh, symbolize_crash.sh, replay-verify.py, replay-synth.py,
            #   perf-draw.py, test_liquify_*.sh/.py
third_party/android-native-libs{,-armeabi-v7a}/  # precompiled dynamic library closure (per ABI, stripped)
art/        # icon assets
collab/    # EasyTier relay worker (P2P collaboration)
telemetry/ # crash telemetry worker
tests/native/ # C++ native engine tests (see §8)
.agents/skills/  # in-repo AI skills (e.g. reverie-plugin-dev/SKILL.md for plugin authoring)
.github/    # CI workflows (development.yml, release.yml, collab-worker.yml,
            #   mirrorchyan_release.yml, mirrorchyan_release_note.yml, issue-bot.yml, auto-labeler.yml)
```

### 3.3 Scripts inventory

- `build_native.sh [--abi armeabi-v7a]`: full native rebuild (recompile C++ and package all dynamic libs); `--abi armeabi-v7a` rebuilds the 32-bit C++ and refreshes the 32-bit closure.
- `copy_jni_libs.sh [--no-jni] [--abi <abi>] [src-dir]`: copy precompiled libs into `app/src/main/jniLibs/<abi>` (default arm64-v8a).
- `check_jni_symbols.sh`: JNI symbol gate (per ABI).
- `check_native_symbols.sh`: closure ABI gate (.so cross-dependencies resolve within the closure or Android platform libs).
- `check_architecture.sh`: enforces the unidirectional dependency rule (model must not import core/ui; core must not import ui), the JNI boundary (external fun only in ReverieCoreBridge.kt), and SPDX GPL headers on all .cpp/.h under app/src/main/cpp.
- `check_i18n.sh`: i18n gate (no CJK literals in non-ui/ Kotlin, whitelist in `scripts/i18n_cjk_whitelist.txt`; bilingual string keys/placeholders consistent; new persisted keys snake_case).
- `check_krita_sync.sh`: Krita upstream sync gate.
- `refresh-prebuilt-jni.sh`: strip the latest native build outputs (llvm-strip) and refresh prebuilt `libreverie_jni.so` / `libreverie_core.so` into `third_party/android-native-libs/` and `app/src/main/jniLibs/<abi>/`.
- `collect_armv7_libs.sh`: refresh the 32-bit (armeabi-v7a) precompiled closure.
- `archive_symbols.sh`: archive unstripped `-PbuildNative` outputs by versionCode to the local cache.
- `build_datachannel_deps.sh`: cross-compile MbedTLS (3.6 LTS) + libdatachannel (static, NO_MEDIA + NO_WEBSOCKET).
- `build_easytier_deps.sh`: cross-compile EasyTier FFI dynamic libs for both ABIs.
- `perf-log.sh`: collect ReveriePaint performance marker logs (PerfTrace).
- `build_release_notes.sh <version>`: generate bilingual release notes.
- `symbolize_crash.sh <crash>`: turn crash reports with "module+offset" into function names.
- `replay-verify.py`, `replay-synth.py`: replay verification/synthesis helpers.
- `perf-draw.py`: perf drawing helper.
- `test_liquify_audit.sh`, `test_liquify_kernel.sh` (+ `test_liquify_kernel.py`), `test_liquify_live_preview.sh`, `test_liquify_scene.py`: Liquify kernel tests.

### 3.4 File placement rules

- New **tool property panel** → `ui/painting/panels/`
- New **layer-related UI** → `ui/painting/layers/`
- New **canvas rendering/gesture/overlay** → `ui/painting/canvas/`
- New **pure data model/enum** → `model/`
- New **JNI method**: declare `external fun` in `ReverieCoreBridge.kt`; implement in the corresponding `reverie_jni_*.cpp` (or the matching `ReverieCore<Domain>.cpp` domain). If no domain exists, create `reverie_jni_<domain>.cpp` and add it to CMakeLists.
- New C++ file: must carry an SPDX `GPL-3.0-or-later` header; if cross-domain reuse is needed, declare it in `ReverieCoreInternal.h` instead of including another domain's implementation details.

## 4. Architecture Invariants (violations cause jank/crashes)

1. **The document truly lives in C++**: all document operations (strokes, layers, undo, rendering) go through JNI into ReverieCore; the Kotlin side only holds UI state mirrors (`PaintViewModel`'s `mutableStateOf` fields). Do not copy pixel data on the Kotlin side.
2. **Engine calls must not run on the UI thread**: Krita projection recomposition takes 5ms+ on real devices, which blocks touch dispatch and splits strokes; all document operations go through a dedicated HandlerThread (see the `PaintViewModel` header comments).
3. **Double-buffered rendering**: the thread that writes pixels and the Bitmap read by Compose must be two distinct objects (front/back buffer); all new rendering paths must maintain this mode.
   - **Exception clause (512 display tile path)**: tile bitmaps use COW (copy on write when written) combined with in-place writes and a state machine (`PublishedTiles.drawnByView` + 3-level multi-frame cooldown queue). In-place writes via the atomic CAS state machine are allowed only when the tile was swapped in and never read by `onDraw` (keep `TILE_UNDRAWN`; never place it in any DisplayList). Once a tile is consumed by `onDraw` (marked `TILE_DRAWN`), a new bitmap must be taken from the backup pool (COW); the replaced old bitmap must go through the 2~3 frame cooldown window, ensuring the HWUI RenderThread has finished consuming it before reuse (see `DisplayTileState.kt`).
4. **Zero allocation on hot paths**: no per-frame object/string creation on stroke event batching, `RecordingEvents` encode/decode, or the JNI stroke submission path; touch sampling batches flush at ~8ms.
5. **Gesture handling must not key on viewport state**: `pointerInput` must not use zoom/pan/rotation as keys, otherwise gestures are cancelled on the first frame (see the historical lesson in the `CanvasView` header comments).
6. **Single-instance engine**: `g_core` is globally unique; the UI assumes a single window; JNI methods do no re-entrancy protection; call ordering is guaranteed by the ViewModel.
7. **Qt has no GUI runtime**: the engine is software-rendered; `QCoreApplication` is created lazily on first use; no QWidget dependency may be introduced.

**Enforcement**: `./scripts/check_architecture.sh` enforces: (a) `model` must not import `core` or `ui`; (b) `core` must not import `ui`; (c) `external fun` may only be declared in `ReverieCoreBridge.kt`; (d) every `.cpp`/`.h` under `app/src/main/cpp` must contain an SPDX GPL header.

## 5. Decoupling & Robustness Requirements

When adding or modifying features, minimize the impact on other parts (hard requirement):

- **One-way dependencies**: `ui/ → core/ → model/`; no reverse dependencies. The JNI boundary (`ReverieCoreBridge.kt` ↔ `reverie_jni_*.cpp`) is the only cross-language contract; changing either side requires updating the other and searching all signature references.
- **Search impact surface first**: before modifying shared code (`PaintViewModel*`, `ui/theme`, `ui/components`, `ReverieCore.h`, `ReverieCoreInternal.h`, `reverie_jni_common.h`), search all call sites, list the possibly affected features, then decide the change approach.
- **Extend, don't change**: when adding optional behavior to an existing capability, prefer adding new parameters/methods with defaults or new extension files (ViewModel partial mode); do not change existing signatures or callers. If a new function can be added, do not pile branches onto hot paths.
- **Single responsibility**: new features are inserted as independent units (independent Composable / domain file / extension file); do not stuff them into an existing large function; split files exceeding ~2000 lines per §6.
- **C++ domain isolation**: cross-domain reuse goes through the declaration interfaces in `ReverieCoreInternal.h`; do not include other domains' implementation details. The JNI layer only does parameter transport; business logic lives in ReverieCore.
- **Robustness baseline**: new code must handle boundary inputs (empty layers, empty selections, 0-size canvases, out-of-range coordinates); check return values and exceptions at JNI call sites; on failure keep the UI state consistent (roll back state mirrors); no half-updates.

## 6. Kotlin / Compose Coding Standards

- Indent 4 spaces, line width ≤120 (see `.editorconfig`).
- **UI copy uses string resources** (`stringResource(R.string.*)`); never hardcode Chinese string literals in Compose. Maintain English default fallback (`values/strings.xml`) and Simplified Chinese (`values-zh-rCN/strings.xml`). Chinese copy should avoid sentence-final periods. Japanese (`values-ja/`), Traditional Chinese (`values-zh-rTW/`), and Cat (`values-cat/`) locales are fully synced only before major version releases or on explicit request; daily development does not need frequent sync. Theme colors must reference the Morandi semantic colors in `ui/theme`; never scatter hardcoded colors.
- State management: ViewModels use `mutableStateOf/mutableIntStateOf/...` + `by` delegates; high-frequency values (zoom%/rotation°) use dedicated `mutable*StateOf` overloads to avoid boxing.
- Preference read/write goes through the `PaintViewModel.prefs` accessor; never write the literal `getSharedPreferences("paint_prefs", ...)` anywhere (the file name was previously scattered over 180 places; one typo silently drops settings). Only utility functions receiving a `Context` parameter may call `context.getSharedPreferences(...)`.
- ViewModels that grow too large are split into same-package extension files (e.g., `PaintViewModelBrush.kt`), keeping the class name unchanged; do not introduce a new interface layer just for splitting.
- Composable names PascalCase; ordinary functions camelCase; one feature family per file is allowed (e.g., `ToolPanels.kt` may hold multiple small panels), but split files exceeding ~2000 lines.
- No useless wildcard imports; wildcard imports of the same module are allowed (current convention).
- Coroutines: UI side uses `viewModelScope`; engine-thread communication goes through Handler (consistent with the existing HandlerThread mode); do not mix two thread models.

## 7. C++ & Krita Engine Coding Standards

### ReverieCore C++ rules

- Every new `.h`/`.cpp` file must carry an `SPDX-License-Identifier: GPL-3.0-or-later` header.
- The global compile option `-fno-operator-names` is enabled (Krita headers treat `and/or/xor` as identifiers); do not rely on these keywords.
- Files are split by domain: new features are added to existing domain files; only new independent domains create `ReverieCore<Domain>.cpp` and update `ReverieCoreInternal.h`.
- Naming: Krita-style classes/functions (camelCase methods, `m_` member prefix); JNI function names follow `Java_com_reverie_paint_core_ReverieCoreBridge_<name>`.
- The JNI boundary uniformly uses the utility functions in `reverie_jni_common.h` for string/bitmap/exception conversion; the JNI layer only does parameter transport; business logic lives in ReverieCore.
- JNI strings must go through `reverieJstringToStd` / `reverieStdToJstring` / `reverieQStringToJstring` in `reverie_jni_common.h` (UTF-16 path); **never** `GetStringUTFChars` / `NewStringUTF` — modified UTF-8 splits supplementary-plane characters (emoji in layer/brush names, paths) into CESU-8 surrogate pairs and corrupts them.
- Memory: bitmaps returned from JNI are reused on the Kotlin side (double buffering); the C++ side must not hold long-term Android Bitmap references.

### Krita engine source modification & patch management (allowed and encouraged)

Modifying Krita source is allowed and encouraged when: it implements new features/architecture extensions (e.g., clip masks, new brush engine, mobile static registration, specific layer blend modes or render hooks), or it fixes underlying hard defects (e.g., assertion crashes, `qFatal` aborts, Swap slot exhaustion, Memento history identity misalignment, multithreading concurrency problems), whenever the upper layer cannot achieve it gracefully.

Workflow:

1. **Locate and modify**: the Krita source repo is at `~/Projects/krita-source` (track branch `reverie-android`). Make the code changes there and commit.
2. **Export and sync patches**: use `git format-patch` in the Krita repo to export new patches into `patches/krita/<seq>-<desc>.patch`; update the patch list in `patches/krita/README.md`.
3. **Rebuild for both architectures**: for the Krita libraries affected by the change (e.g., `libkritaimage.so`), rebuild in both `build-android` (arm64-v8a) and `build-android-armv7` (armeabi-v7a) build directories using `ninja <target>`.
4. **Mandatory strip (iron rule)**: unstripped outputs can be 100MB+ per file (triggers GitHub push rejection). Strip with the NDK `llvm-strip` (`~/Android/Sdk/ndk/25.2.9519653/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip`).
5. **Cover the dynamic library closure**: sync the stripped 64-bit libs to `third_party/android-native-libs/` and `app/src/main/jniLibs/arm64-v8a/`; sync the 32-bit libs to `third_party/android-native-libs-armeabi-v7a/` and `app/src/main/jniLibs/armeabi-v7a/`.
6. **Run the closure symbol gates**: run `./scripts/check_native_symbols.sh` and `./scripts/check_jni_symbols.sh` to ensure all precompiled libs (64-bit and 32-bit) have complete, dangling-free symbol dependencies.

## 8. Testing Standards

- Unit tests live in `app/src/test/java/` (currently ~300 JUnit4 test files under `com/reverie/paint`), covering pure Kotlin logic only (`model/`, encoding/decoding, geometry calculations, policies, etc.); they must not introduce Android framework dependencies.
- Test framework is JUnit4; test method names are written in backticks to describe behavior (see the unit tests under `app/src/test/java/`).
- C++ engine logic has no automated tests; engine fixes require manual regression on a real device and must be noted in the commit message.
- Add unit tests for new pure-testable logic (coordinate transforms, event encoding, LUT computation, policies, etc.).
- Native C++ engine tests live in `tests/native/` (`dirty_rect_list_test.cpp`, `liquify_*_test.cpp`, `paint_op_traits_test.cpp`, `stroke_*_test.cpp`) and are run via the `scripts/test_liquify_*.sh`/`.py` helpers.

## 9. Change Workflow & Regression Self-Check

Every feature or fix must go through the following process:

1. **Before the change — impact assessment**: locate the target domain → search all call sites → list the possibly affected features per §5; check whether §4 invariants are touched (thread model / double buffering / zero allocation / gesture keys).
2. **During the change — minimal diff**: change only code related to the target; do not refactor unrelated parts; keep every intermediate step compilable.
3. **After the change — two rounds of self-check**:
   - **First round (mechanical verification)**: run the §2 commands for the change scope — at least `compileDebugKotlin`; add `testDebugUnitTest` for `model/` or pure-logic changes; large changes add `lintDebug` and `assembleDebug`; changes touching the JNI boundary (`external fun` / `reverie_jni_*.cpp`) must run `check_jni_symbols.sh` for arm64 and armv7; changes to Krita source or precompiled libs must additionally run `check_native_symbols.sh`.
   - **Second round (regression review)**: re-check each caller behavior against the impact list from step 1; confirm new code does not violate §4 invariants; fix any problems and rerun the first round.
   - **Engine/C++ changes**: extra manual regression on a real device for affected paths (strokes/layers/undo/filters, etc.); record the results in the commit body.
4. **Wrap-up**: update docs per §11 as needed; commit messages per §10.

## 10. Git Commit Conventions

Conventional Commits, format:

```
<type>(<scope>): <subject>
```

- type: `feat` / `fix` / `refactor` / `perf` / `docs` / `build` / `revert`
- scope: lowercase domain names, may be multiple: `brush` `layer(s)` `render` `stroke` `filter` `selection` `ui` `jni` `transform` `roundmarker` etc.
- subject: one sentence in English describing the behavior result rather than the process; fix commits must state the root cause and verification method in the body
- The description must be in English; never use another language
- Example: `fix(roundmarker): round marker edge pixels use COMPOSITE_OVER blending instead of a bare memcpy, eliminating white seams where strokes cross`

## 11. Documentation Standards

- `docs/README.md` is the master index: when adding or moving docs, keep the matching category directory (`community` / `plugin` / `architecture` / `canvas` / `animation` / `stylus` / `collab-sync` / `incidents` / `plans`) in sync.
- For plugin development/packaging, follow `docs/plugin/` and the in-repo skill `.agents/skills/reverie-plugin-dev/SKILL.md`.
- Research conclusions and experiment records go into the matching category subdir (e.g., `docs/canvas/FILTER-LAYER-RESEARCH.md`); rollback experiments must be documented when discovered.
- There is no `docs/PROGRESS.md` in the current tree; milestone updates are recorded via the categorized `docs/` topic files.
- `README.md` targets users/builders; keep build instructions and script behavior in sync (build process changes must update README).

## 12. Security & Secrets

- `local.properties` contains signing/sponsor API tokens and is excluded by `.gitignore`; **never commit or copy its content into any file**.
- Secret injection order: gradle property → environment variable → local.properties (see `app/build.gradle.kts`); CI writes them from GitHub Secrets.
- Release signing currently reuses the debug signing (release buildType); confirm with the maintainer before changing.

## 13. Version Release & Update Automation (Release Workflow)

When the user issues an intent to "release a new version", "publish", "cut a release", etc., the AI agent must execute the standard release pipeline:

### 1. Intent & version number decision
- If no target version is specified: increment the revision number (i.e., `Z + 1`, e.g., 1.3.3 → 1.3.4); `versionCode` must strictly increase (`versionCode + 1`).
- If the user explicitly specifies a target version (e.g., "release 1.4.0"): use the user-specified version; `versionCode` increases by 1.

### 2. Workspace & mechanical checks (gates)
- **Strictly check a clean workspace**: run `git status`; if there are uncommitted changes or untracked files, pause the release flow immediately and list them; never package unverified code on your own.
- **Mechanical self-checks must all pass**: run `./gradlew :app:compileDebugKotlin :app:testDebugUnitTest`, and verify they pass before proceeding.

### 3. Multi-language localization incremental completion (major release gate)
- **Sync extended locales**: compare `values/strings.xml` with `values-zh-rCN/strings.xml`; fully increment Japanese (`values-ja/strings.xml`), Traditional Chinese (`values-zh-rTW/strings.xml`), and Cat (`values-cat/strings.xml`) so that locale coverage has no gaps at major release.

### 4. Version config & changelog authoring
- **Update version config**: modify `versionCode` and `versionName` in `app/build.gradle.kts`.
- **Parse Git history and PR associations**:
  - Run `git log <last_tag>..HEAD --oneline` to extract all commits since the last formal tag.
  - **Identify PR numbers**: match merge commits like `Merge pull request #<num>`, or `(#<num>)` at the end of commit subjects.
  - **Query PR contributor handles**: for each involved PR number, run `gh pr view <num> --json author --jq .author.login` to get the GitHub username.
- **Generate structured bilingual logs and write the CHANGELOG**:
  - Insert `## [vX.Y.Z] - YYYY-MM-DD` at the top of [CHANGELOG.md](CHANGELOG.md) (English) and [CHANGELOG_ZH.md](CHANGELOG_ZH.md) (Simplified Chinese).
  - English uses `### Features`, `### Bug Fixes`, `### Improvements`; Chinese uses `### 新增特性 (Features)`, `### 缺陷修复 (Bug Fixes)`, `### 体验优化与调整`.
  - **User-facing, concise and plain**: each entry must state in one sentence what the user can perceive; no class names, function names, file names, or technical jargon (e.g., GC, JNI, Lint, Compose, errno, mtime). Engineering/performance optimizations are rewritten as actual user-perceived improvements (e.g., "faster cold start", "lower memory usage").
  - **Deduplicate features and fixes within the same version**: for the same version, keep only the entry that implements a feature; do not list separate entries for follow-up fixes of that feature (if a fix comes from a community PR, merge its attribution into the corresponding feature entry).
  - **PR contributor attribution inline**: for entries introduced via Pull Request (including maintainers and community contributors), append `(by @<username> in #<num>)` at the end of the entry (example: `- **WebDAV 同步**: supports WebDAV protocol for cloud backup and restore (by @ChinsaaWei in #16)`).
  - No periods and no emoji; keep it minimal and clear.
- **Commit version changes**: run `git add app/build.gradle.kts CHANGELOG.md CHANGELOG_ZH.md && git commit -m "chore(release): publish X.Y.Z version and update changelog"`

### 5. Tags & remote push
- **Create an annotated tag**: `git tag -a vX.Y.Z -m "Release vX.Y.Z"`
- **Push main branch and tag**: first `git push origin main`, then `git push origin vX.Y.Z` (triggers the GitHub Actions `release.yml` build pipeline).

### 6. CI monitoring & Release sync
- **Monitor CI builds**: monitor the GitHub Actions run status (`release.yml`) in the background; wait for the build and packaging to finish.
- **Update the GitHub Release body**: after CI finishes creating the release, run `./scripts/build_release_notes.sh vX.Y.Z > /tmp/release_notes_vX.Y.Z.md` to generate bilingual text containing `## English` and `## 简体中文`, then run `gh release edit vX.Y.Z --notes-file /tmp/release_notes_vX.Y.Z.md` to add the full update notes (automatically triggers MirrorChyan mirroring and log sync).
- **Summarize the result**: report the new version number, the Release link, and the APK artifact size.

## 14. GitHub Collaboration & CI Conventions

- **Confirm before externally visible actions**: without an explicit user instruction, do not comment on issues/PRs, close issues, or delete contributor branches. `Closes #N` in a commit message auto-closes the issue after push; use `Refs #N` when unconfirmed.
- **PR merge method**: always merge commits (`gh pr merge <N> --merge`), never squash/rebase, preserving contributor history.
- **CI and repo settings are shared configuration**: explain before changing `.github/workflows/*`, Actions policies, branch protection, or secrets.
- **`pull_request_target` needs an event-policy allowlist**: since 2026-12-02 GitHub blocks `pull_request_target` Actions runs on public repos by default; a blocked run shows as `startup_failure` with a misleading "workflow file issue" message in `gh run view` (the real reason is on the web run page). The workflow must be allowlisted in Settings -> Actions -> Policies; the allowlist is per-event, so include every other event the workflow uses (e.g. `issues`) or they stop too.
- **CI gates**: PRs and main both run `development.yml` (copy native libs -> JNI symbol coverage -> architecture gate -> i18n gate -> unit tests -> `lintDebug` -> `assembleDebug`); confirm these are green before merging, and if red on pre-existing main problems, fix main first.

## 15. Fork Customizations & Upstream Merge Policy

This repository (the zenMNKY "redux" fork) is a fork of upstream ReveriePaint. **Upstream is the source of truth** for the engine, architecture and most of the UI; this fork layers a fixed set of UI/UX customizations on top. The registry in §15.2 is the contract of what must survive every upstream merge.

### 15.1 Upstream merge policy (mandatory)

- **Favour upstream while merging.** Resolve every conflict in favour of upstream (`git merge -X ours <upstream>` when upstream is the merged side, or take upstream's hunk), so the tree keeps compiling and follows upstream's refactors, renames and file splits. Taking upstream's side for a clashing file is acceptable; silently dropping a §15.2 item is not.
- **Then restore the fork features.** Immediately after the merge, re-apply **every item in §15.2** ("restore after merge"). A merge is not finished until each listed customization is present **and wired** (the toggle exists, persists, and is consumed by the behaviour), not merely present as a leftover string.
- **Do not rewrite upstream architecture to keep a customization.** Port the customization onto upstream's new structure (add parameters / new extension files, §5); preserve the fork's behaviour, not its old code shape.
- **References for the restore:** the fork's customizations are exactly the commits upstream does not have (`git log <upstream-release-tag>..<fork-tip> --no-merges`); the pre-merge fork snapshot is branch `pre-upstream-merge-20261220` (`69009fde`). `git diff <upstream-release-tag> main` lists everything the fork currently adds on top of upstream — keep this diff intentional.
- **Precedent / cautionary tale:** the upstream v1.15.0 merge silenced compile clashes with the "realign to upstream" commits (`1e1a9dba`, `0d1a6442`), which replaced fork-customized UI files with upstream's and dropped most of §15.2. They were later reverted (`a8bcf719`). Do not repeat this: if you must realign to compile, **then immediately re-apply §15.2**.

### 15.2 Fork customization registry (restore after every upstream merge)

| Area | Customization | Key identifiers / files |
|---|---|---|
| Layout | Top bar stays at the right edge in left-handed mode; top-bar-attached panels (Layers, Settings) follow it | `topBarRightInLeftHand`, `topBarAtEnd` — `PaintViewModelUiConfig.kt`, `LayoutSettingsSubPage.kt`, `TopBar.kt`, `LayerPanel.kt`, `SettingsPanel.kt`, `PaintingPage.kt` |
| Selection | "Show Selection Zebra Bars" toggle (45° diagonal mask over the unselected area) | `showSelectionZebra`, `settings_show_zebra` — `SettingsTabPage.kt`, `CanvasOverlaySections.kt`, `PaintViewModelSettingsPersist.kt` |
| Selection | Path selection tool (id `path`) **while keeping** the polygon selection tool | `Tool.PATH` — `PaintModels.kt`, `PaintingSelectionPanels.kt`, `CanvasTouchViewToolGesture.kt`, `ShapeState.kt`, `res/drawable/ic_path.xml`, `reverie_jni_selection.cpp` |
| Brush Studio | Color tab leads with the Color Smudge group, above the colour source / jitter group | `BrushStudioTabsExtra.kt` |
| Quick menu | Quick menu as a toolbar button (one-shot action, no "open" state) | `Tool.QUICK_MENU`, `quick_menu` — `ToolRail.kt`, `PaintingPage.kt`, `ShortcutCatalog.kt` |
| Quick windows | Quick Layers minimise button + mini icon; quick colour / OKLCH window content & layout (collapsed square icon, centre-pill minimise) | `QuickLayerWindow.kt`, `QuickColorWindow.kt`, `QuickOklchWindow.kt`, `QuickActionWindow.kt`, `QuickBrushWindow.kt`, `PaintViewModelQuickWindows.kt`, `QuickWindowFitEffect.kt`, `FloatingWindowClamp.kt` |
| Palettes | All palette tabs restored; no "selected swatch group" header/matrix row (unified swatch-group list); .aco/.ase import | `ColorPanel.kt`, `ColorComponents.kt`, `ColorPalettesPage.kt`, `PaletteGroups.kt`, `PaletteGroupMenu.kt`, `SwatchFileParser.kt`, `PaintViewModelPalette.kt` |
| Brush panel | Hover name popups for brushes and groups; five compact view modes | `BrushPanel.kt`, `BrushPanelViewMode.kt`, `HoverNameTip.kt`, `BrushUiExtensions.kt`, `BrushPropertyPage.kt` |
| Fonts | Font groups (create / rename / delete, assign, export & restore with backup) | `FontGroups.kt`, `FontManager.kt`, `FontPickerDialog.kt`, `LocalBackupEngine.kt` |
| Stylus | Global pressure-curve section placed at the top of Stylus settings | `StylusSettingsSubPage.kt` |
| Layers | Layer settings item order (Transfer Down above Merge Down; Fill with Foreground beside Selection from Layer) and layer-panel side/tweaks | `PaintViewModelLayers.kt`, `LayerDetailPanel.kt`, `LayerListView.kt`, `LayerRow.kt` |
| Misc | Reference window minimise; quick-action mini/expanded states (gear is the last button); layer panel opens on the top-bar side | `ReferenceWindow.kt`, `QuickActionWindow.kt`, `LayerPanel.kt` |
| Build / identity | Fork installs beside upstream (`applicationId com.reverie.paint.redux`) with a stable debug signing key | `app/build.gradle.kts`, `app/debug.keystore` |

**Keep upstream, do not re-add:** hold-to-pan / hold-to-zoom on pen/tablet buttons is upstream's own feature (`heldTool`, `BrandHoldRow`, `temporaryTools` "pan"/"zoom", `physicalButtons`); the fork's older `CANVAS_PAN_HOLD` / `CANVAS_ZOOM_HOLD` variant is obsolete — keep upstream's implementation.

**Acceptance check for each item:** the setting/button exists in the UI, is persisted to the fork's prefs, and is actually consumed by the rendering/behaviour code — not just defined.
