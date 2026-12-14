package com.u707t.panelfm.ui.preview

// ================================================================================================
// MediaScreen 拆分（2026-10-08 重审 §2）：控制层交互控件
//  - PlayerSlider：进度条（三层轨道 + 拖动/点按双检测器）
//  - MediaTopBar / MediaBottomBar：悬浮顶栏 / 底栏（参数化，无页面状态所有权）
//  - MediaMiniProgress：控制层收起时的迷你进度浮层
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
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
import androidx.compose.ui.unit.sp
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
    val total = durationMs.coerceAtLeast(1L)
    val posF = (positionMs.toFloat() / total).coerceIn(0f, 1f)
    val bufF = (bufferedMs.toFloat() / total).coerceIn(0f, 1f)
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
                        onSeek(((offset.x / widthPx).coerceIn(0f, 1f) * durationMs).toLong())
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
                            onSeek((next * durationMs).toLong())
                        }
                        if (!change.pressed) {
                            if (started) {
                                dragFraction = null
                                onSeekEnd()
                            }
                            break
                        }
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
 * 悬浮顶栏：← / 文件名 / ⋮（倍速 · 循环 · 播放列表 · 画面 · 静音）。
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
    looping: Boolean,
    onToggleLoop: () -> Unit,
    resizeMode: Int,
    onResizeModeChange: (Int) -> Unit,
    muted: Boolean,
    onToggleMute: () -> Unit,
    /** 播放列表入口（底栏已改 5 键，面板从这里打开） */
    onOpenPlaylist: () -> Unit,
    canOpenPlaylist: Boolean,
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
                        label = "倍速 ${s}x",
                        icon = MtIcon.BOLT,
                        checked = userSpeed == s,
                    ) { onSpeedChange(s); onMenuOpenChange(false) }
                }
                ClaudeMenuItem(
                    label = "循环播放",
                    icon = MtIcon.REPEAT,
                    checked = looping,
                ) { onToggleLoop(); onMenuOpenChange(false) }
                ClaudeMenuItem(
                    label = "播放列表",
                    icon = MtIcon.MENU,
                    enabled = canOpenPlaylist,
                ) { onOpenPlaylist(); onMenuOpenChange(false) }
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
                ClaudeMenuItem(
                    label = "静音",
                    icon = MtIcon.AUDIO,
                    checked = muted,
                ) { onToggleMute(); onMenuOpenChange(false) }
            }
        }
    }
}

/**
 * 悬浮底栏：进度行（当前时间 — 进度条 — 总时长）+ 5 键控制行。
 *
 * 控制行为「随机播放 / 上一个 / 播放暂停（居中）/ 下一个 / 顺序播放」。
 * 右端按钮复用现有循环开关：关闭时是顺序播放，开启时是单曲循环。
 * 10 秒 / 15 秒快进快退已从底栏去掉，只保留双击左右手势（顶栏菜单没有对应入口）。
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
    shuffle: Boolean,
    looping: Boolean,
    playingIndex: Int,
    playlistSize: Int,
    onSeekStart: () -> Unit,
    onSeek: (Long) -> Unit,
    onSeekEnd: () -> Unit,
    onToggleShuffle: () -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onToggleLoop: () -> Unit,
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
            Text(clock(seekPreview ?: positionMs), color = Color.White, style = MaterialTheme.typography.labelLarge)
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
            Text(clock(durationMs), color = Color.White, style = MaterialTheme.typography.labelLarge)
        }
        // 5 键 SpaceEvenly：第 3 键（播放/暂停，large）**正好落在屏幕正中**，
        // 左右各 2 键对称（随机 / 上一个 … 下一个 / 顺序），整排不拥挤。
        BoxWithConstraints(Modifier.fillMaxWidth()) {
        val smallButton = ((maxWidth - 54.dp) / 5).coerceIn(44.dp, 48.dp)
        Row(
            Modifier
                .fillMaxWidth()
                .padding(top = 2.dp, bottom = 8.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                label = if (shuffle) "随机播放：开" else "随机播放：关",
                buttonSize = smallButton,
                // 打开态高亮（IRIS：未开启时颜色降到 60%）
                enabled = playlistSize > 0,
                onClick = onToggleShuffle,
                dim = !shuffle,
            ) {
                drawShuffleGlyph()
            }
            IconButton("上一集", buttonSize = smallButton, enabled = playingIndex > 0, onClick = onPrev) {
                drawSkipGlyph(next = false)
            }
            IconButton(if (showPause) "暂停" else "播放", large = true, onClick = onTogglePlay) {
                if (showPause) drawPauseGlyph() else drawPlayGlyph()
            }
            IconButton(
                "下一集",
                buttonSize = smallButton,
                enabled = playingIndex >= 0 && playingIndex < playlistSize - 1,
                onClick = onNext,
            ) {
                drawSkipGlyph(next = true)
            }
            // 最右：顺序播放 / 单曲循环（复用循环开关；开启循环时显示 ↻1）
            IconButton(
                if (looping) "单曲循环：开" else "单曲循环：关",
                buttonSize = smallButton,
                onClick = onToggleLoop,
                dim = !looping,
            ) {
                if (looping) drawRepeatOneGlyph() else drawPlayOrderGlyph()
            }
        }
        }
    }
}

/**
 * 迷你进度浮层（照 IRIS）：控制层收起时（例如双击进退后），
 * 仍能在不唤出整套控件的情况下看到「文件名 + 细进度条 + 时间」。
 *
 * 根节点无 pointerInput / clickable → 不参与事件消费，不挡住下层手势层。
 */
@Composable
internal fun MediaMiniProgress(
    title: String,
    positionMs: Long,
    seekPreview: Long?,
    durationMs: Long,
) {
    Box(Modifier.fillMaxSize()) {
        Text(
            title,
            color = Color.White,
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .align(Alignment.TopStart)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                .padding(start = 16.dp, top = 12.dp)
                .fillMaxWidth(0.72f),
        )
        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth(),
        ) {
            Canvas(
                Modifier
                    .fillMaxWidth()
                    .height(3.dp),
            ) {
                val f = ((seekPreview ?: positionMs).toFloat() / durationMs).coerceIn(0f, 1f)
                drawRect(Color.White.copy(alpha = 0.25f))
                drawRect(Color.White, size = Size(size.width * f, size.height))
            }
            Text(
                "${clock(seekPreview ?: positionMs)} / ${clock(durationMs)}",
                color = Color.White,
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.padding(start = 16.dp, top = 6.dp, bottom = 4.dp),
            )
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
                "2.0X",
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
