package com.u707t.panelfm.ui.preview

// ================================================================================================
// MediaScreen 拆分（2026-10-08 重审 §2）：控制层交互控件
//  - PlayerSlider：进度条（三层轨道 + 拖动/点按双检测器）
//  - MediaTopBar / MediaBottomBar：悬浮顶栏 / 底栏（参数化，无页面状态所有权）
//  - MediaSeekPreview：横滑时的底部时间预览
//  - SpeedBoostIndicator：长按 2 倍速指示（顶部居中；弹簧入场 + 三箭头流光动效）
//  - MediaErrorPanel：播放失败面板（重试 / 外部打开）
// ================================================================================================

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import com.u707t.panelfm.core.ui.MtIcon
import com.u707t.panelfm.core.ui.MtIconButton
import com.u707t.panelfm.core.ui.MtSpec
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import com.u707t.panelfm.core.ui.ClaudeDropdownMenu
import com.u707t.panelfm.core.ui.ClaudeMenuItem

/**
 * 播放进度条（照 IRIS）。
 *
 * 视觉：4dp 圆角轨道 + **三层**——未播（暗）/ **已缓冲**（中）/ 已播（亮），6dp 圆拇指；
 * 交互：按下即暂停并进入拖动态、拖动实时 seek、松手按拖动前的状态续播；
 * 触摸热区 28dp（视觉只有 4dp，太细会拖不住）。
 */
@Composable
internal fun PlayerSlider(
    positionMs: Long,
    durationMs: Long,
    bufferedMs: Long,
    dragging: Boolean,
    onSeekStart: () -> Unit,
    onSeek: (Long) -> Unit,
    onSeekEnd: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var widthPx by remember { mutableStateOf(0f) }
    // 比例换算统一走 MediaTimeline（纯函数、有单测）：轨道 / 点按 / 拖动 / 横滑预览
    // 用的是同一套 0..1 口径，手指位置与画面不会各算各的。
    val posF = timelineFraction(positionMs, durationMs)
    val bufF = timelineFraction(bufferedMs, durationMs)
    var dragFraction by remember { mutableStateOf<Float?>(null) }

    Box(
        modifier
            .height(28.dp)
            .onGloballyPositioned { widthPx = it.size.width.toFloat() }
            // 点按轨道 = 直接跳转（照 IRIS 的 Slider 行为）。
            // 必须走「开始 → seek → 结束」三步：只调 onSeek 会把 seekPreview 留在那里
            // 没人清理，时间显示就冻在点击值上。
            .pointerInput(durationMs) {
                detectTapGestures { offset ->
                    if (durationMs > 0 && widthPx > 0f) {
                        onSeekStart()
                        onSeek(timelineTarget(offset.x / widthPx, durationMs))
                        onSeekEnd()
                    }
                }
            }
            // 拖动 = 暂停 → 实时 seek → 松手续播
            //
            // ⚠️ 这里**不能**用 detectDragGestures：上面的 detectTapGestures 会
            //    `down.consume()`，而 detectDragGestures 的 awaitFirstDown 默认要求
            //    「未被消费」→ 拖动永远起不来（用户观感就是「进度条不跟手」）。
            //    改为：显式允许已消费的 down + 用**手指绝对位置**换算比例
            //    （绝对位置比累加 delta 更准，拇指始终在手指正下方）。
            .pointerInput(durationMs) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (durationMs <= 0 || widthPx <= 0f) return@awaitEachGesture
                    var started = false
                    // 松手落定只做一次：正常路径与 finally 共用这个标记（取消时也只会落定一次）
                    var settled = false
                    /** 落定：清拖动比例 + 通知页面（页面侧负责 seek 落点、续播与状态复位） */
                    fun settle() {
                        if (settled) return
                        settled = true
                        dragFraction = null
                        onSeekEnd()
                    }
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!started) {
                                if (abs(change.position.x - down.position.x) > viewConfiguration.touchSlop) {
                                    // 越过 touch slop 才进入拖动态（否则会把点按吃掉）
                                    started = true
                                    dragFraction = (down.position.x / widthPx).coerceIn(0f, 1f)
                                    onSeekStart()
                                } else if (!change.pressed) {
                                    break   // 没有位移 = 点按，交给上面的 tap 检测器
                                }
                            }
                            if (started) {
                                change.consume()
                                val next = (change.position.x / widthPx).coerceIn(0f, 1f)
                                dragFraction = next
                                onSeek(timelineTarget(next, durationMs))
                            }
                            if (!change.pressed) {
                                if (started) settle()
                                break
                            }
                        }
                    } finally {
                        // 手势被取消（`pointerInput(durationMs)` 换 key、节点被移除、协程取消）时
                        // 也必须落定：否则 sliderDragging / seekPreview 留在 true，
                        // 控制层永不自动隐藏、播放器还停在 onSeekStart 的 pause 上。
                        // 与 MediaGestures.kt 的横滑手势同一套写法（finally 里复位）。
                        if (started) settle()
                    }
                }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val trackTop = (h - 4.dp.toPx()) / 2f
            val trackH = 4.dp.toPx()
            val radius = androidx.compose.ui.geometry.CornerRadius(trackH / 2f)
            val shown = dragFraction ?: posF

            // 1) 未播
            drawRoundRect(
                color = Color.White.copy(alpha = 0.27f),
                topLeft = Offset(0f, trackTop),
                size = Size(w, trackH),
                cornerRadius = radius,
            )
            // 2) 已缓冲
            drawRoundRect(
                color = Color.White.copy(alpha = 0.47f),
                topLeft = Offset(0f, trackTop),
                size = Size(w * bufF.coerceAtLeast(shown), trackH),
                cornerRadius = radius,
            )
            // 3) 已播
            drawRoundRect(
                color = Color.White.copy(alpha = 0.87f),
                topLeft = Offset(0f, trackTop),
                size = Size(w * shown, trackH),
                cornerRadius = radius,
            )
            // 拇指（拖动时更大）
            drawCircle(
                color = Color.White,
                radius = if (dragging) 8.dp.toPx() / 2f * 1.6f else 6.dp.toPx() / 2f * 1.6f,
                center = Offset(w * shown, h / 2f),
            )
        }
    }
}

