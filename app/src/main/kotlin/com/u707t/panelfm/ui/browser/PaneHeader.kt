package com.u707t.panelfm.ui.browser

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.u707t.panelfm.core.ui.DividerPx
import com.u707t.panelfm.core.ui.MtIcon
import com.u707t.panelfm.core.ui.MtVectorIcon

/** 两侧位置同时可见；点击标题只切换活动窗格，不改变目录或选择集。 */
@Composable
internal fun PaneHeader(
    side: PaneSide,
    pane: PaneState,
    focused: Boolean,
    highlight: Boolean,
    showLocation: Boolean,
    onFocus: () -> Unit,
    onClearFilter: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val sideName = if (side == PaneSide.LEFT) "左窗格" else "右窗格"
    val path = pane.uri.displayPath.ifBlank { "/" }
    val location = when {
        path == "/" -> pane.tab.label.ifBlank { "/" }
        pane.uri.scheme != "local" -> "${pane.tab.label} · $path"
        else -> path
    }
    Column(Modifier.fillMaxWidth()) {
        if (showLocation) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 40.dp)
                    .background(
                        if (focused || highlight) colors.primary.copy(alpha = 0.07f)
                        else colors.surface,
                    )
                    .clickable(role = Role.Button, onClick = onFocus)
                    .semantics {
                        contentDescription = "$sideName，${pane.tab.label}，$path"
                        stateDescription = if (focused) "当前窗格" else "点击切换到此窗格"
                    }
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (side == PaneSide.LEFT) "左" else "右",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (focused) colors.onPrimaryContainer else colors.onSurfaceVariant,
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(if (focused) colors.primaryContainer else colors.surfaceVariant)
                        .padding(horizontal = 5.dp, vertical = 2.dp),
                )
                Text(
                    location,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = if (focused) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (focused) colors.primary else colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis,
                    modifier = Modifier.weight(1f),
                )
            }
            DividerPx(color = if (focused || highlight) colors.primary.copy(alpha = 0.5f) else colors.outlineVariant)
        }
        if (pane.filtered) {
            val condition = listOfNotNull(
                pane.search.takeIf { it.isNotBlank() },
                pane.filterKind,
            ).joinToString(" · ")
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 40.dp)
                    .background(colors.primaryContainer.copy(alpha = 0.5f))
                    .clickable(role = Role.Button, onClick = onClearFilter)
                    .semantics { contentDescription = "$sideName，清除过滤：$condition" }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "过滤：$condition",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                MtVectorIcon(MtIcon.CLOSE, size = 16.dp, tint = colors.onSurfaceVariant)
            }
        }
    }
}
