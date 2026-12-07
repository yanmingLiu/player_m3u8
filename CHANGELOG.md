## 0.1.9

### 中文

- 将 Android `SimpleCache` 初始化、目录统计与清理移入后台 I/O 线程，支持引擎附加时异步预热与无锁读取（未就绪时自动降级直连），并将 iOS 缓存文件统计与清理移出主线程。
- 将 Android `ExoPlayer` 的创建、播放与释放迁至共享串行 `HandlerThread`，配置 `releaseTimeoutMs` / `detachSurfaceTimeoutMs` 与慢释放日志，并新增默认关闭的调试期主线程卡顿看门狗（`setDebugWatchdogEnabled`）。
- 统一 Android/iOS 首帧信号 `hasFirstFrame`（`firstFrame` 事件），修正 `play()` 语义不再直接派发 `playing`，补齐双端音频焦点及耳机拔出/中断处理，并按 `sourceGeneration` 过滤过期事件。
- 新增统一错误分类 `M3u8ErrorCategory`（`source`/`network`/`expired`/`decoder`/`renderer`/`disposed`/`timeout`/`unknown`），并在 Android 视频硬解失败后执行一次显式软解降级重建（自定义 `MediaCodecSelector`，同时覆盖 HLS 与 Progressive/MP4）。
- 瘦身 250ms `progress` 事件载荷（保留已选字幕/音轨状态）；`M3u8PlayerController.setSource` 与 `retry` 并发时静默取代旧请求不再抛 `StateError`，新增 `commandHistory` 命令诊断轨迹。

### English

- Moved Android `SimpleCache` initialization, size calculation, and cleanup off the main thread with async warm-up and lock-free reads (falling back to direct playback when unready), and moved iOS cache info/cleanup onto a background queue.
- Moved Android `ExoPlayer` creation, playback commands, and `release()` onto a shared serial `HandlerThread`, configured `releaseTimeoutMs`/`detachSurfaceTimeoutMs` with slow-release warnings, and added an opt-in debug main-thread watchdog (`setDebugWatchdogEnabled`).
- Unified `hasFirstFrame` (`firstFrame` event) across Android and iOS, stopped emitting `playing` eagerly from `play()`, added audio focus / audio interruption handling, and added `sourceGeneration` event filtering.
- Added unified `M3u8ErrorCategory` classification and one-time explicit software decoder fallback on Android video decoder failures via a custom `MediaCodecSelector` covering both HLS and Progressive/MP4.
- Slimmed 250ms `progress` event payloads while preserving selected subtitle/audio track state, made concurrent `M3u8PlayerController.setSource` and `retry` calls supersede earlier requests silently without throwing `StateError`, and added `commandHistory` diagnostics.

## 0.1.8

### 中文

- 修复初始化与切源或销毁重叠时旧播放器未释放的问题。
- iOS 自动识别网络 `.m3u8`，当前 HLS 视频暂停后继续磁盘预取，seek 后优先下载目标分片。修复单文件预缓存取消后仍报告完成的问题。
- Android 从 Media3 已加载的视频轨道获取清晰度，避免初始化时在主线程读取播放列表。HLS 任务快照保留已上报的进度。
- 修复点击显示和隐藏控制层后亮度回退的问题，并让 iOS 模拟器的连续亮度手势从上次调整值继续。

### English

- Release players whose creation finishes after disposal or a source switch.
- Recognize network `.m3u8` URLs on iOS, continue HLS disk prefetch while paused, and prioritize the target segment after a seek. Prevent cancelled progressive downloads from reporting completion.
- Read Android quality options from loaded Media3 tracks without fetching the playlist on the main thread. Preserve reported progress in HLS task snapshots.
- Preserve gesture brightness when playback controls toggle and across successive adjustments on the iOS simulator.

## 0.1.7

### 中文

- 音量控制改为同步系统媒体音量，并将物理音量键或控制中心的变化回传到播放器状态；Android 亮度继续保持 Activity window 级，iOS 继续同步系统屏幕亮度。

