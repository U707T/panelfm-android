package com.u707t.panelfm.ui.preview

// ================================================================================================
// MediaScreen 拆分（2026-10-08 重审 §2）：控制层交互控件
//  - PlayerSlider：进度条（三层轨道 + 拖动/点按/无障碍调整）
//  - MediaTopBar / MediaBottomBar / MediaTransportRow：悬浮顶栏 / 底栏 / 中央主控制
//  - MediaMiniProgress：控制层收起时的迷你进度浮层
//  - SpeedBoostIndicator：长按 2 倍速指示（顶部居中；弹簧入场 + 三箭头流光动效）
//  - MediaErrorPanel：播放失败面板（重试 / 外部打开）
// ================================================================================================

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import com.u707t.panelfm.core.ui.MtIcon
import com.u707t.panelfm.core.ui.MtVectorIcon
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import com.u707t.panelfm.core.ui.ClaudeDropdownMenu
import com.u707t.panelfm.core.ui.ClaudeMenuDivider
import com.u707t.panelfm.core.ui.ClaudeMenuItem

private val TopShade = Brush.verticalGradient(
    0f to Color(0xAD000000), 0.62f to Color(0x52000000), 1f to Color.Transparent,
)
private val BottomShade = Brush.verticalGradient(
    0f to Color.Transparent, 0.35f to Color(0x73000000),
    0.7f to Color(0xB8000000), 1f to Color(0xD9000000),
)

/** 点按和拖动共用一个手势周期，始终按轨道上手指的绝对位置换算。 */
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
    val played = timelineFraction(positionMs, durationMs)
    val buffered = timelineFraction(bufferedMs, durationMs).coerceAtLeast(played)
    val accent = mediaAccent()
    val expansion by animateFloatAsState(if (dragging) 1f else 0f, tween(120), label = "scrub")
    Canvas(
        modifier
            .height(44.dp)
            .semantics {
                contentDescription = "播放进度"
                if (durationMs <= 0) {
                    disabled()
                } else {
                    progressBarRangeInfo = ProgressBarRangeInfo(played, 0f..1f)
                    stateDescription = "${clock(positionMs)} / ${clock(durationMs)}"
                    setProgress { fraction ->
                        onSeekStart()
                        onSeek(timelineTarget(fraction, durationMs))
                        onSeekEnd()
                        true
                    }
                }
            }
            .pointerInput(durationMs) {
                if (durationMs <= 0) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    var started = false
                    try {
                        while (true) {
                            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                            if (change.isConsumed || size.width == 0) break
                            if (!started) {
                                val delta = change.position - down.position
                                if (abs(delta.x) <= viewConfiguration.touchSlop) {
                                    if (abs(delta.y) > viewConfiguration.touchSlop) break
                                    if (change.pressed) continue
                                }
                                onSeekStart()
                                started = true
                            }
                            change.consume()
                            onSeek(timelineTarget(change.position.x / size.width, durationMs))
                            if (!change.pressed) break
                        }
                    } finally {
                        // 手势被系统取消或时长改变时也要清掉拖动态。
                        if (started) onSeekEnd()
                    }
                }
            },
    ) {
        val thickness = (4 + 2 * expansion).dp.toPx()
        fun track(fraction: Float, color: Color) {
            if (fraction > 0f) drawRoundRect(
                color = color,
                topLeft = Offset(0f, center.y - thickness / 2),
                size = Size(size.width * fraction, thickness),
                cornerRadius = CornerRadius(thickness / 2),
            )
        }
        track(1f, Color.White.copy(alpha = 0.23f))
        if (durationMs > 0) {
            track(buffered, Color.White.copy(alpha = 0.36f))
            track(played, accent)
            val thumb = Offset(size.width * played, center.y)
            drawCircle(accent.copy(alpha = 0.24f * expansion), 14.dp.toPx(), thumb)
            drawCircle(Color.White, (5 + 2 * expansion).dp.toPx(), thumb)
        }
    }
}

internal enum class MediaMenu { MORE }

