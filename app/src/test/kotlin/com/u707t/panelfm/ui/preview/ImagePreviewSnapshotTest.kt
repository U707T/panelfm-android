package com.u707t.panelfm.ui.preview

import com.u707t.panelfm.core.vfs.FileMetadata
import com.u707t.panelfm.core.vfs.VfsUri
import org.junit.Assert.*
import org.junit.Test

class ImagePreviewSnapshotTest {
    private fun image(name: String) = FileMetadata(
        uri = VfsUri.parse("local:///pictures/$name"),
        name = name,
        isDirectory = false,
    )

    private val a = image("a.png")
    private val b = image("b.png")
    private val c = image("c.png")

    @Test fun `old singleton key callback tolerates the expanded directory range`() {
        val initial = ImagePreviewSnapshot(listOf(b))
        val oldKey = initial::keyAt
        val loaded = ImagePreviewSnapshot(listOf(a, b, c))

        // 现场堆栈：目录数量已经扩为多图，但 key provider 仍持有 SingletonList。
        val keys = (0 until loaded.size).map(oldKey)
        assertEquals(b.uri.toString(), keys[0])
        assertEquals(loaded.size, keys.toSet().size)
        assertNull(initial.itemAt(1))
        assertEquals(1, initial.size)
        assertEquals(b, loaded.itemAt(1))
    }

    @Test fun `shrunk or empty snapshot tolerates previously visible pages`() {
        for (items in listOf(listOf(a), emptyList())) {
            val pages = ImagePreviewSnapshot(items)
            val keys = (0..3).map(pages::keyAt)
            assertEquals(4, keys.toSet().size)
            assertNull(pages.itemAt(3))
            assertNull(pages.itemAt(-1))
        }
    }

    @Test fun `URI key follows the selected image when directory order changes`() {
        val initial = ImagePreviewSnapshot(listOf(b))
        val loaded = ImagePreviewSnapshot(listOf(a, b, c))
        val reordered = ImagePreviewSnapshot(listOf(c, a, b))
        assertEquals(initial.keyAt(0), loaded.keyAt(1))
        assertEquals(initial.keyAt(0), reordered.keyAt(2))
        assertEquals(b, reordered.itemAt(2))
    }

    @Test fun `later mutations cannot change a published snapshot count or contents`() {
        val input = mutableListOf(a, b)
        val pages = ImagePreviewSnapshot(input)
        input.clear()
        input += c
        assertEquals(2, pages.size)
        assertEquals(listOf(a, b), (0 until pages.size).map(pages::itemAt))
        assertEquals(listOf(a.uri.toString(), b.uri.toString()), (0 until pages.size).map(pages::keyAt))
    }

    @Test fun `same filename from different directories keeps distinct keys`() {
        val other = a.copy(uri = VfsUri.parse("local:///other/a.png"))
        val pages = ImagePreviewSnapshot(listOf(a, other))
        assertNotEquals(pages.keyAt(0), pages.keyAt(1))
    }
}
