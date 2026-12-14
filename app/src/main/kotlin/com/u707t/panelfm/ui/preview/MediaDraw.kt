package com.u707t.panelfm.ui.preview

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.u707t.panelfm.core.ui.MtIcon
import com.u707t.panelfm.core.ui.MtVectorIcon
import kotlin.math.roundToInt

/** 播放器 overlay 上的强调色：所有主题的 primary 在深色画面上也能保持可读。 */
@Composable
internal fun mediaAccent(): Color = lerp(MaterialTheme.colorScheme.primary, Color.White, 0.45f)

/** 半透明胶囊 / 菜单的统一底色，对应预览稿里的 rgba(30,30,33,.84)。 */
internal val MediaOverlay = Color(0xD61E1E21)

/**
 * 播放器工具栏按钮。无底板，按下只缩小图案；[primary] 只给中央播放键。
 */
@Composable
internal fun MediaButton(
    glyph: MediaGlyph,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    iconSize: Dp = 24.dp,
    enabled: Boolean = true,
    active: Boolean = false,
    primary: Boolean = false,
    tapSize: Dp = 48.dp,
) {
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    val scale by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (pressed) 0.9f else 1f,
        animationSpec = androidx.compose.animation.core.tween(120),
        label = "mediaPress",
    )
    val tint = when {
        !enabled -> Color.White.copy(alpha = 0.36f)
        active -> mediaAccent()
        else -> Color.White
    }
    Box(
        modifier
            .size(tapSize)
            .clip(CircleShape)
            .clickable(
                interactionSource = interactions,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .semantics {
                contentDescription = label
                if (active) stateDescription = "已开启"
            },
        contentAlignment = Alignment.Center,
    ) {
        MediaGlyphIcon(
            glyph = glyph,
            size = iconSize,
            tint = tint,
            modifier = Modifier.scale(scale),
        )
    }
}

@Composable
internal fun LevelPanel(
    ratio: Float,
    kind: LevelKind,
    modifier: Modifier = Modifier,
) {
    val r = ratio.coerceIn(0f, 1f)
    val percent = "${(r * 100).roundToInt()}%"
    Row(
        modifier
            .semantics(mergeDescendants = true) {
                contentDescription = if (kind == LevelKind.VOLUME) "音量" else "亮度"
                stateDescription = percent
            }
            .background(MediaOverlay, RoundedCornerShape(14.dp))
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when (kind) {
            LevelKind.VOLUME -> MediaGlyphIcon(
                glyph = when {
                    r <= 0.001f -> MediaIcons.Muted
                    else -> MediaIcons.Volume
                },
                size = 24.dp,
                tint = Color.White,
            )
            LevelKind.BRIGHTNESS -> MtVectorIcon(
                icon = when {
                    r <= 0f -> LevelIcons.BRIGHTNESS_LOW
                    r < 1f -> LevelIcons.BRIGHTNESS_MEDIUM
                    else -> LevelIcons.BRIGHTNESS_HIGH
                },
                size = 24.dp,
                tint = Color.White,
            )
        }
        Spacer(Modifier.width(12.dp))
        Box(
            Modifier
                .width(110.dp)
                .height(5.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(Color.White.copy(alpha = 0.24f)),
        ) {
            Box(
                Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(r)
                    .clip(RoundedCornerShape(3.dp))
                    .background(Color.White),
            )
        }
        Text(
            percent,
            color = Color.White,
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.padding(start = 12.dp),
        )
    }
}

internal enum class LevelKind { VOLUME, BRIGHTNESS }

/** 亮度浮层的三档图标。 */
private object LevelIcons {
    val BRIGHTNESS_LOW = MtIcon(
        paths = listOf("M20 15.31l1.9-1.9c.78-.78.78-2.05 0-2.83L20 8.69V6c0-1.1-.9-2-2-2h-2.69l-1.9-1.9c-.78-.78-2.05-.78-2.83 0L8.69 4H6c-1.1 0-2 .9-2 2v2.69l-1.9 1.9c-.78.78-.78 2.05 0 2.83l1.9 1.9V18c0 1.1.9 2 2 2h2.69l1.9 1.9c.78.78 2.05.78 2.83 0l1.9-1.9H18c1.1 0 2-.9 2-2v-2.69zM12 18c-3.31 0-6-2.69-6-6s2.69-6 6-6 6 2.69 6 6-2.69 6-6 6z"),
        viewport = 24f,
    )
    val BRIGHTNESS_MEDIUM = MtIcon(
        paths = listOf("M20 15.31l1.9-1.9c.78-.78.78-2.05 0-2.83L20 8.69V6c0-1.1-.9-2-2-2h-2.69l-1.9-1.9c-.78-.78-2.05-.78-2.83 0L8.69 4H6c-1.1 0-2 .9-2 2v2.69l-1.9 1.9c-.78.78-.78 2.05 0 2.83l1.9 1.9V18c0 1.1.9 2 2 2h2.69l1.9 1.9c.78.78 2.05.78 2.83 0l1.9-1.9H18c1.1 0 2-.9 2-2v-2.69zm-8 1.59V7.1c0-.61.55-1.11 1.15-.99C15.91 6.65 18 9.08 18 12s-2.09 5.35-4.85 5.89c-.6.12-1.15-.38-1.15-.99z"),
        viewport = 24f,
    )
    val BRIGHTNESS_HIGH = MtIcon(
        paths = listOf("M20 8.69V6c0-1.1-.9-2-2-2h-2.69l-1.9-1.9c-.78-.78-2.05-.78-2.83 0L8.69 4H6c-1.1 0-2 .9-2 2v2.69l-1.9 1.9c-.78.78-.78 2.05 0 2.83l1.9 1.9V18c0 1.1.9 2 2 2h2.69l1.9 1.9c.78.78 2.05.78 2.83 0l1.9-1.9H18c1.1 0 2-.9 2-2v-2.69l1.9-1.9c.78-.78.78-2.05 0-2.83L20 8.69zM12 18c-3.31 0-6-2.69-6-6s2.69-6 6-6 6 2.69 6 6-2.69 6-6 6zm0-10c-2.21 0-4 1.79-4 4s1.79 4 4 4 4-1.79 4-4-1.79-4-4-4z"),
        viewport = 24f,
    )
}
