package com.u707t.panelfm.ui.preview

import android.media.AudioManager
import android.view.WindowManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.u707t.panelfm.AppContainer
import com.u707t.panelfm.core.common.MimeTypes
import com.u707t.panelfm.core.ui.MtIcon
import com.u707t.panelfm.core.ui.MtVectorIcon
import com.u707t.panelfm.core.vfs.VfsUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 媒体播放（MT 风格 · 纯悬浮控制层）：
 *  - 顶：← / 文件名 / ⋮（倍速 · 循环 · 播放列表 · 画面 · 静音），全部悬浮在画面上（无灰条）
 *  - 底：`当前时间 ——— 进度条 ——— 总时长` ＋ 矢量图标控制行：
 *    `⤨  |◀  ⏯（居中）  ▶|  ↻1`（5 键均分，播放键正好居中；最右 = 顺序播放 / 单曲循环开关）
 *  - 播放列表：右侧滑出面板，当前项高亮 + 打开时自动滚到当前项，点按切换（顶栏 ⋮ 或控制层入口打开）
 *  - 左缘：锁定小圆钮；右缘：静音小圆钮；竖滑浮现中央胶囊：右 = 音量 / 左 = 应用内亮度（照 IRIS）
 *  - 手势：单击显隐（播放中 5s 自动隐藏）；双击左右 ±10s、中间播放暂停；长按 2.0x；横滑进度；竖滑音量 / 亮度
 *    （底栏已没有 ±10s / 15s 按钮，这两个跨度只能靠双击左右半边触发）
 *  - 同目录音视频自动组成播放列表（⏮ ⏭）
 *  - 自动后台播放：设置 → 视频播放 里显式开启（**默认关 = 退到后台即暂停**）
 *
 * 拆分（2026-10-08 重审 §2）：本文件只保留页面骨架（状态 / 播放器效果 / 装配）；
 * 数据源见 [MediaDataSource] 所在的 `MediaDataSource.kt`，控件见 `MediaChrome.kt`，
 * 播放列表见 `MediaPlaylist.kt`，手势见 `MediaGestures.kt`，图标见 `MediaPlayerIcons.kt`，
 * 轻控件与浮层见 `MediaDraw.kt`。
 */
