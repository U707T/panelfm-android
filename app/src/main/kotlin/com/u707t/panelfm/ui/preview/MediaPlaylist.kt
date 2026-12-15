package com.u707t.panelfm.ui.preview

// ================================================================================================
// MediaScreen 拆分（2026-10-08 重审 §2）：播放列表域
//  - 播放模式和前后项策略见 MediaQueue.kt
//  - loadSiblingMedia：同目录音视频列表（播放列表数据源）
//  - MediaPlaylistPanel：右侧滑出面板（当前项高亮 + 打开时自动滚到当前项）
// ================================================================================================

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.u707t.panelfm.AppContainer
import com.u707t.panelfm.core.ui.MtIcon
import com.u707t.panelfm.core.ui.MtIconButton
import com.u707t.panelfm.core.ui.MtSpec
import com.u707t.panelfm.core.ui.MtVectorIcon
import com.u707t.panelfm.core.vfs.FileMetadata
import com.u707t.panelfm.core.vfs.ListOptions
import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.ui.browser.clickableNoRipple
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 优先使用打开时的可见项快照；非窗格入口才重新列目录，默认不带隐藏项。 */
internal suspend fun loadSiblingMedia(container: AppContainer, current: VfsUri): List<FileMetadata> {
    val parent = current.parent ?: return emptyList()
    val browser = container.browser.state.value
    return withContext(Dispatchers.IO) {
        for (pane in listOf(browser.focusedPane, browser.otherPane)) {
            if (pane.uri != parent) continue
            val queue = mediaQueueFor(pane.items, current)
            if (queue.isNotEmpty()) return@withContext queue
        }
        val vfs = container.resolveSession(parent) ?: return@withContext emptyList()
        val items = vfs.list(parent, ListOptions(showHidden = false))
        mediaQueueFor(items.filterNot { it.isHidden }, current)
    }
}

/**
 * 播放列表面板（右侧滑出；当前项高亮 + 打开时自动滚到当前项）。
 *
 * 调用方负责挂载条件（`showPlaylist && playlist.isNotEmpty()`）；
 * [onPick] 由调用方决定「切歌 + 关闭面板」的完整动作。
 */
@Composable
internal fun MediaPlaylistPanel(
    playlist: List<FileMetadata>,
    currentIndex: Int,
    onPick: (Int) -> Unit,
    onClose: () -> Unit,
) {
    BackHandler(onBack = onClose)
    val accent = mediaAccent()
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val panelWidth = (maxWidth * 0.86f).coerceAtMost(360.dp)
        // 遮罩：点空白关闭（无涟漪）
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.45f))
                .clickableNoRipple(onClick = onClose),
        )
        Column(
            Modifier
                .align(Alignment.CenterEnd)
                .width(panelWidth)
                .fillMaxHeight()
                .clip(RoundedCornerShape(topStart = MtSpec.CornerLarge, bottomStart = MtSpec.CornerLarge))
                .background(Color(0xF716181D))
                .semantics { paneTitle = "播放列表" }
                // 面板空白处吞掉点击，避免落到手势层误切换控制层
                .clickableNoRipple { }
                .windowInsetsPadding(WindowInsets.safeDrawing),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "播放列表",
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    if (currentIndex in playlist.indices) "${currentIndex + 1} / ${playlist.size}" else "${playlist.size} 个",
                    color = Color.White.copy(alpha = 0.7f),
                    style = MaterialTheme.typography.labelMedium,
                )
                MtIconButton(
                    icon = MtIcon.CLOSE,
                    contentDescription = "关闭播放列表",
                    tint = Color.White,
                    onClick = onClose,
                )
            }
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(Color.White.copy(alpha = 0.12f)),
            )
            val listState = rememberLazyListState(initialFirstVisibleItemIndex = currentIndex.coerceAtLeast(0))
            LaunchedEffect(currentIndex) {
                if (currentIndex in playlist.indices && listState.layoutInfo.visibleItemsInfo.none { it.index == currentIndex }) {
                    listState.scrollToItem(currentIndex)
                }
            }
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                itemsIndexed(playlist) { index, item ->
                    val current = index == currentIndex
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (current) accent.copy(alpha = 0.14f) else Color.Transparent)
                            .clickable(role = Role.Button) { onPick(index) }
                            .semantics { selected = current }
                            .heightIn(min = 48.dp)
                            .padding(start = 6.dp, end = 10.dp, top = 8.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.widthIn(min = 32.dp), contentAlignment = Alignment.Center) {
                            if (current) {
                                MtVectorIcon(MtIcon.PLAY, size = 22.dp, tint = accent)
                            } else {
                                Text(
                                    "${index + 1}",
                                    color = Color.White.copy(alpha = 0.6f),
                                    style = MaterialTheme.typography.labelMedium,
                                    textAlign = TextAlign.Center,
                                    maxLines = 1,
                                )
                            }
                        }
                        Text(
                            item.name,
                            color = if (current) accent else Color.White.copy(alpha = 0.9f),
                            fontWeight = if (current) FontWeight.SemiBold else FontWeight.Normal,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).padding(start = 6.dp),
                        )
                    }
                }
            }
        }
    }
}
