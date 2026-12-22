package com.u707t.panelfm.core.vfs.smb

import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mserref.NtStatus
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsUri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 第 5 批复核 R3 / R6 / R7 / R8 的纯函数部分。
 *
 * R3：丢弃连接只能清理**那一代**的共享缓存项（旧实现锁外 `clear()` 会关掉别人正在用的
 * `DiskShare`，留下 "has already been closed" 直出 UI）。
 * R6：属性探测失败必须放弃 SET_INFO，不能带 0L 继续写。
 * R7：被跳过链接的汇报必须压过父目录 `rmdir` 的「目录非空」。
 * R8：管理共享默认只读，但要留一个连接选项出口。
 */
class SmbReviewFixesTest {

    private val dirBit = FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value

    // ------------------------------------------------------------------ R3：共享缓存代际

    @Test
    fun `丢弃连接只清自己那一代的缓存项`() {
        val oldGen = Any()
        val newGen = Any()
        // 用 DiskShare 之外的替身不方便，这里只比较 owner 与 key 的选择逻辑
        val cache = mapOf<String, SmbCachedShare<*>>(
            "public" to SmbCachedShare(oldGen, "share-old"),
            "media" to SmbCachedShare(newGen, "share-new"),
            "media2" to SmbCachedShare(newGen, "share-new2"),
        )

        assertEquals("只清旧一代", listOf("public"), shareKeysToEvict(cache, only = oldGen))
        assertEquals("新一代一条都不能动", listOf("media", "media2"), shareKeysToEvict(cache, only = newGen))
        assertEquals("不限代际 = 全清", listOf("public", "media", "media2"), shareKeysToEvict(cache))
    }

    @Test
    fun `重连后回收上一代但保留新连接已开好的共享`() {
        val oldGen = Any()
        val newGen = Any()
        val cache = mapOf<String, SmbCachedShare<*>>(
            "public" to SmbCachedShare(oldGen, "share-old"),
            "public2" to SmbCachedShare(newGen, "share-new"),
        )
        assertEquals(
            "keep = 新连接：只回收旧一代的项",
            listOf("public"),
            shareKeysToEvict(cache, keep = newGen),
        )
    }

    @Test
    fun `空缓存与全旧代没有副作用`() {
        assertTrue(shareKeysToEvict(emptyMap<String, SmbCachedShare<*>>(), only = Any()).isEmpty())
        val gen = Any()
        val cache = mapOf<String, SmbCachedShare<*>>("a" to SmbCachedShare(gen, "share"))
        assertTrue(shareKeysToEvict(cache, keep = gen).isEmpty())
    }

    @Test
    fun `已被关掉的共享错误不算协议错误`() {
        assertTrue(smbStaleHandle(com.hierynomus.smbj.common.SMBRuntimeException("\\\\nas\\share has already been closed")))
        assertTrue(smbTransportLost(com.hierynomus.smbj.common.SMBRuntimeException("share has already been closed")))
        assertFalse("普通运行期异常不该被当成就绪竞态", smbStaleHandle(IllegalStateException("状态错乱")))
        assertFalse("VfsException 已经是我们的口径", smbStaleHandle(VfsException.ProtocolError("x")))
    }

    // ------------------------------------------------------------------ R6：属性探测失败

    @Test
    fun `探测到属性时原样回写`() {
        val attrs = 0x1L or 0x2L // READONLY | HIDDEN
        assertEquals(attrs, smbModifiedAttributes(attrs, "/share/a.txt"))
        assertEquals("NORMAL(0x80) 这类未知位也要原样带回去", 0x80L, smbModifiedAttributes(0x80L, "/share/a.txt"))
    }

    @Test
    fun `探测失败时放弃 SET_INFO 而不是写 0`() {
        var thrown: Throwable? = null
        try {
            smbModifiedAttributes(null, "/share/只读.txt")
        } catch (e: Throwable) {
            thrown = e
        }
        assertTrue("必须抛可读错误：$thrown", thrown is VfsException.Io)
        val message = (thrown as VfsException).userMessage
        assertTrue("文案要说清是「取消修改时间」：$message", message.contains("已取消修改时间"))
        assertTrue("文案要说清为了保住只读/隐藏标记：$message", message.contains("只读"))
        assertTrue("文案要带路径：$message", message.contains("/share/只读.txt"))
        assertFalse("绝不能退化成写 0L", message.isBlank())
    }

    // ------------------------------------------------------------------ R7：跳过链接的汇报优先级

    @Test
    fun `有跳过时哪怕父目录 rmdir 先失败也要报跳过数`() {
        val rmdirFailure = smbStatusFailure(
            NtStatus.STATUS_DIRECTORY_NOT_EMPTY,
            "删除目录失败：父",
            VfsUri.of("smb", "nas", "/share/父"),
            VfsUri.of("smb", "nas", "/"),
        )
        assertTrue("前提：rmdir 会先抛「目录非空」", smbDeleteSkipBeats(rmdirFailure, skippedCount = 2))

        val message = smbSkippedReparseMessage(listOf("父\\junction", "父\\link2"), smbDeletionReason(rmdirFailure))
        assertTrue("必须出现跳过数量：$message", message.contains("已跳过 2 个链接"))
        assertTrue("必须点名是哪几个：$message", message.contains("父\\junction"))
        assertTrue("还要带上父目录没删掉的原因：$message", message.contains("父目录未删掉"))
    }

    @Test
    fun `没有跳过时照旧把 rmdir 失败抛出去`() {
        val rmdirFailure = VfsException.Conflict(VfsUri.of("smb", "nas", "/share/父"))
        assertFalse(smbDeleteSkipBeats(rmdirFailure, skippedCount = 0))
        assertFalse("没有失败时也没有额外汇报", smbDeleteSkipBeats(null, skippedCount = 0))
    }

    @Test
    fun `取消不能被跳过汇报吞掉`() {
        val cancelled = kotlinx.coroutines.CancellationException("用户取消")
        assertFalse("取消必须原样透传", smbDeleteSkipBeats(cancelled, skippedCount = 3))
    }

    @Test
    fun `没有原因时的跳过文案与旧口径一致`() {
        val message = smbSkippedReparseMessage(listOf("a", "b", "c", "d"))
        assertTrue(message.contains("已跳过 4 个链接"))
        assertTrue("超过 3 个要显示总数：$message", message.contains("等 4 个"))
        assertFalse("没有 rmdir 原因时不该出现那句话", message.contains("父目录未删掉"))
    }

    // ------------------------------------------------------------------ R8：管理共享写入开关

    @Test
    fun `管理共享写入开关默认关闭且能从连接选项打开`() {
        assertFalse("默认必须只读", smbConfig().allowAdminWrite)

        listOf("1", "true", "TRUE", " yes ", "on").forEach {
            assertTrue("「$it」应打开写入", SmbConfig.optionFlag(it))
        }
        listOf(null, "", "0", "false", "no", "off", "随便").forEach {
            assertFalse("「$it」不应打开写入", SmbConfig.optionFlag(it))
        }
    }

    @Test
    fun `管理共享判定不受开关影响`() {
        assertTrue(isSmbAdminShare("D$"))
        assertTrue(smbConfig(allowAdminWrite = true).allowAdminWrite)
    }

    // ------------------------------------------------------------------ 工具

    private fun smbConfig(allowAdminWrite: Boolean = false) = SmbConfig(
        host = "nas",
        port = 445,
        domain = "",
        user = "u",
        password = "p",
        defaultShare = "public",
        timeoutMs = 30_000L,
        allowAdminWrite = allowAdminWrite,
    )
}