/**
 * 悬浮顶栏：返回、文件名、倍速与画面比例菜单。
 *
 * 菜单开合状态由页面持有（[menuOpen] 参与「控制层自动隐藏」判定——菜单打开时不许收起），
 * 不能内化在本组件里；其余参数都是「当前值 + 变更回调」。
 */
@Composable
internal fun MediaTopBar(
    title: String,
    onBack: () -> Unit,
    menuOpen: Boolean,
    onMenuOpenChange: (Boolean) -> Unit,
    userSpeed: Float,
    onSpeedChange: (Float) -> Unit,
    resizeMode: Int,
    onResizeModeChange: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .padding(horizontal = 8.dp, vertical = 6.dp)
            .then(modifier),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MtIconButton(
            icon = MtIcon.BACK,
            contentDescription = "返回",
            iconSize = 24.dp,
            tint = Color.White,
            onClick = { onBack() },
        )
        Text(
            title,
            color = Color.White,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .padding(start = 12.dp, end = 4.dp),
        )
        Box {
            MtIconButton(
                icon = MtIcon.MORE,
                contentDescription = "更多",
                iconSize = 24.dp,
                tint = Color.White,
                onClick = { onMenuOpenChange(true) },
            )
            ClaudeDropdownMenu(expanded = menuOpen, onDismissRequest = { onMenuOpenChange(false) }) {
                listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f).forEach { s ->
                    ClaudeMenuItem(
                        // speedLabel：与顶栏倍速、长按 2 倍速指示统一成「1×」写法（去掉多余的 .0）
                        label = "倍速 ${speedLabel(s)}",
                        icon = MtIcon.BOLT,
                        checked = userSpeed == s,
                    ) { onSpeedChange(s); onMenuOpenChange(false) }
                }
                listOf(
                    "适应" to AspectRatioFrameLayout.RESIZE_MODE_FIT,
                    "拉伸" to AspectRatioFrameLayout.RESIZE_MODE_FILL,
                    "裁剪" to AspectRatioFrameLayout.RESIZE_MODE_ZOOM,
                ).forEach { (label, m) ->
                    ClaudeMenuItem(
                        label = "画面：$label",
                        icon = MtIcon.IMAGE,
                        checked = resizeMode == m,
                    ) { onResizeModeChange(m); onMenuOpenChange(false) }
                }
            }
        }
    }
}

/**
 * 悬浮底栏：进度行（当前时间 — 进度条 — 总时长）+ 5 键控制行。
 *
 * 左侧模式键互斥切换，右侧播放列表，中间三个键直接操作当前队列。
 *
 * 进度拖动的三个回调由页面侧与「拖动前是否在播放」联动实现（本组件只负责转发）。
 */
