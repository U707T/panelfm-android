package com.u707t.panelfm.ui.preview

import com.u707t.panelfm.core.common.MimeTypes
import com.u707t.panelfm.core.vfs.FileMetadata
import com.u707t.panelfm.core.vfs.VfsUri

internal enum class PlaybackMode(val label: String) {
    ORDERED("顺序播放"), REPEAT_ALL("列表循环"), REPEAT_ONE("单曲循环"), SHUFFLE("随机播放");

    fun next(size: Int): PlaybackMode = when (this) {
        ORDERED -> if (size > 1) REPEAT_ALL else REPEAT_ONE
        REPEAT_ALL -> REPEAT_ONE
        REPEAT_ONE -> if (size > 1) SHUFFLE else ORDERED
        SHUFFLE -> ORDERED
    }

    /** 手动切换仍允许离开单曲循环；只有列表循环能跨过首尾。 */
    fun adjacent(size: Int, index: Int, forward: Boolean): Int? {
        if (size < 2 || index !in 0 until size) return null
        val target = if (forward) index + 1 else index - 1
        return when {
            target in 0 until size -> target
            this != REPEAT_ALL -> null
            forward -> 0
            else -> size - 1
        }
    }
}

internal fun nextTrackAfterEnded(playlistSize: Int, currentIndex: Int, mode: PlaybackMode): Int? =
    if (mode == PlaybackMode.REPEAT_ONE) null else mode.adjacent(playlistSize, currentIndex, forward = true)

/** 保留窗格的可见顺序。不猜测未知格式，也不自动串到其他目录或媒体类别。 */
internal fun mediaQueueFor(items: List<FileMetadata>, current: VfsUri): List<FileMetadata> {
    val kind = MimeTypes.kindOf(current.name.substringAfterLast('.', ""))
    if (kind != MimeTypes.Kind.AUDIO && kind != MimeTypes.Kind.VIDEO) return emptyList()
    val parent = current.parent
    return items.filter { !it.isDirectory && MimeTypes.kindOf(it.extension) == kind && it.uri.parent == parent }
        .takeIf { queue -> queue.any { it.uri == current } }.orEmpty()
}

/** 只在进入随机模式时洗牌一次，当前项排首位，返回顺序模式时恢复原队列。 */
internal fun queueForMode(ordered: List<FileMetadata>, current: VfsUri, mode: PlaybackMode): List<FileMetadata> {
    if (mode != PlaybackMode.SHUFFLE || ordered.size < 2) return ordered
    val head = ordered.firstOrNull { it.uri == current } ?: return ordered
    return listOf(head) + ordered.filterNot { it.uri == current }.shuffled()
}
