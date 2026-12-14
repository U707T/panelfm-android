package com.u707t.panelfm.ui.preview

// ================================================================================================
// MediaScreen 拆分（2026-10-08 重审 §2）：播放列表域
//  - shuffledFrom / planShuffleToggle：随机播放的**纯函数**（MediaPlaylistTest 直接锁行为）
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
import com.u707t.panelfm.core.common.MimeTypes
import com.u707t.panelfm.core.ui.MtIcon
import com.u707t.panelfm.core.ui.MtIconButton
import com.u707t.panelfm.core.ui.MtSpec
import com.u707t.panelfm.core.ui.MtVectorIcon
import com.u707t.panelfm.core.vfs.FileMetadata
import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.ui.browser.clickableNoRipple
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 以 [current] 为第一首、其余随机打乱（照 IRIS：打开随机立刻重新洗牌，
 * 当前曲目排在最前，之后按这份顺序把整个列表播完）。
 *
 * 纯函数：随机性只影响「其余」的顺序，当前曲目恒在首位（[current] 不在列表时则无置顶项）。
 */
internal fun shuffledFrom(list: List<FileMetadata>, current: String?): List<FileMetadata> {
    val head = list.firstOrNull { it.uri.toString() == current }
    val rest = list.filter { it.uri.toString() != current }.shuffled()
    return listOfNotNull(head) + rest
}

/** [planShuffleToggle] 的结果：新开关 + 新列表（列表首项恒为当前曲目） */
internal data class ShuffleTogglePlan(val shuffleOn: Boolean, val playlist: List<FileMetadata>)

/**
 * 「随机播放」开关的**纯计算**（切换逻辑从 UI 状态里提出来，便于单测）：
 *  - 开 → 洗牌（当前曲目置顶）；关 → 恢复文件本来的顺序；
 *  - [ordered] 为空（列表尚未加载完等）时退回当前列表。
 */
internal fun planShuffleToggle(
    isShuffled: Boolean,
    playlist: List<FileMetadata>,
    ordered: List<FileMetadata>,
    currentKey: String?,
): ShuffleTogglePlan {
    val base = ordered.ifEmpty { playlist }
    return if (isShuffled) {
        ShuffleTogglePlan(shuffleOn = false, playlist = base)
    } else {
        ShuffleTogglePlan(shuffleOn = true, playlist = shuffledFrom(base, currentKey))
    }
}

/**
 * 播完一首之后应当接着播哪一项（纯函数，可单测）。
 *
 * 语义：
 *  - 单曲循环（[looping]）→ null（交给播放器 repeat，不切歌）；
 *  - 列表里还有下一项 → 下一项下标；
 *  - 已到末尾 / 列表为空 / 当前下标无效 → null（停在最后一帧，不循环）。
 */
internal fun nextTrackAfterEnded(
    playlistSize: Int,
    currentIndex: Int,
    looping: Boolean,
): Int? {
    if (looping) return null
    if (playlistSize <= 0 || currentIndex !in 0 until playlistSize) return null
    val next = currentIndex + 1
    return if (next < playlistSize) next else null
}

/**
 * 同目录的音频 / 视频列表（播放列表的数据源）。
 *
 * 会话不可用 / 列表失败时**向上抛**（由调用方决定「保持现状」）——不在这里吞异常，
 * 免得把「目录读失败」伪装成「空目录」。
 */
internal suspend fun loadSiblingMedia(container: AppContainer, parent: VfsUri): List<FileMetadata> {
    val vfs = container.resolveSession(parent) ?: return emptyList()
    return withContext(Dispatchers.IO) {
        vfs.list(parent).filter {
            !it.isDirectory &&
                MimeTypes.kindOf(it.extension) in listOf(MimeTypes.Kind.AUDIO, MimeTypes.Kind.VIDEO)
        }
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