@Composable
internal fun MediaBottomBar(
    positionMs: Long,
    durationMs: Long,
    bufferedMs: Long,
    seekPreview: Long?,
    sliderDragging: Boolean,
    /** 播放键显示态：由 [MediaPlaybackPolicy.showPauseIcon] 从「播放意图」推导，不能用 isPlaying */
    showPause: Boolean,
    mode: PlaybackMode,
    canPrev: Boolean,
    canNext: Boolean,
    playlistSize: Int,
    onSeekStart: () -> Unit,
    onSeek: (Long) -> Unit,
    onSeekEnd: () -> Unit,
    onChangeMode: () -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onOpenPlaylist: () -> Unit,
    onTogglePlay: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
            .padding(horizontal = 14.dp, vertical = 4.dp)
            .then(modifier),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // 时间列走 elapsedLabel：补零宽度只看总时长 → 播到 9:59 → 10:00 不会多出一位，
            // 进度条两端不会被文字挤动（旧实现直接把 clock() 塞进 Text）。
            // 再加等宽数字（tnum）：字符数一致但比例字体的「1」比「8」窄，光靠补零挡不住
            // 数字本身宽度变化带来的轻微抖动（OEM 字体尤其明显）。
            val timeStyle = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum")
            val shownMs = seekPreview ?: positionMs
            Text(
                elapsedLabel(shownMs, durationMs),
                color = Color.White,
                style = timeStyle,
                maxLines = 1,
            )
            // 进度条照 IRIS：4dp 圆角轨道 + 三层（未播 / **已缓冲** / 已播）+ 6dp 圆拇指。
            // 拖动期间暂停播放（IRIS 同款做法），松手后按拖动前的播放状态决定是否续播。
            PlayerSlider(
                positionMs = seekPreview ?: positionMs,
                durationMs = durationMs,
                bufferedMs = bufferedMs,
                dragging = sliderDragging,
                onSeekStart = onSeekStart,
                onSeek = onSeek,
                onSeekEnd = onSeekEnd,
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 10.dp),
            )
            // 右侧总时长用同一函数（入参即总长）→ 两列始终等宽
            Text(
                elapsedLabel(durationMs, durationMs),
                color = Color.White,
                style = timeStyle,
                maxLines = 1,
            )
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val mainSize = minOf(54.dp, maxWidth / 5)
            val sideSize = minOf(48.dp, (maxWidth - mainSize) / 4)
            val accent = mediaAccent()
            Row(
                Modifier.fillMaxWidth().padding(top = 2.dp, bottom = 8.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PlayerButton(
                    label = "播放模式：${mode.label}，切换到${mode.next(playlistSize).label}",
                    glyph = mode.glyph,
                    buttonSize = sideSize,
                    onClick = onChangeMode,
                    glyphSize = 26.dp,
                    tint = if (mode == PlaybackMode.ORDERED) Color.White else accent,
                )
                PlayerButton("上一项", MediaIcons.Previous, sideSize, onPrev, enabled = canPrev)
                PlayerButton(
                    label = if (showPause) "暂停" else "播放",
                    glyph = if (showPause) MediaIcons.Pause else MediaIcons.Play,
                    buttonSize = mainSize,
                    onClick = onTogglePlay,
                    primary = true,
                )
                PlayerButton("下一项", MediaIcons.Next, sideSize, onNext, enabled = canNext)
                PlayerButton(
                    label = "播放列表",
                    glyph = MediaIcons.Playlist,
                    buttonSize = sideSize,
                    onClick = onOpenPlaylist,
                    enabled = playlistSize > 0,
                    glyphSize = 26.dp,
                )
            }
        }
    }
}

/** 横滑只显示这一处预览；不注册触摸事件，松手即消失。 */
@Composable
internal fun MediaSeekPreview(targetMs: Long, durationMs: Long, modifier: Modifier = Modifier) {
    if (durationMs <= 0L) return
    val target = targetMs.coerceIn(0L, durationMs)
    val accent = mediaAccent()
    Column(
        modifier
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
            .padding(horizontal = 16.dp, vertical = 20.dp)
            .background(Color.Black.copy(alpha = 0.72f), RoundedCornerShape(12.dp))
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(clock(target), color = Color.White, style = MaterialTheme.typography.titleMedium, maxLines = 1)
            Text("  /  ${clock(durationMs)}", color = Color.White.copy(alpha = 0.7f),
                style = MaterialTheme.typography.bodyMedium, maxLines = 1)
        }
        Spacer(Modifier.height(6.dp))
        Canvas(Modifier.width(176.dp).height(3.dp)) {
            val end = Offset(size.width, center.y)
            val start = Offset(0f, center.y)
            drawLine(Color.White.copy(alpha = 0.3f), start, end, size.height, StrokeCap.Round)
            if (target > 0) {
                drawLine(accent, start, Offset(size.width * timelineFraction(target, durationMs), center.y),
                    size.height, StrokeCap.Round)
            }
        }
    }
}