/** 顶部悬浮栏：返回 / 文件名 / 音量、锁定、更多。 */
@Composable
internal fun MediaTopBar(
    title: String,
    onBack: () -> Unit,
    menu: MediaMenu?,
    onMenuChange: (MediaMenu?) -> Unit,
    muted: Boolean,
    onToggleMute: () -> Unit,
    locked: Boolean,
    onToggleLock: () -> Unit,
    userSpeed: Float,
    onSpeedChange: (Float) -> Unit,
    looping: Boolean,
    onToggleLoop: () -> Unit,
    resizeMode: Int,
    onResizeModeChange: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier
            .fillMaxWidth()
            .background(TopShade)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .padding(start = 4.dp, end = 4.dp, top = 4.dp, bottom = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MediaButton(
            glyph = MediaIcons.Back,
            label = "返回",
            iconSize = 27.dp,
            tapSize = 48.dp,
            onClick = onBack,
        )
        Text(
            title,
            color = Color.White,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .padding(start = 6.dp, end = 6.dp),
        )
        MediaButton(
            glyph = if (muted) MediaIcons.Muted else MediaIcons.Volume,
            label = if (muted) "取消静音" else "静音",
            active = muted,
            iconSize = 25.dp,
            onClick = onToggleMute,
        )
        MediaButton(
            glyph = if (locked) MediaIcons.Lock else MediaIcons.Unlocked,
            label = if (locked) "解锁控制栏" else "锁定控制栏",
            active = locked,
            iconSize = 22.dp,
            onClick = onToggleLock,
        )
        Box {
            MediaButton(
                glyph = MediaIcons.More,
                label = "更多",
                iconSize = 25.dp,
                onClick = { onMenuChange(MediaMenu.MORE) },
            )
            ClaudeDropdownMenu(expanded = menu == MediaMenu.MORE, onDismissRequest = { onMenuChange(null) }) {
                ClaudeMenuItem(
                    label = "循环播放",
                    icon = MtIcon.REPEAT,
                    checked = looping,
                ) { onToggleLoop(); onMenuChange(null) }
                ClaudeMenuItem(
                    label = "静音",
                    icon = MtIcon.AUDIO,
                    checked = muted,
                ) { onToggleMute(); onMenuChange(null) }
                ClaudeMenuDivider()
                listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f).forEach { rate ->
                    ClaudeMenuItem(
                        label = if (rate == 1f) "1× 正常速度" else speedLabel(rate),
                        checked = userSpeed == rate,
                    ) { onSpeedChange(rate); onMenuChange(null) }
                }
                ClaudeMenuDivider()
                listOf(
                    "适应" to AspectRatioFrameLayout.RESIZE_MODE_FIT,
                    "拉伸" to AspectRatioFrameLayout.RESIZE_MODE_FILL,
                    "裁剪" to AspectRatioFrameLayout.RESIZE_MODE_ZOOM,
                ).forEach { (label, m) ->
                    ClaudeMenuItem(
                        label = "画面：$label",
                        icon = MtIcon.IMAGE,
                        checked = resizeMode == m,
                    ) { onResizeModeChange(m); onMenuChange(null) }
                }
            }
        }
    }
}

/** 中央主控制：只有后退 10 秒 / 播放暂停 / 前进 15 秒，透明底，图标带投影。 */
@Composable
internal fun MediaTransportRow(
    showPause: Boolean,
    onSeekBack: () -> Unit,
    onTogglePlay: () -> Unit,
    onSeekForward: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(28.dp),
    ) {
        MediaButton(
            glyph = MediaIcons.Replay10,
            label = "后退 10 秒",
            iconSize = 40.dp,
            tapSize = 64.dp,
            onClick = onSeekBack,
        )
        MediaButton(
            glyph = if (showPause) MediaIcons.Pause else MediaIcons.Play,
            label = if (showPause) "暂停" else "播放",
            primary = true,
            iconSize = 64.dp,
            tapSize = 84.dp,
            onClick = onTogglePlay,
        )
        MediaButton(
            glyph = MediaIcons.Forward15,
            label = "前进 15 秒",
            iconSize = 40.dp,
            tapSize = 64.dp,
            onClick = onSeekForward,
        )
    }
}

/**
 * 悬浮底栏：一条细进度条 + 左右两组切换按钮。
 * 主播放控制由 [MediaTransportRow] 负责，这里只保留时间、进度与次要动作。
 */
