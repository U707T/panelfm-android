package com.u707t.panelfm.core.vfs.webdav

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * WebDAV 上传临时名降级策略（v2.7.5）。
 *
 * 回归点：真机「本地 → WebDAV 目录，同名文件复制并覆盖」100% 失败，
 * 报 `PUT 失败：HTTP 405 Method Not Allowed`。
 *
 * 原因是部分服务器（含只放行白名单方法的网关）拒绝向**点开头**文件 PUT，
 * 而旧实现把 `.name.panelfm.part` 写死成唯一临时名 —— 没有任何降级路径。
 */
class DavPartTest {

    @Test
    fun `默认临时文件与目标同目录且隐藏`() {
        assertEquals("/a/.b.txt.panelfm.part", partPathOf("/a/b.txt"))
        assertEquals("/.a.txt.panelfm.part", partPathOf("/a.txt"))
        assertEquals("/x/y/.z.zip.panelfm.part", partPathOf("/x/y/z.zip"))
    }

    @Test
    fun `服务器屏蔽点开头文件时退化为不带点的临时名`() {
        // 关键回归：405 的服务器用这一档仍能保住「先写临时文件再 MOVE」的原子替换
        assertEquals("/a/b.txt.panelfm.part", partPathOf("/a/b.txt", UploadMode.PlainPart))
        assertEquals("/a.txt.panelfm.part", partPathOf("/a.txt", UploadMode.PlainPart))
    }

    @Test
    fun `两档临时名都被拒时直接写正式名`() {
        assertEquals("/a/b.txt", partPathOf("/a/b.txt", UploadMode.Direct))
        assertEquals("/a.txt", partPathOf("/a.txt", UploadMode.Direct))
    }

    @Test
    fun `降级只影响文件名不影响目录`() {
        listOf(UploadMode.DotPart, UploadMode.PlainPart, UploadMode.Direct).forEach { mode ->
            val actual = partPathOf("/deep/nested/dir/f.bin", mode)
            assertEquals("mode=$mode", "/deep/nested/dir", actual.substringBeforeLast('/'))
        }
    }

    @Test
    fun `根目录下的文件也不会丢前导斜杠`() {
        assertEquals("/.f.bin.panelfm.part", partPathOf("/f.bin"))
        assertEquals("/f.bin.panelfm.part", partPathOf("/f.bin", UploadMode.PlainPart))
    }

    @Test
    fun `目录提取用于按目录缓存探测结果`() {
        assertEquals("/a", dirOfPath("/a/b.txt"))
        assertEquals("/deep/nested", dirOfPath("/deep/nested/f.bin"))
        assertEquals("/", dirOfPath("/f.bin"))
    }
}