### English

- Changed volume control to synchronize system media volume and reflect hardware-button or Control Center changes in player state. Android brightness remains Activity-window scoped, while iOS continues to synchronize system screen brightness.

## 0.1.6

### 中文

- 迁移 Android 构建到 AGP 9 内置 Kotlin，移除 `org.jetbrains.kotlin.android` / `kotlin-android` 和 `kotlinOptions`。
- example 同步升级 AGP 9.1、Gradle 9.3.1，并启用 `android.builtInKotlin=true`。
- 将最低 Flutter/Dart 约束提升到 Flutter 3.44 / Dart 3.12。

### English

- Migrated Android builds to AGP 9 built-in Kotlin and removed `org.jetbrains.kotlin.android`, `kotlin-android`, and `kotlinOptions`.
- Updated the example to AGP 9.1, Gradle 9.3.1, and enabled `android.builtInKotlin=true`.
- Raised the minimum Flutter/Dart constraints to Flutter 3.44 / Dart 3.12.

## 0.1.5

### 中文

- 新增本地文件和 Flutter Asset 播放，分别通过 `M3u8Source.file(...)` 和 `M3u8Source.asset(...)` 接入；支持 package Asset。
- 调整 `auto` 格式判断：`.m3u8` 仍启用 HLS 专项能力，其他来源由 Android Media3 或 iOS AVPlayer 按普通媒体处理。
- 保留网络 HLS 分片预取和 progressive MP4/MOV 完整文件预取；本地文件和 Asset 不进入网络预取流程，并对相关调用返回明确错误。
- 保持 Flutter `Texture` 渲染、播放状态、QoE、播放器控制和 source 切换生命周期不变。

### English

- Added local-file and Flutter Asset playback through `M3u8Source.file(...)` and `M3u8Source.asset(...)`, including package assets.
- Updated `auto` format handling: `.m3u8` still enables HLS-specific features, while other sources are handled as regular media by Android Media3 or iOS AVPlayer.
- Preserved segmented HLS prefetch and full-file progressive MP4/MOV prefetch. Local files and assets do not enter the network prefetch path and unsupported calls return an explicit error.
- Kept Flutter `Texture` rendering, playback state, QoE, player controls, and source-switch lifecycle unchanged.

## 0.1.4

### 中文

- iOS 插件新增 Swift Package Manager 支持，并继续保留 CocoaPods；两种包管理器复用同一份 Swift 源码和隐私清单。
- 修复 Flutter 3.47 下 example 剧集标签换行溢出，以及宽屏剧集网格高度与点击区域不一致的问题。

### English

- Added Swift Package Manager support for iOS while retaining CocoaPods. Both package managers share the same Swift sources and privacy manifest.
- Fixed example episode-tab overflow and wide-layout grid hit testing on Flutter 3.47.

## 0.1.3

### 中文

- 新增可选 `M3u8PlayerGestureControls` 手势层：播放区域左侧上下滑动调节亮度，右侧上下滑动调节播放器内音量，左右滑动预览并在松手后 seek。
- 新增屏幕亮度平台能力；Android 调节当前 Activity window 亮度，iOS 调节 `UIScreen.main.brightness`。
- 手势层默认不内置进 `M3u8Player`，业务需要时显式包裹；也可以通过 `M3u8GestureControlsConfig` 关闭整体手势、单项手势或模拟器亮度遮罩兜底。
- example 播放区域接入手势层，并优化竖屏嵌套滚动列表时的手势识别。

### English

- Added optional `M3u8PlayerGestureControls`: vertical drags on the left adjust brightness, vertical drags on the right adjust player volume, and horizontal drags preview and seek on release.
- Added screen-brightness platform APIs. Android adjusts the current Activity window brightness, and iOS adjusts `UIScreen.main.brightness`.
- Gesture controls are not built into `M3u8Player` by default. Apps opt in by wrapping the player and can disable all gestures, individual gestures, or the simulator-friendly brightness dimming fallback through `M3u8GestureControlsConfig`.
- The example player now uses the gesture layer and handles portrait nested-scroll playback areas more reliably.