@Composable
internal fun MediaBottomBar(
    positionMs: Long,
    durationMs: Long,
    bufferedMs: Long,
    seekPreview: Long?,
    sliderDragging: Boolean,
    shuffle: Boolean,
    repeatOne: Boolean,
    playingIndex: Int,
    playlistSize: Int,
    speedText: String,
    onSeekStart: () -> Unit,
    onSeek: (Long) -> Unit,
    onSeekEnd: () -> Unit,
    onToggleShuffle: () -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onToggleRepeat: () -> Unit,
    onTogglePlaylist: () -> Unit,
    onToggleSpeed: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val elapsed = elapsedLabel(seekPreview ?: positionMs, durationMs)
    val total = if (durationMs > 0) clock(durationMs) else "--:--"
    Column(
        modifier
            .fillMaxWidth()
            .background(BottomShade)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
            .padding(start = 12.dp, end = 12.dp, top = 18.dp, bottom = 8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                elapsed,
                color = if (seekPreview != null) mediaAccent() else Color.White.copy(alpha = 0.88f),
                style = MaterialTheme.typography.labelMedium.copy(
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = 0.sp,
                ),
                maxLines = 1,
                modifier = Modifier.widthIn(min = 42.dp, max = 68.dp),
            )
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
                    .padding(horizontal = 8.dp),
            )
            Text(
                total,
                color = Color.White.copy(alpha = 0.82f),
                style = MaterialTheme.typography.labelMedium.copy(
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = 0.sp,
                ),
                maxLines = 1,
                modifier = Modifier.widthIn(min = 42.dp, max = 68.dp),
            )
        }
        Row(
            Modifier
                .fillMaxWidth()
                .padding(top = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                MediaButton(
                    glyph = MediaIcons.Previous,
                    label = "上一项",
                    enabled = playingIndex > 0,
                    iconSize = 24.dp,
                    onClick = onPrev,
                )
                MediaButton(
                    glyph = MediaIcons.Next,
                    label = "下一项",
                    enabled = playingIndex >= 0 && playingIndex < playlistSize - 1,
                    iconSize = 24.dp,
                    onClick = onNext,
                )
                MediaButton(
                    glyph = MediaIcons.Shuffle,
                    label = if (shuffle) "关闭随机播放" else "开启随机播放",
                    enabled = playlistSize > 0,
                    active = shuffle,
                    iconSize = 24.dp,
                    onClick = onToggleShuffle,
                )
                MediaButton(
                    glyph = MediaIcons.RepeatOne,
                    label = if (repeatOne) "关闭单曲循环" else "单曲循环",
                    active = repeatOne,
                    iconSize = 24.dp,
                    onClick = onToggleRepeat,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    Modifier
                        .clip(RoundedCornerShape(percent = 50))
                        .background(Color.White.copy(alpha = 0.16f))
                        .clickable(role = Role.Button) { onToggleSpeed() }
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        speedText,
                        color = Color.White,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                MediaButton(
                    glyph = MediaIcons.Playlist,
                    label = "播放列表",
                    enabled = playlistSize > 0,
                    iconSize = 24.dp,
                    onClick = onTogglePlaylist,
                )
            }
        }
    }
}

