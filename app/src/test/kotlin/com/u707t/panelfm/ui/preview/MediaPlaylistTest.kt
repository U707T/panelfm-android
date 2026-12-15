package com.u707t.panelfm.ui.preview

import com.u707t.panelfm.core.vfs.FileMetadata
import com.u707t.panelfm.core.vfs.VfsUri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MediaPlaylistTest {
    private fun item(name: String) = FileMetadata(VfsUri.of("local", "", "/media/$name"), name, false)
    private val a = item("a.mp3")
    private val b = item("b.flac")
    private val c = item("c.MP3")
    private val d = item("d.mp4")
    private val ordered = listOf(c, a, b)

    @Test fun `队列沿用可见顺序并排除目录和不同媒体`() {
        val items = listOf(c, d, item("fake.mp3").copy(isDirectory = true), a, b, item("note.txt"))
        assertEquals(ordered, mediaQueueFor(items, a.uri))
        assertEquals(listOf(d), mediaQueueFor(items, d.uri))
        assertEquals(emptyList<FileMetadata>(), mediaQueueFor(items, items.last().uri))
    }

    @Test fun `不能借用另一个目录的列表或将不在列表中的媒体接到首项`() {
        val other = b.copy(uri = b.uri.withPath("/other/b.flac"))
        assertEquals(listOf(a), mediaQueueFor(listOf(a, other), a.uri))
        assertEquals(emptyList<FileMetadata>(), mediaQueueFor(ordered, other.uri))
        assertEquals(emptyList<FileMetadata>(), mediaQueueFor(listOf(b), a.uri))
    }

    @Test fun `模式按顺序循环且互斥`() {
        assertEquals(PlaybackMode.REPEAT_ALL, PlaybackMode.ORDERED.next(2))
        assertEquals(PlaybackMode.REPEAT_ONE, PlaybackMode.REPEAT_ALL.next(2))
        assertEquals(PlaybackMode.SHUFFLE, PlaybackMode.REPEAT_ONE.next(2))
        assertEquals(PlaybackMode.ORDERED, PlaybackMode.SHUFFLE.next(2))
    }

    @Test fun `单文件和无列表跳过随机与列表循环`() {
        for (size in 0..1) {
            assertEquals(PlaybackMode.REPEAT_ONE, PlaybackMode.ORDERED.next(size))
            assertEquals(PlaybackMode.ORDERED, PlaybackMode.REPEAT_ONE.next(size))
        }
    }

    @Test fun `洗牌只改变后续顺序不丢项`() {
        repeat(20) {
            val queue = queueForMode(ordered, a.uri, PlaybackMode.SHUFFLE)
            assertEquals(a, queue.first())
            assertEquals(ordered.size, queue.size)
            assertEquals(ordered.toSet(), queue.toSet())
        }
    }

    @Test fun `退出随机恢复文件顺序而非当前项置顶`() {
        assertEquals(listOf(c, a, b), queueForMode(ordered, b.uri, PlaybackMode.ORDERED))
        assertEquals(ordered, queueForMode(ordered, d.uri, PlaybackMode.SHUFFLE))
        assertEquals(emptyList<FileMetadata>(), queueForMode(emptyList(), a.uri, PlaybackMode.SHUFFLE))
    }

    @Test fun `顺序和随机按当前队列播放一轮`() {
        for (mode in listOf(PlaybackMode.ORDERED, PlaybackMode.SHUFFLE)) {
            assertNull(mode.adjacent(3, 0, false))
            assertEquals(1, nextTrackAfterEnded(3, 0, mode))
            assertEquals(2, nextTrackAfterEnded(3, 1, mode))
            assertNull(nextTrackAfterEnded(3, 2, mode))
        }
    }

    @Test fun `列表循环在首尾双向切换且自动回到开头`() {
        val mode = PlaybackMode.REPEAT_ALL
        assertEquals(2, mode.adjacent(3, 0, false))
        assertEquals(0, mode.adjacent(3, 2, true))
        assertEquals(0, nextTrackAfterEnded(3, 2, mode))
        assertEquals(1, nextTrackAfterEnded(3, 0, mode))
    }

    @Test fun `单曲循环交给播放器但仍能手动切换`() {
        val mode = PlaybackMode.REPEAT_ONE
        assertNull(nextTrackAfterEnded(3, 1, mode))
        assertEquals(0, mode.adjacent(3, 1, false))
        assertEquals(2, mode.adjacent(3, 1, true))
    }

    @Test fun `空列表单项和无效下标不切换`() {
        for (mode in PlaybackMode.entries) {
            assertNull(nextTrackAfterEnded(0, 0, mode))
            assertNull(nextTrackAfterEnded(1, 0, mode))
            assertNull(nextTrackAfterEnded(3, -1, mode))
            assertNull(nextTrackAfterEnded(3, 3, mode))
            assertNull(mode.adjacent(1, 0, false))
            assertNull(mode.adjacent(3, -1, true))
        }
    }
}
