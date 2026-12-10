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

Current version: `versionCode` 77 / `versionName` 1.12.1 (see `app/build.gradle.kts`).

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
./gradlew assembleRelease -PappIdSuffix=.beta   # 测试分发: 独立包名 com.reverie.paint.beta 的 release 包 (与正式版同装互不影响)
./scripts/check_jni_symbols.sh       # JNI 符号门禁: 每个 ABI 的预编译 .so 必须覆盖 Kotlin 全部 external fun
./scripts/check_native_symbols.sh    # 闭包 ABI 门禁: .so 之间的未定义符号必须能在闭包或 Android 平台库里解析 (改/刷新预编译库后必跑)
./scripts/check_architecture.sh      # 架构门禁: ui→core→model 单向依赖 / JNI 边界封装 / C++ SPDX 头 / 禁用进程中止 API (CI 也在跑)
./scripts/refresh-prebuilt-jni.sh    # 把最新原生构建产物 strip 后刷新到预编译库 (third_party + jniLibs)
./scripts/check_krita_sync.sh        # Krita 上游同步门禁: 3-way 合并预演, 判断冲突是否落在 patches/krita/hooks.txt 预期文件
./scripts/build_release_notes.sh vX.Y.Z   # 生成含 ## English / ## 简体中文 的双语 release 正文 (CI 发版时自动调用)
./scripts/build_native.sh --abi armeabi-v7a     # 重编 32 位 C++ 并刷新 32 位预编译闭包 + 自动跑符号门禁
```

**CI 门禁顺序** (`.github/workflows/development.yml`, PR 与 main 都会跑): 拷贝原生库 → JNI 符号覆盖 → 架构门禁 → `testDebugUnitTest` → `lintDebug` → `assembleDebug`。**新增的 lint error (不在 `lint-baseline.xml`) 会直接让 CI 失败**, 所以改 UI/资源后要本地跑 `lintDebug`。

**改动 Kotlin 代码后至少运行 `compileDebugKotlin`; 改动 `model/` 或纯逻辑代码后运行 `testDebugUnitTest`; 新增/删除 `ReverieCoreBridge.kt` 的 `external fun` 或改 C++ 后必须跑 `check_jni_symbols.sh` 并刷新对应 ABI 的预编译库 (否则装出来的包一调用新方法就 UnsatisfiedLinkError); 刷新/替换任何预编译 `.so` 后还必须跑 `check_native_symbols.sh`——它查的是 .so 之间的 C/C++ 依赖, 确保闭包符号完整无缺失 (见 `docs/INCIDENT-1.6.2-CRASHES.md`)**

## 3. Directory Structure

```
app/src/main/java/com/reverie/paint/     # 正式(与 debug 共用)代码
├── MainActivity.kt          # 应用入口 + 页面路由 (Page.HOME/CREATE/PAINTING/REPLAY)
├── core/                    # 引擎桥接层 (不含 Compose UI)
│   ├── ReverieCoreBridge.kt #   JNI 外部函数声明 (唯一 JNI 边界)
│   ├── PaintViewModel.kt    #   主 ViewModel (UI 状态 + 引擎调用)
│   ├── PaintViewModel{Brush,Layers,Tools,Filters,Projects,Shortcuts,
│   │                  Adjustment,Animation,AnimationExport,Memory}.kt
│   │                        #   ViewModel 扩展文件 (同包同类的 partial 模式)
│   │   PaintViewModel{Computed,RenderThread,InputConfig,UiConfig,SettingsPersist,
│   │                  StylusSettings,QuickWindows,Session,Profile,Palette,
│   │                  BrushPanelState,AutoSaveTimer,ReferenceWindow}.kt
│   │                        #   同模式按域细分; 实例状态仍在 PaintViewModel.kt
│   ├── PaintRecorder.kt     #   绘制过程录制 (紧凑二进制事件流)
│   ├── PlaybackEngine.kt    #   回放会话与渲染线程
│   ├── RecordingEvents.kt   #   事件编解码 (零分配热路径)
│   └── 子包: brushstore/ (笔刷持久化与预设快照) / stylus/ + tablet/ (多品牌手写笔与数位板)
│            / collab/ (协同信令) / sync/ + backup/ (WebDAV 同步与本地备份) / export/ (导出编码)
│            / gl3d/ / telemetry/ (崩溃与 ANR 上报)
├── model/                   # 纯 Kotlin 数据模型 (无 Android 依赖, 可单测)
│                            #   含纯逻辑编解码 (如 GradientGgrCodec 的 .ggr 读写), 应配单测
└── ui/
    ├── theme/               # 莫兰迪主题 (Morandi 色板 + 语义色 + 圆角令牌 Theme.corners)
    ├── home/                # 主页: 最近项目/新建入口/设置子页 (含 stylus/ 各品牌校准页)
    ├── create/              # 创建画布页 (尺寸预设/背景色) + 模板工程
    ├── components/          # 跨页面复用的通用组件: Re 系列 (ReComponents/ReDialogs/ReDropdown)
    │                        #   + Liquid 交互 (Liquid.kt) + 液态分段栏 (LiquidSegmentedBar.kt) + transition/
    ├── dialog/              # 全局对话框 (更新/崩溃恢复/变更日志/诊断/外部笔刷导入等)
    ├── widget/              # Android 桌面 Glance 小组件 (创作统计/最近画作)
    ├── replay/              # 回放页
    └── painting/            # 绘画页 (按职责分子包)
        ├── PaintingPage.kt  #   页面编排根 (唯一由 MainActivity 直接引用的入口)
        ├── TopBar.kt / PaintingDialogs.kt / ToolbarCustomizeDialog.kt / TextInputGuard.kt
        ├── ExportTabPage.kt / ReferenceWindow.kt / CountdownTimerWindow.kt
        ├── PaintingQuickWindows.kt   #   悬浮快捷窗口宿主 (QuickAction/QuickBrush/QuickColor 等)
        ├── canvas/          #   CanvasView 手势绘画 / CanvasOverlay / 变换状态
        │                    #   CanvasTouchView.kt 只留类状态与 View 回调;
        │                    #   同域实现在 CanvasTouchView{TouchDispatch,ToolGesture,
        │                    #   Render,Assist,ShapeGesture,Stylus,Liquify,Panel,
        │                    #   FrontBuffer,Transform,Cursor}.kt (扩展函数)
        ├── layers/          #   图层树/图层详情/滤镜页/曲线图/渐变编辑器
        ├── brush/           #   笔刷面板 + 笔刷工坊 (BrushStudio)
        ├── panels/          #   工具栏/工具属性面板/取色器/设置面板/选区浮窗
        ├── animation/       #   时间轴/X-sheet/镜头关键帧/音频轨
        ├── collab/          #   协同茶绘 HUD/房间面板/远端光标
        └── quick{action,brush,color,layer,oklch}/   #   各悬浮快捷窗口实现