/** 控制栏展开时的完整控制层：顶栏、中央主控制、底栏。 */
@Composable
internal fun MediaControlsOverlay(
    title: String,
    onBack: () -> Unit,
    menu: MediaMenu?,
    onMenuChange: (MediaMenu?) -> Unit,
    muted: Boolean,
    onToggleMute: () -> Unit,
    locked: Boolean,
    onToggleLock: () -> Unit,
    userSpeed: Float,
    onSpeedChange: (Float) -> Unit,
    looping: Boolean,
    onToggleLoop: () -> Unit,
    resizeMode: Int,
    onResizeModeChange: (Int) -> Unit,
    showPause: Boolean,
    positionMs: Long,
    durationMs: Long,
    bufferedMs: Long,
    seekPreview: Long?,
    sliderDragging: Boolean,
    shuffle: Boolean,
    repeatOne: Boolean,
    playingIndex: Int,
    playlistSize: Int,
    speedText: String,
    onSeekStart: () -> Unit,
    onSeek: (Long) -> Unit,
    onSeekEnd: () -> Unit,
    onToggleShuffle: () -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onSeekBack: () -> Unit,
    onSeekForward: () -> Unit,
    onTogglePlay: () -> Unit,
    onToggleRepeat: () -> Unit,
    onTogglePlaylist: () -> Unit,
    onToggleSpeed: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier.fillMaxSize()) {
        MediaTopBar(
            title = title,
            onBack = onBack,
            menu = menu,
            onMenuChange = onMenuChange,
            muted = muted,
            onToggleMute = onToggleMute,
            locked = locked,
            onToggleLock = onToggleLock,
            userSpeed = userSpeed,
            onSpeedChange = onSpeedChange,
            looping = looping,
            onToggleLoop = onToggleLoop,
            resizeMode = resizeMode,
            onResizeModeChange = onResizeModeChange,
            modifier = Modifier.align(Alignment.TopCenter),
        )
        MediaTransportRow(
            showPause = showPause,
            onSeekBack = onSeekBack,
            onTogglePlay = onTogglePlay,
            onSeekForward = onSeekForward,
            modifier = Modifier.align(Alignment.Center),
        )
        MediaBottomBar(
            positionMs = positionMs,
            durationMs = durationMs,
            bufferedMs = bufferedMs,
            seekPreview = seekPreview,
            sliderDragging = sliderDragging,
            shuffle = shuffle,
            repeatOne = repeatOne,
            playingIndex = playingIndex,
            playlistSize = playlistSize,
            speedText = speedText,
            onSeekStart = onSeekStart,
            onSeek = onSeek,
            onSeekEnd = onSeekEnd,
            onToggleShuffle = onToggleShuffle,
            onPrev = onPrev,
            onNext = onNext,
            onToggleRepeat = onToggleRepeat,
            onTogglePlaylist = onTogglePlaylist,
            onToggleSpeed = onToggleSpeed,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}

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
                .fillMaxWidth()
                .background(TopShade)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 24.dp),
        )
        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(BottomShade)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
                .padding(top = 24.dp),
        ) {
            val accent = mediaAccent()
            Canvas(
                Modifier
                    .fillMaxWidth()
                    .height(3.dp),
            ) {
                val f = timelineFraction(seekPreview ?: positionMs, durationMs)
                drawRect(Color.White.copy(alpha = 0.25f))
                drawRect(accent, size = Size(size.width * f, size.height))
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
 * 长按倍速指示（顶部居中）：入场弹簧、三枚箭头流光。
 * 只读 [active]，不消费触摸。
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
                .background(MediaOverlay)
                .padding(start = 14.dp, end = 18.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SpeedChevrons()
            Spacer(Modifier.width(9.dp))
            Text(
                speedLabel(2f),
                color = Color.White,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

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
            .clip(RoundedCornerShape(8.dp))
            .background(MediaOverlay)
            .padding(start = 14.dp, end = if (actionLabel != null) 6.dp else 14.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            message,
            color = Color.White.copy(alpha = 0.92f),
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (actionLabel != null) {
            TextButton(onClick = onAction) {
                Text(actionLabel, color = mediaAccent(), style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
internal fun MediaErrorPanel(
    message: String,
    onRetry: () -> Unit,
    onOpenExternal: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            Modifier
                .widthIn(max = 400.dp)
                .background(MediaOverlay, RoundedCornerShape(14.dp))
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MtVectorIcon(MtIcon.ERROR, size = 20.dp, tint = Color.White)
                Text("播放失败", color = Color.White, style = MaterialTheme.typography.titleMedium)
            }
            Text(
                message,
                color = Color.White.copy(alpha = 0.85f),
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 6.dp),
            )
            Row(
                Modifier.padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(onClick = onRetry) {
                    MtVectorIcon(MtIcon.REFRESH, size = 18.dp, tint = mediaAccent())
                    Spacer(Modifier.width(4.dp))
                    Text("重试", color = mediaAccent())
                }
                if (onOpenExternal != null) {
                    TextButton(onClick = onOpenExternal) { Text("其他应用打开", color = Color.White) }
                }
            }
        }
    }
}
