package com.u707t.panelfm.core.vfs.webdav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
    fun `探测路径使用不可预测nonce并保留模式差异`() {
        val nonce = "0123456789abcdef0123456789abcdef"
        assertEquals(".panelfm-probe-$nonce.tmp.panelfm.part", probeNameFor(UploadMode.DotPart, nonce))
        assertEquals("panelfm-probe-$nonce.tmp.panelfm.part", probeNameFor(UploadMode.PlainPart, nonce))
        assertTrue(probeNameFor(UploadMode.DotPart, "a") != probeNameFor(UploadMode.DotPart, "b"))
    }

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

    // ---------------------------------------------------------------- Direct 档覆盖保护（审计 🔴1）

    @Test
    fun `临时名两档始终走原子替换，不受目标是否存在影响`() {
        listOf(UploadMode.DotPart, UploadMode.PlainPart).forEach { mode ->
            listOf(true, false, null).forEach { exists ->
                assertEquals(
                    "mode=$mode exists=$exists",
                    DirectWritePolicy.Atomic,
                    directWritePolicy(mode, exists),
                )
            }
        }
    }

    @Test
    fun `Direct 档覆盖已有文件必须拒绝`() {
        // 关键回归：PUT 直接写正式名时中途失败/取消会把原文件截断，且无法回滚。
        assertEquals(DirectWritePolicy.RefuseExisting, directWritePolicy(UploadMode.Direct, true))
    }

    @Test
    fun `Direct 档新建文件允许写并在失败时清理半成品`() {
        assertEquals(DirectWritePolicy.DirectNewFile, directWritePolicy(UploadMode.Direct, false))
    }

    @Test
    fun `Direct 档无法确认目标是否存在时按存在处理`() {
        assertEquals(DirectWritePolicy.RefuseUnknown, directWritePolicy(UploadMode.Direct, null))
    }

    // ---------------------------------------------------------------- 探测缓存失效（审计 🔵1）

    @Test
    fun `临时名可用时不需要重复探测`() {
        // 已经是最好的档（保留原子替换），反复探测只会平白多两次往返
        listOf(UploadMode.DotPart, UploadMode.PlainPart).forEach { mode ->
            assertEquals(
                "mode=$mode",
                false,
                shouldReprobeUploadMode(mode, probedAt = 0L, now = Long.MAX_VALUE / 2),
            )
        }
    }

    @Test
    fun `Direct 档探测结果过期后重探（避免一次误判永久退化）`() {
        val now = 1_000_000_000L
        assertFalse(shouldReprobeUploadMode(UploadMode.Direct, probedAt = now - 1_000, now = now))
        assertEquals(
            "405 类判定 5 分钟后重探",
            true,
            shouldReprobeUploadMode(
                UploadMode.Direct,
                probedAt = now - UPLOAD_MODE_REPROBE_MS,
                now = now,
            ),
        )
    }

    @Test
    fun `出现过 403 的 Direct 档更早重探`() {
        val now = 1_000_000_000L
        assertFalse(
            shouldReprobeUploadMode(
                UploadMode.Direct,
                probedAt = now - UPLOAD_MODE_REPROBE_PERMISSION_MS + 1,
                now = now,
                permissionDenied = true,
            ),
        )
        assertEquals(
            "403 更像权限/只读，可能被修复：1 分钟即可重探",
            true,
            shouldReprobeUploadMode(
                UploadMode.Direct,
                probedAt = now - UPLOAD_MODE_REPROBE_PERMISSION_MS,
                now = now,
                permissionDenied = true,
            ),
        )
        assertTrue(
            "403 的 TTL 必须短于 405",
            UPLOAD_MODE_REPROBE_PERMISSION_MS < UPLOAD_MODE_REPROBE_MS,
        )
    }
}
