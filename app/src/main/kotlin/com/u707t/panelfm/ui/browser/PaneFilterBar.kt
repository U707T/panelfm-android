package com.u707t.panelfm.ui.browser

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.u707t.panelfm.core.ui.MtIcon
import com.u707t.panelfm.core.ui.MtVectorIcon

/** 仅在过滤生效时显示条件与清除入口，不占用普通文件列表的空间。 */
@Composable
internal fun PaneFilterBar(
    side: PaneSide,
    pane: PaneState,
    onClearFilter: () -> Unit,
) {
    if (!pane.filtered) return
    val colors = MaterialTheme.colorScheme
    val sideName = if (side == PaneSide.LEFT) "左窗格" else "右窗格"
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