@androidx.media3.common.util.UnstableApi
@Composable
fun MediaScreen(container: AppContainer, uri: VfsUri, title: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val activity = context as? android.app.Activity
    val scope = rememberCoroutineScope()
    val audio = remember(context) {
        context.getSystemService(android.content.Context.AUDIO_SERVICE) as AudioManager
    }

    var error by remember { mutableStateOf<String?>(null) }

    /**
     * 音频焦点（只影响音量，**不影响播放**）——见 [MediaAudioFocus]。
     *
     * 旧实现把焦点交给 ExoPlayer（`setAudioAttributes(attrs, handleAudioFocus = true)`），
     * 焦点被占时 Media3 会：`LOSS_TRANSIENT` → `suppressionReason = 1`（有意图、READY、
     * 时钟不走）；`LOSS` → 直接 `playWhenReady = false`。两者都是「有画面、能拖、就是不播」。
     */
    var focusState by remember { mutableStateOf(MediaPlaybackPolicy.FocusNone) }
    val audioFocus = remember(context) { MediaAudioFocus(context) { focusState = it } }

    val player = remember {
        val audioAttributes = androidx.media3.common.AudioAttributes.Builder()
            .setUsage(androidx.media3.common.C.USAGE_MEDIA)
            .setContentType(androidx.media3.common.C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(container.vfsDataSourceFactory))
            /**
             * 🔴 **必须关掉（一）**：Media3 默认 `suppressPlaybackOnUnsuitableOutput = true`，
             * 一旦 `AudioManager` 认为当前音频路由「不适合」（部分 ROM / 蓝牙 / USB / 模拟器上
             * `getAudioDevicesForAttributes` 会返回空），ExoPlayer 会把**整个播放**抑制掉 ——
             * `playbackSuppressionReason = 3`、`playWhenReady` 保持 true、`STATE_READY`、
             * 缓冲继续加载、seek 还能渲染帧，唯独时钟不推进。
             */
            .setSuppressPlaybackOnUnsuitableOutput(false)
            // 拔耳机 / 断开蓝牙时自动暂停，而不是突然外放
            .setHandleAudioBecomingNoisy(true)
            .setRenderersFactory(
                androidx.media3.exoplayer.DefaultRenderersFactory(context)
                    // 硬解初始化失败时回退软解（部分 HEVC / 高码率片源只有软解能吃下）
                    .setEnableDecoderFallback(true),
            )
            .build()
            /**
             * 🔴 **必须关掉（二）**：`handleAudioFocus = false` —— 焦点由 [MediaAudioFocus] 自己管。
             *
             * Media3 的 `AudioFocusManager`（字节码已核对 1.10.1）：
             *  - `LOSS_TRANSIENT` → `PLAYER_COMMAND_WAIT_FOR_CALLBACK` → `suppressionReason = 1`；
             *  - `LOSS` → `PLAYER_COMMAND_DO_NOT_PLAY` → 直接把 `playWhenReady` 置 false；
             *  - 而它**不会自己重试申请**，所以用户再点播放也回不来。
             * 对视频预览来说这是错误取舍：没有声音可以接受，没有画面不行。
             * 关掉之后 `isPlaying ≡ (READY && playWhenReady)`，「有画面不播」在结构上不可能出现。
             */
            .apply { setAudioAttributes(audioAttributes, /* handleAudioFocus = */ false) }
    }

    /**
     * 「自动后台播放」（设置 → 视频播放；**默认关闭**，v2.1.3）。
     *
     * 直接订阅 `StateFlow<AppSettings>`：`StateFlow` 只在新值 `!=` 旧值时才发射，
     * 而设置项只可能在设置页变动 —— 那时本页已离开组合，不会因为改了个无关设置就重组。
     * 旧实现用 `map { it.backgroundPlay }` + `initial = settings.value`，后者在**组合期**
     * 读 `StateFlow.value`（lint `StateFlowValueCalledInComposition`：读它不会建立订阅）。
     */
    val settingsSnapshot by container.settings.collectAsState()
    val backgroundPlay = settingsSnapshot.backgroundPlay

    /**
     * 退到后台（Home / 最近任务 / 熄屏 / 系统弹权限页）时的行为：
     *  - **关（默认）→ 暂停**：本应用的播放器是「打开看一眼」的预览场景，
     *    退出应用后声音还在响、又没有媒体通知可以停，属于打扰；
     *  - 开 → 不干预，ExoPlayer 继续出声（音频焦点由本页自己持有，
     *    见 [MediaAudioFocus]；退到后台时焦点请求会被系统拒绝 → 静音续播）。
     *
     * 判定用 [ExoPlayer.playWhenReady] 而不是 `isPlaying`：缓冲中（还没真正出声）
     * 时 `isPlaying` 为 false，用它会漏掉「刚点开就按 Home」这一条最常见的路径。
     *
     * ⚠️ **回前台要续播「我们自己暂停的那次」。** 旧实现只暂停、不记录，回来后
     *    永远停在暂停态 —— 画面是静止的一帧、缓冲条继续涨、拖动进度条还能看到画面，
     *    用户看到的就是「视频无法播放」，而且播放键显示的是「播放」（暂停态），
     *    点了自然也没反应（其实点了会播，但没人知道要去点）。
     *    现在区分「谁暂停的」：只有**本页因退到后台自动暂停**的那次才在 ON_START 续播；
     *    用户自己按的暂停不会被抢着恢复。
     * ⚠️ 开关经 [rememberUpdatedState] 读取：设置页改完立即生效，不必重进播放器。
     */
    val backgroundPlayNow = rememberUpdatedState(backgroundPlay)
    val lifecycleOwner = LocalLifecycleOwner.current
    /** 本次暂停是「退到后台」自动做的（回前台据此续播，用户手动暂停不会被抢回来） */
    var pausedByBackground by remember { mutableStateOf(false) }
    /**
     * 「装载完成但页面不可见」时挂起的起播请求。
     *
     * 打开视频的一瞬间按 Home / 熄屏 / 被系统页盖住时，`preflightMedia` 可能还没返回；
     * 等它回来页面已经 STOPPED —— 这时直接 `playWhenReady = true` 会在后台出声
     * （而且音频焦点请求在后台很可能被拒）。挂起到 ON_START 再起播。
     */
    var resumeWhenStarted by remember { mutableStateOf(false) }
    DisposableEffect(lifecycleOwner, player) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> {
                    if (!backgroundPlayNow.value &&
                        runCatching { player.playWhenReady }.getOrDefault(false)
                    ) {
                        pausedByBackground = true
                        runCatching { player.pause() }
                    }
                }
                Lifecycle.Event.ON_START -> {
                    if (pausedByBackground) {
                        pausedByBackground = false
                        runCatching { player.play() }
                    } else if (resumeWhenStarted) {
                        // 装载完成时页面还不可见 → 现在补上那次起播
                        resumeWhenStarted = false
                        runCatching { player.play() }
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var isPlaying by remember { mutableStateOf(false) }
    /**
     * **播放意图**（`Player.playWhenReady`）—— 播放键 / 续播 / 后台暂停都以它为准。
     *
     * 为什么不能只看 [isPlaying]：缓冲中（还没出第一帧）和被音频焦点抑制时
     * `isPlaying` 都是 false，但「用户想让它在播」这件事没变。旧实现把两者混用，
     * 结果就是「点了播放没反应、缓冲条还在涨、拖动能看到画面」——
     * 见 [MediaPlaybackPolicy] 的状态表。
     */
    var playWhenReady by remember { mutableStateOf(false) }
    var playbackState by remember { mutableStateOf(Player.STATE_IDLE) }
    /** 播放抑制原因（音频焦点被占 / 输出设备不可用 …）；NONE = 正常 */
    var suppressionReason by remember { mutableStateOf(Player.PLAYBACK_SUPPRESSION_REASON_NONE) }
    /** 看门狗判定为「自救也救不回来」（状态条 +「继续播放」交给用户） */
    var stalled by remember { mutableStateOf(false) }
    /** 已自动原地自救的次数（出帧后清零；用尽才交给用户） */
    var stallRetryCount by remember { mutableStateOf(0) }
    var positionMs by remember { mutableStateOf(0L) }
    var durationMs by remember { mutableStateOf(0L) }
    /** 页面交互态（显隐之外的瞬时反馈）——见 [MediaUiState] */
    val ui = remember { MediaUiState() }
    var controlsVisible by remember { mutableStateOf(true) }
    var userSpeed by remember { mutableStateOf(1f) }
    var muted by remember { mutableStateOf(false) }
    var looping by remember { mutableStateOf(false) }
    var locked by remember { mutableStateOf(false) }
    var resizeMode by remember { mutableStateOf(AspectRatioFrameLayout.RESIZE_MODE_FIT) }
    var menuOpen by remember { mutableStateOf(false) }
    /** 应用内亮度（1 = 原始，越小越暗）。**不改系统/窗口亮度**，只叠一层黑色遮罩。 */
    var appBrightness by remember { mutableStateOf(1f) }
    var playlist by remember { mutableStateOf<List<com.u707t.panelfm.core.vfs.FileMetadata>>(emptyList()) }
    var playlistIndex by remember { mutableStateOf(-1) }
    /** 按文件本来的顺序（关闭随机时恢复它） */
    var orderedPlaylist by remember { mutableStateOf<List<com.u707t.panelfm.core.vfs.FileMetadata>>(emptyList()) }
    /** 随机播放开关（照 IRIS：打开即重新洗牌，关闭恢复原顺序） */
    var shuffle by remember { mutableStateOf(false) }
    /** 已缓冲到的位置（进度条第二层） */
    var bufferedMs by remember { mutableStateOf(0L) }
    /** 播放列表面板（右侧滑出；底栏最右按钮开关） */
    var showPlaylist by remember { mutableStateOf(false) }
    val playbackIntent = remember { MediaPlaybackIntent() }
    var switchJob by remember { mutableStateOf<Job?>(null) }
    var requestedUri by remember { mutableStateOf<VfsUri?>(null) }
    var loadedUri by remember { mutableStateOf<VfsUri?>(null) }
    /** 最近一次播放失败的曲目（错误区「重试 / 外部打开」作用对象，而不是打开页面时的入参） */
    var failedUri by remember { mutableStateOf<VfsUri?>(null) }

    /**
     * 控制层（顶栏 / 底部控制条）实测高度（px）。
     * 手势层据此避让：触点落在控制层内就**完全不参与**播放器手势，
     * 否则「横向滑动调进度」会和进度条的拖动抢事件（表现就是进度条拖不动）。
     */
    var topBarHeightPx by remember { mutableStateOf(0) }
    var bottomBarHeightPx by remember { mutableStateOf(0) }

    /**
     * 当前正在播放的条目（切歌后要跟着变）。
     *
     * 旧实现直接用**入参** `uri` / `title` 算标题与类型 —— 播放列表在页内切换（点「下一集」）
     * 时入参不会变，于是标题一直停在第一首的文件名、音频/视频判断也跟着错。
     */
    val currentItem = playlist.getOrNull(playlistIndex)
    val displayTitle = currentItem?.name ?: title
    val isAudioOnly = MimeTypes.kindOf(
        (currentItem?.name ?: uri.name).substringAfterLast('.', ""),
    ) == MimeTypes.Kind.AUDIO

    /** 构造可播放的 MediaItem（本地走 file://，其余走 panelfm://） */
    fun itemFor(vfsUri: VfsUri): MediaItem = mediaItemFor(vfsUri, localPathOf(container, vfsUri))

    /**
     * 「播完自动接下一集」的回调槽。
     *
     * 必须是可变槽而不是直接捕获 `playAt`：`Player.Listener` 在 `DisposableEffect(player)`
     * 里只注册一次，直接捕获会把首次组合时的 playlist / playlistIndex 冻在监听器里 ——
     * 切过歌之后自动续播会跳回第一集。真实实现见 [playAt] 之后。
     */
    val onEnded = remember { mutableStateOf<(() -> Unit)?>(null) }

    // 播放期间屏幕常亮；退出释放播放器；亮度改动退出时恢复
    val liveNowPlayingUri by rememberUpdatedState(currentItem?.uri ?: uri)
    DisposableEffect(player) {
        val win = activity?.window
        win?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val listener = object : Player.Listener {
            override fun onPlayerError(e: PlaybackException) {
                // 面向用户的文案：Media3 的原始 message 是英文技术细节（如
                // "Source error"），按 errorCode 给出可执行的下一步（与项目里
                // 「错误文案可执行化」的约定一致）
                failedUri = loadedUri ?: liveNowPlayingUri
                error = describePlaybackError(e)
            }

            // U16：状态级变化改用监听器（旧实现 250ms 无条件轮询一切 → 4Hz 重组）
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
                if (playing) stalled = false
                positionMs = player.currentPosition.coerceAtLeast(0)
                bufferedMs = player.bufferedPosition.coerceAtLeast(0)
            }

            // 「播放意图」必须单独订阅：缓冲中 / 被抑制时 isPlaying 恒为 false，
            // 少了这一条，播放键与续播逻辑就永远看不到用户其实已经按下了播放。
            override fun onPlayWhenReadyChanged(playWhenReadyValue: Boolean, reason: Int) {
                playWhenReady = playWhenReadyValue
            }

            // 音频焦点被别的 App 抢走 / 输出设备不可用时，ExoPlayer 会「保持 playWhenReady
            // 但不推进」。旧实现完全没订阅它 → 用户只看到「点了播放没反应」，没有任何线索。
            override fun onPlaybackSuppressionReasonChanged(suppressionReasonValue: Int) {
                suppressionReason = suppressionReasonValue
            }

            override fun onPlaybackStateChanged(state: Int) {
                playbackState = state
                val d = player.duration
                durationMs = if (d in 1..(24L * 3600 * 1000)) d else 0
                bufferedMs = player.bufferedPosition.coerceAtLeast(0)
                // 复审 F19：READY / ENDED 等状态级变化时也刷新一次位置 ——
                // 只靠「播放中 500ms 轮询」的话，暂停拖动 / 播完时进度条会落后半拍
                positionMs = player.currentPosition.coerceAtLeast(0)
                // 播完自动接下一集（播放列表存在且未开「单曲循环」时）。
                // 旧实现只有手动点「下一集」：一集放完就停在最后一帧，用户以为卡死。
                // 回调经 mutableStateOf 间接持有：监听器只注册一次，不能直接捕获
                // playAt / playlist（否则切过歌后自动续播会跳回第一集）。
                if (state == Player.STATE_ENDED && !looping) onEnded.value?.invoke()
            }
        }
        player.addListener(listener)
        onDispose {
            win?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            // 亮度不再写窗口（旧实现会改 window.attributes.screenBrightness，
            // 用户观感是「改了手机亮度」且退出后若没恢复就残留）。现在纯应用内遮罩，
            // 无需恢复：离开本页即自然消失。
            runCatching { player.removeListener(listener) }
            runCatching { player.stop() }
            runCatching { player.release() }
        }
    }

    // 位置/缓冲轮询：只要**还有播放意图**（或仍在装载）就刷新，500ms 一次。
    //
    // 旧实现用的是 `if (!isPlaying) return`：缓冲中（还没出第一帧）与被音频焦点抑制时
    // `isPlaying` 都是 false → 进度条 + 缓冲条一起冻住，看着就是「卡死」。
    // 判定收在 [MediaPlaybackPolicy.shouldRefreshProgress]（纯函数、有回归）。
    // 后台（Activity 不可见）仍然跳过：开了「自动后台播放」后可能后台响上一小时，
    // 界面一个像素都看不见，每秒两次 setState + 重组纯属白烧电。
    LaunchedEffect(player, isPlaying, playWhenReady, playbackState) {
        if (!MediaPlaybackPolicy.shouldRefreshProgress(playWhenReady, playbackState, isPlaying)) {
            return@LaunchedEffect
        }
        while (true) {
            if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                positionMs = player.currentPosition.coerceAtLeast(0)
                bufferedMs = player.bufferedPosition.coerceAtLeast(0)
            }
            delay(500)
        }
    }

    // 卡死看门狗（判据 / 自救动作见 MediaWatchdog.kt 与 MediaPlaybackPolicy.watchdogAction）
    MediaStallWatchdog(
        player = player,
        onStalledChange = { stalled = it },
        onRetryCountChange = { stallRetryCount = it },
    )

    /**
     * 「缓冲中」提示的防抖：起播 / seek 的缓冲常常只有 200ms，
     * 立刻弹提示会每次切歌都闪一下。超过 700ms 还没出帧才算「真的在等」。
     */
    var bufferingHint by remember { mutableStateOf(false) }
    LaunchedEffect(playWhenReady, isPlaying, playbackState) {
        bufferingHint = false
        if (playWhenReady && !isPlaying && playbackState == Player.STATE_BUFFERING) {
            delay(700)
            bufferingHint = true
        }
    }

    // ------------------------------------------------------------------ 播放控制
    /** 执行 [MediaPlaybackPolicy.TogglePlan]（播放键 / 卡死恢复共用） */
    fun applyPlan(plan: MediaPlaybackPolicy.TogglePlan) {
        runCatching {
            if (plan.reacquireFocus) {
                // 焦点由我们自己管：撤掉旧请求再申请一次（直接 request 同一对象系统不会再回调）。
                // 播放器本身**不做任何 pause/play** —— 播放意图本来就是 true，动它只会打断装载。
                audioFocus.request()
                player.play()
            } else if (plan.play) {
                if (plan.prepareFirst) player.prepare()
                if (plan.restartFromStart) player.seekTo(0)
                plan.reseekToMs?.let { player.seekTo(it) }
                player.play()
            } else {
                player.pause()
            }
        }.onFailure { error = describePlaybackError(it) }
        // 播放键按下 = 用户明确要求播放，看门狗重新计时
        if (plan.play) {
            stalled = false
            stallRetryCount = 0
        }
    }

    /**
     * 播放键的唯一实现（底栏 / 双击画面 / 错误面板都走这里）。
     *
     * 旧实现是 `if (player.isPlaying) pause() else play()` ——
     * 缓冲中时 `isPlaying == false`，`play()` 又是空操作，
     * 于是按钮「点不动」，而这正是用户报的「视频无法播放」。
     * 现在的判定见 [MediaPlaybackPolicy.planToggle]（有回归）。
     */
    fun togglePlay() {
        val plan = MediaPlaybackPolicy.planToggle(
            playWhenReady = runCatching { player.playWhenReady }.getOrDefault(false),
            playbackState = runCatching { player.playbackState }.getOrDefault(Player.STATE_IDLE),
            suppressionReason = runCatching { player.playbackSuppressionReason }
                .getOrDefault(Player.PLAYBACK_SUPPRESSION_REASON_NONE),
            isPlaying = runCatching { player.isPlaying }.getOrDefault(false),
            currentPositionMs = runCatching { player.currentPosition }.getOrDefault(0L),
        )
        applyPlan(plan)
    }

    /** 卡死恢复：**原地重新发起一次装载**（不是播放键的取反，见 [MediaPlaybackPolicy.planStallRecovery]） */
    fun recoverFromStall() {
        val position = runCatching { player.currentPosition }.getOrDefault(0L)
        applyPlan(MediaPlaybackPolicy.planStallRecovery(position))
        stalled = false
        stallRetryCount = 0
    }

    LaunchedEffect(ui.speedBoost, userSpeed) { player.setPlaybackSpeed(if (ui.speedBoost) 2f else userSpeed) }
    /**
     * 音量 = f(音频焦点, 用户静音)。
     *
     * **焦点只改音量，永远不改播放**：拿不到焦点就静音出画面（见 [MediaAudioFocus]）。
     * 旧实现是 `player.volume = if (muted) 0f else 1f` —— 焦点状态完全不参与，
     * 于是「被别的应用占着焦点」时 ExoPlayer 索性整段不播。
     */
    LaunchedEffect(focusState, muted) {
        player.volume = MediaPlaybackPolicy.volumeForFocus(focusState, muted)
    }
    /** 有播放意图 → 申请焦点；暂停 → 还给系统（下一轮 play 走「撤旧 + 新申请」） */
    LaunchedEffect(playWhenReady) {
        if (playWhenReady) audioFocus.request() else audioFocus.abandon()
    }
    DisposableEffect(audioFocus) { onDispose { audioFocus.abandon() } }
    LaunchedEffect(looping) { player.repeatMode = if (looping) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF }

    // ------------------------------------------------------------------ 控制层显隐
    // 照 IRIS：显隐由明确的 show/hide 驱动，并用**令牌**让自动隐藏在每次唤出时重新计时。
    var controlsToken by remember { mutableStateOf(0) }

    fun showControls() {
        controlsVisible = true
        controlsToken++
    }

    fun toggleControls() {
        controlsVisible = !controlsVisible
        if (controlsVisible) controlsToken++
    }

    // 控制栏自动隐藏（照 IRIS：唤出时重新计时；播放中、无交互、无错误才收起）
    // ⚠️ controlsToken 参与 key —— 每次「唤出」都会重置计时器。
    //    旧实现只用 controlsVisible 作 key：已经显示时再唤出不会重置，4 秒后照样消失。
    // ⚠️ error != null 时不隐藏：否则「重试 / 用其他应用打开」按钮 5 秒后就点不到了。
    // ⚠️ 进度拖动中（滑块或横滑手势）不隐藏、不落定 —— 松手后重新计时；
    //    旧实现在拖动中把 seekPreview 落定，会与后续拖动叠加成「超调」（2026-10-08 重审 §2）。
    val progressDragActive = ui.sliderDragging || ui.gestureSeeking
    LaunchedEffect(controlsVisible, controlsToken, isPlaying, menuOpen, showPlaylist, locked, error, progressDragActive) {
        if (controlsVisible && isPlaying && !menuOpen && !showPlaylist && !locked && error == null && !progressDragActive) {
            delay(5000)
            controlsVisible = false
        }
        if (locked) controlsVisible = false
    }

    LaunchedEffect(ui.hud) {
        if (ui.hud != null) {
            delay(1200)
            ui.hud = null
        }
    }
    LaunchedEffect(ui.volumeRatio) {
        if (ui.volumeRatio != null) {
            delay(900)
            ui.volumeRatio = null
        }
    }
    LaunchedEffect(ui.brightnessRatio) {
        if (ui.brightnessRatio != null) {
            delay(900)
            ui.brightnessRatio = null
        }
    }

    /** 切换随机播放：开 → 重新洗牌（当前曲目置顶）；关 → 恢复文件本来顺序。两者都把当前曲目保持在这首 */
    fun toggleShuffle() {
        val current = playlist.getOrNull(playlistIndex)?.uri?.toString()
        val plan = planShuffleToggle(
            isShuffled = shuffle,
            playlist = playlist,
            ordered = orderedPlaylist,
            currentKey = current,
        )
        shuffle = plan.shuffleOn
        playlist = plan.playlist
        playlistIndex = playlist.indexOfFirst { it.uri.toString() == current }
        ui.hud = if (shuffle) "随机播放：开" else "随机播放：关"
    }

    // ------------------------------------------------------------------ 播放切换（意图令牌 + 失败回滚）
    /**
     * 起播：**只在页面可见时**把 `playWhenReady` 置 true。
     *
     * 打开的一瞬间按 Home / 熄屏时，`preflightMedia` 可能到页面 STOPPED 之后才返回；
     * 那时起播会在后台出声，而且音频焦点请求在后台大概率被拒（拿不到焦点 → 静音）。
     * 挂起到 ON_START 再补上（见 lifecycle 观察者里的 `resumeWhenStarted`）。
     */
    fun armPlayback() {
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            player.playWhenReady = true
        } else {
            resumeWhenStarted = true
        }
    }

    /** Preflight may suspend; every player mutation is behind the latest intent check. */
    suspend fun startPlayback(vfsUri: VfsUri, token: Long): String? = playbackIntent.prepare(
        token = token,
        preflight = { preflightMedia(container, vfsUri) },
        applyToPlayer = {
            runCatching {
                player.setMediaItem(itemFor(vfsUri))
                loadedUri = vfsUri
                player.prepare()
                armPlayback()
            }.exceptionOrNull()?.let(::describePlaybackError)
        },
    )

    fun play(vfsUri: VfsUri, index: Int?) {
        val token = playbackIntent.next()
        switchJob?.cancel()
        requestedUri = vfsUri
        if (index != null) playlistIndex = index
        error = null
        controlsVisible = true
        switchJob = scope.launch {
            val err = startPlayback(vfsUri, token)
            if (!playbackIntent.isCurrent(token)) return@launch
            requestedUri = null
            // 不回滚到刚被另一请求乐观选中的下标，按实际已设置的媒体重新定位。
            playlistIndex = playlist.indexOfFirst { it.uri == (loadedUri ?: uri) }
            if (err != null) {
                failedUri = vfsUri
                error = err
            } else {
                failedUri = null
            }
        }
    }

    fun playAt(index: Int) {
        val item = playlist.getOrNull(index) ?: return
        play(item.uri, index)
    }

    /**
     * 播完自动接下一集：每次组合刷新回调槽，槽里读的是**当前**的 playlist / playlistIndex。
     * 列表末尾就停在最后一帧（不循环，符合「播放列表」语义）。
     */
    onEnded.value = {
        // 旧曲目在手动切歌预检期间结束，不抢走这次手动意图。
        if (requestedUri == null) nextTrackAfterEnded(playlist.size, playlistIndex, looping)?.let { playAt(it) }
    }


    /** 错误区「重试」：重试**失败的那首**（旧实现恒定重试打开页面时的第一首） */
    fun retryPlayback() {
        val target = failedUri ?: uri
        val idx = playlist.indexOfFirst { it.uri.toString() == target.toString() }
        play(target, if (idx >= 0) idx else null)
    }

    /** 交给系统「查看」应用打开（仅本地文件） */
    fun openExternally(vfsUri: VfsUri) {
        runCatching {
            val path = container.localVfs.absolutePath(vfsUri)
            val targetIsAudio = MimeTypes.kindOf(vfsUri.name.substringAfterLast('.', "")) == MimeTypes.Kind.AUDIO
            val intent = android.content.Intent(android.content.Intent.ACTION_VIEW)
                .setDataAndType(
                    com.u707t.panelfm.open.fileProviderUri(context, java.io.File(path))
                        ?: throw IllegalStateException("无法生成打开链接"),
                    if (targetIsAudio) "audio/*" else "video/*",
                )
                .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val chooser = android.content.Intent.createChooser(intent, "用其他应用打开")
                .putExtra(android.content.Intent.EXTRA_EXCLUDE_COMPONENTS,
                    com.u707t.panelfm.open.selfExclusion(context))
            context.startActivity(chooser)
        }.onFailure { container.browser.showStatus("外部打开失败：${it.message ?: "没有可用应用"}") }
    }

    // 载入媒体 + 同目录播放列表
    LaunchedEffect(uri) {
        val token = playbackIntent.next()
        val pre = startPlayback(uri, token)
        if (playbackIntent.isCurrent(token)) {
            if (pre != null) {
                failedUri = uri
                error = pre
            }
            showControls()
        }
        val parent = uri.parent
        if (parent != null) {
            try {
                val media = loadSiblingMedia(container, parent)
                orderedPlaylist = media
                // 若开着随机，切换文件后仍按随机顺序播放（当前曲目置顶）
                val current = requestedUri ?: loadedUri ?: uri
                playlist = if (shuffle) shuffledFrom(media, current.toString()) else media
                playlistIndex = playlist.indexOfFirst { it.uri == current }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 目录读取失败：保持现状（播放器本身仍可用，不把失败伪装成「空目录」）
            }
        }
    }

    // ------------------------------------------------------------------ 手势层（见 MediaGestures.kt）
    val gestureHooks = MediaGestureHooks(
        player = player,
        scope = scope,
        audio = audio,
        isLocked = { locked },
        isControlsVisible = { controlsVisible },
        topBarHeightPx = { topBarHeightPx },
        bottomBarHeightPx = { bottomBarHeightPx },
        showControls = { showControls() },
        toggleControls = { toggleControls() },
        togglePlay = { togglePlay() },
        setSpeedBoost = { ui.speedBoost = it },
        setHud = { ui.hud = it },
        setSeekPreview = { ui.seekPreview = it },
        setPositionMs = { positionMs = it },
        setVolumeRatio = { ui.volumeRatio = it },
        setBrightnessRatio = { ui.brightnessRatio = it },
        getBrightness = { appBrightness },
        setBrightness = { appBrightness = it },
        getDurationMs = { durationMs },
        setMuted = { muted = it },
        setGestureSeeking = { ui.gestureSeeking = it },
    )
    val gestureModifier = rememberMediaPlayerGestures(gestureHooks)

    /**
     * 视频面。
     *
     * `update` 每次重组都会跑（本页每 500ms 刷新位置/缓冲 → 也是重组）。
     * `PlayerView.setPlayer()` 对**同一个实例**是提前返回的（字节码已核实），
     * 所以这里直接“不同才赋”，而不是用一个只置 true 的 `playerAttached` 开关 ——
     * 后者一旦 `AndroidView` 被重建（换 Surface / 父容器重建），新 `PlayerView` 就再也
     * 拿不到播放器，**整个视频面变黑**，而 `player.isPlaying` 仍然是 true。
     */
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        // 视频面（或音频占位）
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    useController = false
                    // 缓冲指示改为**看门狗 + 底部文案**表达（见 stalled / 缓冲百分比）：
                    // Media3 自带的转圈只在 isPlaying 为 true 时出现，而卡住的场景恰恰是
                    // isPlaying 为 false —— 那时旧实现什么都不显示，看起来就是「黑屏死掉」。
                    setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS)
                    setShutterBackgroundColor(android.graphics.Color.BLACK)
                }
            },
            update = { view ->
                if (view.player !== player) view.player = player
                if (view.resizeMode != resizeMode) view.resizeMode = resizeMode
            },
            onRelease = { view -> view.player = null },
            modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.displayCutout),
        )
        if (isAudioOnly) {
            Column(
                Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                MtVectorIcon(
                    icon = MtIcon.AUDIO,
                    size = 72.dp,
                    tint = Color.White.copy(alpha = 0.85f),
                )
                Text(
                    displayTitle,
                    color = Color.White.copy(alpha = 0.9f),
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 12.dp, start = 32.dp, end = 32.dp),
                )
            }
        }

        // 手势层（覆盖整屏；按钮在它之上优先接收事件）
        Box(Modifier.fillMaxSize().then(gestureModifier))

        // 应用内亮度遮罩：叠在画面上、控件之下。
        // 无 pointerInput 的 Box 不参与事件消费 → 不会挡住下面的手势层。
        if (appBrightness < 0.999f) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = (1f - appBrightness) * 0.85f)),
            )
        }

        // ---- 缓冲 / 卡死 / 播放抑制的状态条（旧实现这三种状态完全没有任何提示）
        //
        // 位置放在**进度条正上方**：用户判断"在加载还是卡死"看的就是那一行，
        // 也避开了顶部三个瞬时提示（HUD / 倍速动效 / 顶栏）。
        // 底栏展开时按实测高度抬起来（`bottomBarHeightPx` 由 onGloballyPositioned 写入），
        // 收起时不占位。
        val bottomBarDp = if (controlsVisible && !locked) {
            with(androidx.compose.ui.platform.LocalDensity.current) { bottomBarHeightPx.toDp() }
        } else {
            0.dp
        }
        MediaStatusBanner(
            message = MediaPlaybackPolicy.describeSuppression(suppressionReason)
                ?: when {
                    stalled -> MediaPlaybackPolicy.describeStall(
                        playbackState = playbackState,
                        suppressionReason = suppressionReason,
                        retries = stallRetryCount,
                        aheadPercent = MediaPlaybackPolicy.aheadPercent(positionMs, bufferedMs, durationMs),
                        playWhenReady = playWhenReady,
                        isPlaying = isPlaying,
                        focus = focusState,
                    )
                    bufferingHint ->
                        "缓冲中…" + (
                            MediaPlaybackPolicy.aheadPercent(positionMs, bufferedMs, durationMs)
                                ?.let { "（剩余可播 $it%）" } ?: ""
                            )
                    // 静音播放是刻意取舍，但用户不知道就会当成「没声音」的 bug
                    else -> MediaPlaybackPolicy.describeFocusAudio(focusState, muted)
                },
            actionLabel = if (stalled || suppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE) "继续播放" else null,
            onAction = { if (stalled) recoverFromStall() else togglePlay() },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = bottomBarDp + 8.dp),
        )

        // ---- 顶部：v2.9.1 悬浮工具栏保留，只继续使用新的矢量图标。
        if (controlsVisible && !locked) {
            MediaTopBar(
                title = displayTitle,
                onBack = onBack,
                menuOpen = menuOpen,
                onMenuOpenChange = { menuOpen = it },
                userSpeed = userSpeed,
                onSpeedChange = { userSpeed = it },
                looping = looping,
                onToggleLoop = { looping = !looping },
                resizeMode = resizeMode,
                onResizeModeChange = { resizeMode = it },
                muted = muted,
                onToggleMute = { muted = !muted },
                // 底栏改 5 键后播放列表面板从 ⋮ 菜单进入（列表非空才可点）
                onOpenPlaylist = { showPlaylist = true },
                canOpenPlaylist = playlist.isNotEmpty(),
                modifier = Modifier.onGloballyPositioned { topBarHeightPx = it.size.height },
            )
        }

        // ---- 左侧小圆钮：锁定（锁定时常驻，其余控件隐藏）
        if (controlsVisible || locked) {
            Box(
                Modifier
                    .align(Alignment.CenterStart)
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                    .padding(start = 14.dp)
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = if (locked) 0.22f else 0.12f))
                    .clickable {
                        locked = !locked
                        if (!locked) controlsVisible = true
                    },
                contentAlignment = Alignment.Center,
            ) {
                Canvas(Modifier.size(20.dp)) { drawLockGlyph(locked) }
            }
        }

        // ---- 右侧小圆钮：静音（未锁定且控制栏可见）
        if (controlsVisible && !locked) {
            Box(
                Modifier
                    .align(Alignment.CenterEnd)
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                    .padding(end = 14.dp)
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.12f))
                    .clickable { muted = !muted },
                contentAlignment = Alignment.Center,
            ) {
                Canvas(Modifier.size(20.dp)) { drawSpeakerGlyph(muted) }
            }
        }

        // ---- 音量（右滑）/ 亮度（左滑）：中央悬浮胶囊（照 IRIS：图标 + 100×4dp 横条）
        ui.volumeRatio?.let { r ->
            LevelPanel(
                ratio = r,
                kind = LevelKind.VOLUME,
                modifier = Modifier.align(Alignment.Center),
            )
        }
        ui.brightnessRatio?.let { r ->
            LevelPanel(
                ratio = r,
                kind = LevelKind.BRIGHTNESS,
                modifier = Modifier.align(Alignment.Center),
            )
        }

        // ---- 长按倍速指示（顶部居中；唯一入口，替代旧的「HUD 2x」+「▶▶▶ 2.0X」双提示）
        SpeedBoostIndicator(
            active = ui.speedBoost,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 96.dp),
        )

        // ---- HUD 提示
        ui.hud?.let {
            Box(
                Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 60.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color.Black.copy(alpha = 0.55f))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Text(it, color = Color.White, style = MaterialTheme.typography.labelLarge)
            }
        }
        if (locked) {
            // 锁定时单击提示
            LaunchedEffect(locked) { ui.hud = "已锁定，点左侧锁按钮解锁" }
        }

        // ---- 迷你进度浮层（控制层收起时；见 MediaChrome.kt）
        if (!controlsVisible && !locked && durationMs > 0 && ui.hud != null) {
            MediaMiniProgress(
                title = displayTitle,
                positionMs = positionMs,
                seekPreview = ui.seekPreview,
                durationMs = durationMs,
            )
        }

        // ---- 底部：进度行 + 矢量图标控制行（悬浮；见 MediaChrome.kt）
        if (controlsVisible && !locked) {
            MediaBottomBar(
                positionMs = positionMs,
                durationMs = durationMs,
                bufferedMs = bufferedMs,
                seekPreview = ui.seekPreview,
                sliderDragging = ui.sliderDragging,
                showPause = MediaPlaybackPolicy.showPauseIcon(
                    playWhenReady = playWhenReady,
                    playbackState = playbackState,
                    isPlaying = isPlaying,
                ),
                shuffle = shuffle,
                looping = looping,
                playingIndex = playlistIndex,
                playlistSize = playlist.size,
                onSeekStart = {
                    // 用 playWhenReady（意图）而不是 isPlaying（实况）：
                    // 缓冲中 isPlaying 恒为 false，旧实现会认为「本来就没在播」，
                    // 松手后不续播 —— 拖一下就再也放不动了。
                    ui.wasPlayingBeforeSeek = player.playWhenReady
                    if (ui.wasPlayingBeforeSeek) player.pause()
                    ui.sliderDragging = true
                },
                onSeek = { target ->
                    ui.seekPreview = target
                    player.seekTo(target)
                    positionMs = target
                },
                onSeekEnd = {
                    ui.seekPreview?.let {
                        player.seekTo(it)
                        positionMs = it
                    }
                    ui.seekPreview = null
                    ui.sliderDragging = false
                    if (ui.wasPlayingBeforeSeek) player.play()
                    stalled = false
                },
                onToggleShuffle = { toggleShuffle() },
                onPrev = { playAt(playlistIndex - 1) },
                onNext = { playAt(playlistIndex + 1) },
                onToggleLoop = { looping = !looping },
                onTogglePlay = { togglePlay() },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .onGloballyPositioned { bottomBarHeightPx = it.size.height },
            )
        }

        // ---- 播放列表面板（右侧滑出；见 MediaPlaylist.kt）
        if (showPlaylist && playlist.isNotEmpty()) {
            MediaPlaylistPanel(
                playlist = playlist,
                currentIndex = playlistIndex,
                onPick = { index ->
                    playAt(index)
                    showPlaylist = false
                },
                onClose = { showPlaylist = false },
            )
        }

        // ---- 播放失败面板（重试 / 外部打开；见 MediaChrome.kt）
        error?.let { msg ->
            val externalTarget = failedUri ?: uri
            MediaErrorPanel(
                message = msg,
                onRetry = { retryPlayback() },
                onOpenExternal = if (externalTarget.scheme == "local") {
                    { openExternally(externalTarget) }
                } else {
                    null
                },
            )
        }
    }
}

/**
 * 页面交互态（瞬时反馈类）：从拆分前散落的 29 个 `mutableStateOf` 中收敛出的高内聚分组
 * （2026-10-08 重审 §2）。全部字段背后都是 `mutableStateOf` → 读取即订阅，语义不变。
 */
@Stable
internal class MediaUiState {
    /** 中央 HUD 提示文本（拖动进度 / 双击 / 随机开关等） */
    var hud by mutableStateOf<String?>(null)

    /** 音量浮层（null = 不显示） */
    var volumeRatio by mutableStateOf<Float?>(null)

    /** 亮度浮层（null = 不显示） */
    var brightnessRatio by mutableStateOf<Float?>(null)

    /** 拖动 / 横滑进度的预览位置（null = 未在拖动） */
    var seekPreview by mutableStateOf<Long?>(null)

    /** 进度条（滑块）拖动中 */
    var sliderDragging by mutableStateOf(false)

    /** 滑块拖动之前是否在播放（松手据此续播） */
    var wasPlayingBeforeSeek by mutableStateOf(false)

    /** 横滑进度进行中（与控制层自动隐藏联动） */
    var gestureSeeking by mutableStateOf(false)

    /** 长按 2 倍速生效中 */
    var speedBoost by mutableStateOf(false)
}