## 0.1.2

### 中文

- 修复 iOS Texture 黑屏问题：`AVPlayerItemVideoOutput` 现在输出 IOSurface-backed `CVPixelBuffer`，确保 Flutter/Metal 合成路径能显示真实视频帧。
- iOS HLS 播放主链路恢复为直接 AVPlayer 播放远程 HLS，避免磁盘预取和 ResourceLoader 影响播放兼容性；独立预缓存能力保留。
- 改进 iOS 取帧节奏、seek/播放后的帧刷新通知，以及首帧/空帧/像素缓冲诊断字段。
- 修复 Flutter Texture 初始化死锁：拿到 native texture id 后即创建 `Texture`，在真实视频尺寸返回前使用 16:9 临时尺寸。
- 播放、平台调用、缓存/下载错误现在会在 debug 控制台输出结构化上下文；example 会通过 SnackBar 反馈播放、下载和操作错误。
- Android HLS/progressive 缓存错误事件新增 `details`，并同步输出 Logcat，方便定位任务、URL、分片、重试和底层异常。
- 收紧 iOS 播放 diagnostics，不再输出完整播放 URL，并改用更稳健的 HLS master playlist parser 解析清晰度列表。
- example 默认源切换为 Mux Big Buck Bunny，便于验证 iOS HLS 画面渲染。

### English

- Fixed iOS Texture black screen rendering. `AVPlayerItemVideoOutput` now emits IOSurface-backed `CVPixelBuffer` frames so Flutter/Metal can composite actual video frames.
- Restored direct AVPlayer remote-HLS playback as the primary iOS playback path to avoid disk-prefetch and ResourceLoader interference; standalone precache remains available.
- Improved iOS frame sampling cadence, frame refresh notifications after play/seek, and first-frame, nil-frame, and pixel-buffer diagnostics.
- Fixed Flutter Texture initialization deadlock by creating the `Texture` as soon as the native texture id is available, using a temporary 16:9 size until the real video size is reported.
- Playback, platform-call, cache, and download errors now print structured debug context; the example app surfaces playback, download, and action failures through SnackBars.
- Android HLS/progressive cache error events now include `details` and Logcat output with task, URL, segment, retry, and underlying exception context.
- Tightened iOS playback diagnostics so full playback URLs are no longer emitted, and switched HLS quality discovery to a more robust master-playlist parser.
- Switched the example default source to Mux Big Buck Bunny for easier iOS HLS rendering verification.

## 0.1.0

### 中文

