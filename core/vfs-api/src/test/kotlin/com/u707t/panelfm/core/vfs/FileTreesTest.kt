package com.u707t.panelfm.core.vfs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 不跟随符号链接的删除 / 复制（v2.7.6，审计 🔵2）。
 *
 * 历史事故同构点：删「指向目录的链接」不能把链接目标里的文件删掉。
 * Windows 上创建符号链接需要开发者模式/管理员权限，拿不到权限时跳过（Assume）。
 */
class FileTreesTest {
    @Test fun failedCopyNeverDeletesSourceAndCleanupFailureIsDistinct() {
        val root = tempDir("failure")
        try {
            val src = File(root, "source").apply { writeText("original") }
            val dest = File(root, "target")
            var deleted = false
            assertEquals(CopyMoveResult.NOT_COPIED, copyThenDeleteNoFollow(src, dest,
                copy = { _, _ -> false }, delete = { deleted = true; true }))
            assertFalse(deleted)
            assertEquals("original", src.readText())
            assertEquals(CopyMoveResult.SOURCE_REMAINS, copyThenDeleteNoFollow(src, dest, delete = { false }))
            assertEquals("original", src.readText())
            assertEquals("original", dest.readText())
        } finally { root.deleteTreeNoFollow() }
    }

    private fun tempDir(tag: String): File =
        Files.createTempDirectory("panelfm-trees-$tag-").toFile()

    private fun symlinkSupported(dir: File): Boolean =
        runCatching {
            val link = File(dir, "probe-link")
            Files.createSymbolicLink(link.toPath(), File(dir, "probe-target").toPath())
            Files.deleteIfExists(link.toPath())
            true
        }.getOrDefault(false)

    @Test
    fun `删除不跟随符号链接，链接目标内容必须保留`() {
        val root = tempDir("delete")
        try {
            val target = File(root, "target").apply { mkdirs() }
            File(target, "keep.txt").writeText("keep me")
            val tree = File(root, "tree").apply { mkdirs() }
            File(tree, "own.txt").writeText("own")
            assumeTrue("当前平台不支持创建符号链接", symlinkSupported(tree))
            Files.createSymbolicLink(File(tree, "link").toPath(), target.toPath())

            assertTrue(tree.deleteTreeNoFollow())

            assertFalse("被删的树必须消失", tree.exists())
            assertTrue("链接目标本身不能被删", target.exists())
            assertTrue("链接目标里的文件不能被删", File(target, "keep.txt").exists())
            assertEquals("keep me", File(target, "keep.txt").readText())
        } finally {
            root.deleteTreeNoFollow()
        }
    }

    @Test
    fun `删除普通目录树照常递归`() {
        val root = tempDir("plain")
        try {
            val tree = File(root, "tree").apply { mkdirs() }
            File(tree, "a.txt").writeText("a")
            File(tree, "sub").mkdirs()
            File(tree, "sub/b.txt").writeText("b")
            assertTrue(tree.deleteTreeNoFollow())
            assertFalse(tree.exists())
        } finally {
            root.deleteTreeNoFollow()
        }
    }

    @Test
    fun `复制不跟随符号链接，只复制链接本身`() {
        val root = tempDir("copy")
        try {
            val target = File(root, "target").apply { mkdirs() }
            File(target, "payload.txt").writeText("payload")
            val src = File(root, "src").apply { mkdirs() }
            File(src, "normal.txt").writeText("normal")
            assumeTrue("当前平台不支持创建符号链接", symlinkSupported(src))
            Files.createSymbolicLink(File(src, "link").toPath(), target.toPath())

            val dst = File(root, "dst")
            assertTrue(src.copyTreeNoFollow(dst))

            assertTrue("普通文件要复制", File(dst, "normal.txt").exists())
            assertTrue("链接本身要复制", Files.isSymbolicLink(File(dst, "link").toPath()))
            assertFalse(
                "链接目标内容不能通过链接被复制成实体文件",
                File(dst, "link").isDirectory && !Files.isSymbolicLink(File(dst, "link").toPath()),
            )
        } finally {
            root.deleteTreeNoFollow()
        }
    }
}