app/src/debug/              # debug-only source set: dev/perf-only code & copy (PerfHud, debug strings)
app/src/release/           # release-only source set: same-signature empty implementations (not shipped in the official package)
                            # see docs/RENDER-OPTIMIZATION.md §6.2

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

其他目录:
docs/       # 中文开发文档; PROGRESS.md 为推进日志, 完成里程碑时更新
patches/    # Krita 补丁集 (patches/krita/*.patch 与维护说明 README.md)
scripts/    # 构建与门禁 (build_native.sh / copy_jni_libs.sh / refresh-prebuilt-jni.sh /
            #   check_{jni_symbols,native_symbols,architecture,krita_sync}.sh / build_release_notes.sh)
            #   + 诊断与回放工具 (symbolize_crash.sh / archive_symbols.sh / replay-*.py / perf-*.py)
third_party/android-native-libs{,-armeabi-v7a}/  # 预编译动态库闭包 (按 ABI 各一套, 已 strip)
art/        # 图标素材
```

### 3.3 Scripts inventory

- `build_native.sh [--abi armeabi-v7a]`: full native rebuild (recompile C++ and package all dynamic libs); `--abi armeabi-v7a` rebuilds the 32-bit C++ and refreshes the 32-bit closure.
- `copy_jni_libs.sh [--no-jni] [--abi <abi>] [src-dir]`: copy precompiled libs into `app/src/main/jniLibs/<abi>` (default arm64-v8a).
- `check_jni_symbols.sh`: JNI symbol gate (per ABI).
- `check_native_symbols.sh`: closure ABI gate (.so cross-dependencies resolve within the closure or Android platform libs).
- `check_architecture.sh`: enforces the unidirectional dependency rule (model must not import core/ui; core must not import ui), the JNI boundary (external fun only in ReverieCoreBridge.kt), and SPDX GPL headers on all .cpp/.h under app/src/main/cpp.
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

### UI 统一性规范 (新增/改动 UI 必读)

新 UI 必须与既有内建 UI **形似且交互似**, 并优先复用 `ui/components` 的共享组件, 禁止手绘"同款":

- **复用共享组件, 不要手绘同款**: 按钮/图标按钮/标签/输入框/对话框/下拉一律用 Re 系列 —— `ReTextButton` (带 `icon` 的玻璃胶囊, 替换 material3 Button/TextButton)、`ReIconButton`、`ReChip`、`ReSectionTitle`、`ReTextInput` (替换 ad-hoc 文本弹窗里的 `OutlinedTextField`)、`ReDialogSurface` / `ReConfirmDialog`、`ReMenuItem` / `ReDropdownMenu`、`ReSlider` / `ReSwitch`; 横向分段选择用 `LiquidSegmentedBar`
- **圆角走语义令牌**: 用 `Theme.corners.{xs,sm,md,lg,card,panel,dialog}`, 形状写 `RoundedCornerShape(Theme.corners.x)`; 不要写 `Theme.cornerShape(6.dp)` 这类字面量, 也不要把已缩放的令牌再套进 `Theme.corner()/cornerShape()` (会二次缩放)。胶囊类控件 (滑块轨/指示点/液态滑块) 保持全圆角, 不跟令牌缩放
- **颜色只用语义色**: `Theme.current` / `Morandi`, 不散落硬编码
- **文案取用**: Composable 体内一律 `stringResource(R.string.*)`; 启动器回调 / `onClick` 等非 Composable 作用域需要文案时, 先在体内解析成变量再引用 —— 直接 `context.getString(...)` 会触发 lint `LocalContextGetResourceValueCall`, 而 CI 的 `lintDebug` 会因此失败
- **面板形态**: 绘画页新增面板是工具式开关 (不是常驻弹窗); 工具属性面板用内置胶囊且必须可关闭
- **可达性**: 折叠/展开行里的动作要有可见指示; 关键动作 (保存/删除等) 在条目任何状态下都要可达, 不要只藏在长按或下拉里
- **文本输入必须屏蔽画布快捷键**: 内嵌在画布同一焦点树里的输入框 (浮窗/面板内, 非 Dialog/Popup) 聚焦期间要挂 `TextInputGuard(vm)` —— 否则 `layer_delete` 默认绑定的 Backspace/Delete 会误触发 (曾导致误删图层)。用 `Modifier.onFocusChanged` 跟踪焦点 + `if (focused) TextInputGuard(vm)`; Dialog/Popup 窗口内的输入框不需要 (事件到不了画布根节点与 `MainActivity.dispatchKeyEvent`)
- **动效**: 走 `Motion` 规格 (`Motion.springSpec()` / `Motion.enterSpring()` 等), 并尊重 `UiAnimationSpeed.OFF` (关闭动效时用 `EnterTransition.None` / `snapTo`)

## 7. C++ 与 Krita 引擎编码规范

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

1. **改动前 — 影响评估**: 定位目标域 → 全文搜索调用点 → 按 §5 列出"可能受影响的功能清单"; 同时核对 §4 铁律是否触及 (线程模型/双缓冲/零分配/手势 key)
2. **改动中 — 最小 diff**: 只改与目标相关的代码, 不顺手重构无关部分; 保持每个中间步骤可编译
3. **改动后 — 两轮自检**:
   - **第一轮 (机械验证)**: 按改动范围运行 §2 命令 — 至少 `compileDebugKotlin`; 改 `model/` 或纯逻辑加跑 `testDebugUnitTest`; 改 UI/资源加跑 `lintDebug` (新增 lint error 会直接挂 CI); 改依赖方向加跑 `check_architecture.sh`; 大范围改动加跑 `assembleDebug`; 动过 JNI 边界 (`external fun` / `reverie_jni_*.cpp`) 必须加跑 `check_jni_symbols.sh`, arm64 与 armv7 都要绿; 动过 Krita 源码或更新预编译库必须额外跑 `check_native_symbols.sh`
   - **第二轮 (回归审查)**: 对照第 1 步的影响清单, 逐一重新检查每个调用方行为是否被破坏; 重点确认新代码未违反 §4 铁律, 发现问题必须修复后重跑第一轮
   - **引擎/C++ 改动**: 额外真机手动回归受影响路径 (笔画/图层/撤销/滤镜等), 结果写入 commit body
4. **收尾**: 按需更新 §11 文档; commit 信息按 §10 规范注明验证方式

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

Conventional Commits, **Chinese description**, format:

```
<type>(<scope>): <subject>
```

- type: `feat` / `fix` / `refactor` / `perf` / `docs` / `build` / `revert`
- scope: lowercase domain names, may be multiple: `brush` `layer(s)` `render` `stroke` `filter` `selection` `ui` `jni` `transform` `roundmarker` etc.
- subject: one sentence describing the behavior result rather than the process; fix commits must state the root cause and verification method in the body
- Example: `fix(roundmarker): 圆头笔刷边缘像素改用 COMPOSITE_OVER 混合替代裸 memcpy, 消除笔画交叉处的白边`

## 11. Documentation Standards

- Research conclusions and experiment records go into `docs/<TOPIC>.md` (e.g., `FILTER-LAYER-RESEARCH.md`); rollback experiments must be documented when discovered.
- There is no `docs/PROGRESS.md` in the current tree; milestone updates are recorded via `docs/<TOPIC>.md` files.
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
- **Commit version changes**: run `git add app/build.gradle.kts CHANGELOG.md CHANGELOG_ZH.md && git commit -m "chore(release): 发布 X.Y.Z 版本并更新变更日志"`

### 5. Tags & remote push
- **Create an annotated tag**: `git tag -a vX.Y.Z -m "Release vX.Y.Z"`
- **Push main branch and tag**: first `git push origin main`, then `git push origin vX.Y.Z` (triggers the GitHub Actions `release.yml` build pipeline).

### 6. CI monitoring & Release sync
- **Monitor CI builds**: monitor the GitHub Actions run status (`release.yml`) in the background; wait for the build and packaging to finish.
- **Update the GitHub Release body**: after CI finishes creating the release, run `./scripts/build_release_notes.sh vX.Y.Z > /tmp/release_notes_vX.Y.Z.md` to generate bilingual text containing `## English` and `## 简体中文`, then run `gh release edit vX.Y.Z --notes-file /tmp/release_notes_vX.Y.Z.md` to add the full update notes (automatically triggers MirrorChyan mirroring and log sync).
- **Summarize the result**: report the new version number, the Release link, and the APK artifact size.