/**
 * 长按倍速指示（顶部居中）——合并此前重复的两处提示（HUD「2x」与「▶▶▶ 2.0X」静态胶囊）。
 *
 * 动效（2026-10-08 用户反馈改版）：
 *  - 入场：快速淡入 + 弹簧缩放（轻微回弹）；退场：淡出缩小 —— 出现/消失都不「跳」；
 *  - 内容：三枚箭头以正弦包络**次第点亮**（相位各错 18%），形成自左向右的「速度流光」。
 *
 * 只读 [active]，不消费触摸（挂在 Box 顶层，不影响手势层与控件点击）。
 */
@Composable
internal fun SpeedBoostIndicator(
    active: Boolean,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = active,
        enter = fadeIn(tween(durationMillis = 120)) +
            scaleIn(
                initialScale = 0.7f,
                animationSpec = spring(dampingRatio = 0.5f, stiffness = 1500f),
            ),
        exit = fadeOut(tween(durationMillis = 150)) +
            scaleOut(targetScale = 0.85f, animationSpec = tween(durationMillis = 150)),
        modifier = modifier,
    ) {
        Row(
            Modifier
                .clip(RoundedCornerShape(percent = 50))
                .background(Color.Black.copy(alpha = 0.55f))
                .padding(start = 14.dp, end = 18.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SpeedChevrons()
            Spacer(Modifier.width(9.dp))
            Text(
                // 与顶栏倍速菜单同一写法（speedLabel）：长按倍速固定 2×（MediaScreen 的
                // `if (ui.speedBoost) 2f else userSpeed`），旧实现这里硬编码 "2.0X"、菜单写 "2x"，
                // 同一个倍速在界面上有三种写法。
                speedLabel(2f),
                color = Color.White,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

/**
 * 三枚「＞」箭头的流光：正弦包络 0 → 1 → 0 铺满一个 1000ms 周期，
 * 相邻箭头错开 18% 相位 → 亮斑依次扫过（绘制走 Canvas + 圆头线帽，不依赖字体字形）。
 */
@Composable
private fun SpeedChevrons(modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "speedChevrons")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "phase",
    )
    Canvas(modifier.size(width = 30.dp, height = 16.dp)) {
        val stroke = size.height * 0.15f
        val cell = size.width / 3f
        val style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
        repeat(3) { i ->
            val u = (phase - i * 0.18f + 1f) % 1f
            val alpha = 0.28f + 0.72f * sin(PI.toFloat() * u)
            val x = cell * i + stroke / 2f
            val chevron = Path().apply {
                moveTo(x, size.height * 0.16f)
                lineTo(cell * i + cell * 0.70f, size.height / 2f)
                lineTo(x, size.height * 0.84f)
            }
            drawPath(chevron, Color.White.copy(alpha = alpha), style = style)
        }
    }
}

/**
 * 播放状态条（缓冲中 / 卡死 / 被音频焦点抑制）。
 *
 * 为什么需要：这三种状态下旧实现**屏幕上什么都不显示** —— 用户只看到黑屏，
 * 而 `BufferView` 的转圈又只在 `isPlaying == true` 时出现（恰好把这三种情况排除在外）。
 * 结果「缓冲中」和「播不动」在界面上完全无法区分，只能靠退出去重进。
 *
 * [message] 为 null 时不占位（不绘制任何东西，不参与事件消费）。
 */
@Composable
internal fun MediaStatusBanner(
    message: String?,
    actionLabel: String?,
    onAction: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (message == null) return
    Row(
        modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(Color.Black.copy(alpha = 0.62f))
            .padding(start = 14.dp, end = if (actionLabel != null) 6.dp else 14.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            message,
            color = Color.White.copy(alpha = 0.92f),
            style = MaterialTheme.typography.labelMedium,
        )
        if (actionLabel != null) {
            TextButton(onClick = onAction) {
                Text(actionLabel, color = MtSpec.AccentDark, style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

/**
 * 播放失败面板：错误文案 + 可执行出口（重试 / 交给系统应用）。
 *
 * [onOpenExternal] 为 null 时不显示「用其他应用打开」（仅本地文件提供）。
 * 根节点无 pointerInput → 不挡手势层；按钮自身可点击。
 */
@Composable
internal fun MediaErrorPanel(
    message: String,
    onRetry: () -> Unit,
    onOpenExternal: (() -> Unit)?,
) {
    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .align(Alignment.Center)
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                "播放失败",
                color = Color.White,
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                message,
                color = Color.White.copy(alpha = 0.85f),
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 6.dp),
            )
            // 可执行出口：重试 / 交给系统应用（本地文件）
            Row(
                Modifier.padding(top = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(onClick = onRetry) { Text("重试", color = Color.White) }
                if (onOpenExternal != null) {
                    TextButton(onClick = onOpenExternal) { Text("用其他应用打开", color = Color.White) }
                }
            }
        }
    }
}