- 增加商用试点边界说明和 `COMMERCIAL_ACCEPTANCE.md` 验收清单，明确自动化检查、真机播放矩阵、弱网/缓存/生命周期验收项。
- iOS HLS 磁盘预取新增 playlist capability guard；live/event playlist、`#EXT-X-BYTERANGE`、I-frame-only、复杂加密或 DRM playlist 会上报 `unsupported_hls_playlist`，播放链路继续交给 AVFoundation。
- 播放事件新增跨平台 `diagnostics` 上下文，包含 session/source 标识、sourceType、播放位置、缓冲位置、平台和缓存 key 状态，便于线上错误和 QoE 归因。
- 补充 Android、iOS 和 Dart 测试覆盖，强化缓存任务参数校验、未知任务错误、HLS capability 判断和 cache error code 解析。
- README 明确当前不支持 DRM/FairPlay/Widevine、后台播放、锁屏控制、AirPlay、Cast、Picture in Picture、低延迟直播，以及 iOS progressive 外部字幕限制。
- 初始化 Flutter HLS/m3u8 播放插件。
- 增强缓存系统：支持 source 级 `cacheKey`、独立预缓存任务列表、暂停/恢复/取消、优先级、并发限制、source 级缓存查询/清理，以及扩展缓存观测字段。
- 支持 progressive MP4/MOV 独立磁盘预取；Android 复用 Media3 `SimpleCache`，iOS 完整预取后复用 app caches 文件。
- example 将 More sheet 的“不感兴趣”替换为下载列表，并在 QoE 面板上方新增缓存/下载指标看板。
- 明确区分播放器内部磁盘缓存和业务独立下载任务；下载列表只展示独立任务，内部缓存只进入播放器缓存指标。
- example 下载列表支持显示资源名称、暂停/恢复/取消、完成后点击本地缓存播放，并持久化下载记录用于启动后恢复已完成任务。
- `configure` 支持运行期调整 `maxConcurrentPrecacheTasks`；缓存容量变更和全量清理仍要求没有活跃播放器和独立下载任务。
- example 对当前 source 下载做同源去重，播放活跃时将独立下载并发降为 1，降低缓存和下载同时进行时的网络/IO 压力。
- 支持 iOS 和 Android Texture 渲染。
- Android 使用 Media3 ExoPlayer，iOS 使用 AVFoundation。
- 支持播放、暂停、seek、dispose、播放列表 source 切换。
- 支持播放状态、进度、播放器缓冲、磁盘缓存进度、视频尺寸和错误事件。
- 支持当前 source 的磁盘预取；切换 source 时取消旧 source 主动缓存任务。
- example 提供播放列表、上一条/下一条、跳转、三层进度条和缓存进度展示。

### English

- Added commercial-pilot boundaries and `COMMERCIAL_ACCEPTANCE.md` with automated checks, real-device playback matrix, weak-network, cache, and lifecycle acceptance items.
- Added an iOS HLS disk-prefetch playlist capability guard. Live/event playlists, `#EXT-X-BYTERANGE`, I-frame-only playlists, complex encryption, and DRM playlists now report `unsupported_hls_playlist` while playback remains delegated to AVFoundation.
- Added cross-platform `diagnostics` context to playback events with session/source identifiers, sourceType, playback position, buffered position, platform, and cache-key state for production error and QoE attribution.
- Expanded Android, iOS, and Dart tests for cache task validation, unknown task errors, HLS capability detection, and cache error-code parsing.
- README now explicitly documents unsupported DRM/FairPlay/Widevine, background playback, lock-screen controls, AirPlay, Cast, Picture in Picture, low-latency live streaming, and iOS progressive external subtitle limitations.
- Initial Flutter HLS/m3u8 player plugin.
- Expanded cache support with source-level `cacheKey`, standalone cache task listing, pause/resume/cancel, priority, concurrency limit, source-level cache info/clear, and richer cache telemetry.
- Added standalone progressive MP4/MOV disk precache. Android reuses Media3 `SimpleCache`; iOS reuses fully cached app cache files.
- The example replaces the More sheet "Not interested" action with a download list and adds a cache/download metrics panel above QoE snapshots.
- Clarified player-owned disk cache versus app-owned standalone download tasks. The download list shows only standalone tasks, while player-owned cache is surfaced through player cache metrics.
- The example download list shows resource names, supports pause/resume/cancel, opens completed items through local cache playback, and persists records to restore completed tasks after restart.
- `configure` can adjust `maxConcurrentPrecacheTasks` at runtime. Cache capacity changes and full cache clearing still require no active players or standalone download tasks.
- The example de-duplicates current-source downloads and lowers standalone download concurrency to 1 while playback is active to reduce network and IO contention.
- Added Texture rendering support for iOS and Android.
- Android uses Media3 ExoPlayer; iOS uses AVFoundation.
- Added play, pause, seek, dispose, and playlist source switching.
- Added playback state, position, player buffer, disk cache progress, video size, and error events.
- Added disk prefetch for the current source; switching source cancels the previous active prefetch task.
- Added an example app with playlist switching, previous/next controls, a layered progress bar, and cache progress display.