### 6. CI 监控与 Release 同步
- **监控 CI 构建**: 后台监控 GitHub Actions 运行状态 (`release.yml`), 等待编译与打包完成
- **Release 正文由 CI 自动写入, 不要手动编辑**: `release.yml` 在创建 release 前会运行 `./scripts/build_release_notes.sh <tag>` 生成含 `## English` 与 `## 简体中文` 的双语正文, 并以 `body_path` 交给 `softprops/action-gh-release`; 因此 **AI 不需要再执行 `gh release edit` 补正文**, 只需确认 release 正文里两段标题都在。仅当 CI 生成的正文缺失或需要人工补充说明时, 才手动 `gh release edit vX.Y.Z --notes-file <文件>`
- **Discord 公告自动发送**: `discord-announce.yml` 会在 release 就绪后自动推送中英双语亮点 (未配置 `DISCORD_WEBHOOK_URL` 时跳过), 无需人工干预
- **MirrorChyan 同步**: 仍由 `release.yml` 的后续步骤触发, 无需手动操作
- **结果汇总汇报**: 向用户提供新版本号、Release 链接与 APK 产物大小

## 14. GitHub 协作与 CI 约定

- **对外可见动作先确认**: 未经用户明确指示, 不要在 issue / PR 下发表评论, 不要关闭 issue, 不要删除贡献者分支。提交信息里的 `Closes #N` 会在推送后自动关闭 issue, 未经确认时用 `Refs #N`
- **PR 合并方式**: 统一用 merge commit (`gh pr merge <N> --merge`), 不 squash / rebase, 保留贡献者提交历史
- **CI 与仓库设置属于共享配置**: 改 `.github/workflows/*`、仓库 Actions 策略、分支保护、secrets 之前先说明再执行
- **`pull_request_target` 需要事件策略放行**: GitHub 自 2026-12-02 起对公开仓库默认禁止 `pull_request_target` 触发 Actions; 被拦截的运行表现为 `startup_failure` + `gh run view` 提示 "This run likely failed because of a workflow file issue" (措辞误导, 实际是策略拦截, 浏览器里的运行页才有真实原因)。依赖该触发器的工作流要在 Settings → Actions → Policies 放行; 事件策略是**白名单**, 必须把该工作流用到的其它事件 (例如 `issues`) 一并放行, 否则会被一起停掉
- **CI 门禁**: PR 与 main 都会跑 `development.yml` (拷贝原生库 → JNI 符号覆盖 → 架构门禁 → 单测 → `lintDebug` → `assembleDebug`); 合并前确认这些检查是绿的, 若红在 main 既有问题上则先修 main
