package com.u707t.panelfm.core.vfs.archive

import com.u707t.panelfm.core.common.AppDirs
import com.u707t.panelfm.core.common.PanelDispatchers
import com.u707t.panelfm.core.vfs.VfsEnv
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 第 6 批 🟡2：AES 加密 ZIP 被误诊成「口令不正确」。
 *
 * 本仓只实现了传统 ZipCrypto。AES 包（method 99 / extra 0x9901 / 强加密位）如果按 ZipCrypto
 * 去解，校验字节必然不匹配 → 抛 `Auth("压缩包口令不正确")`；而 `checkPassword()` 旧实现把
 * 一切失败都归成 `WRONG`，应用侧就会无限重试「输入口令」。这里锁住两条出口：
 *  - 口令探测 → `OK`（ZIP 中央目录是明文，条目名可浏览；不能因为解不了 AES 就挡掉挂载）；
 *  - 读条目流 → `VfsException.Unsupported`（文案指向 7z / 传统加密）。
 */
class ZipAesUnsupportedTest {

    private fun env(dir: File) = VfsEnv(
        AppDirs(dir.path, dir.path),
        PanelDispatchers(Dispatchers.IO, Dispatchers.IO, Dispatchers.Default, Dispatchers.Default),
    )

    private fun aesZip(dir: File): File = File(dir, "aes.zip").apply {
        writeBytes(
            HandmadeZip.build(
                listOf(
                    HandmadeZip.Entry("hello.txt", "hello".toByteArray()),
                    HandmadeZip.Entry(
                        "secret.txt",
                        method = HandmadeZip.METHOD_AES,
                        flags = 0x0001, // 加密
                        extra = HandmadeZip.aesExtra(),
                    ),
                ),
            ),
        )
    }

    @Test
    fun `AES 加密条目读取报不支持，而不是口令不正确`() = runBlocking {
        val dir = Files.createTempDirectory("aes-zip").toFile()
        try {
            val file = aesZip(dir)
            val host = VfsUri.of("sftp", "nas:22", "/${file.name}")
            val vfs = ArchiveVfs(host, ArchiveVfs.ArchiveKind.ZIP, file, env(dir), password = "pw")
            try {
                vfs.connect()
                // AES 只加密条目数据，中央目录明文：条目名照常可见
                val root = VfsUri.parse(ArchiveVfs.uriFor(host, ArchiveVfs.ArchiveKind.ZIP).toString())
                assertTrue(
                    "条目名应可见：${vfs.list(root).map { it.name }}",
                    vfs.list(root).any { it.name == "secret.txt" },
                )

                val err = runCatching { vfs.openEntryStream("secret.txt").use { it.read() } }.exceptionOrNull()
                assertTrue("必须是 Unsupported，实际 ${err?.javaClass?.name}", err is VfsException.Unsupported)
                assertTrue(
                    "文案应指向 7z / 传统加密，实际：${(err as VfsException).userMessage}",
                    err.userMessage.contains("7z"),
                )
            } finally {
                vfs.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `AES 包的口令探测返回 OK 以便挂载浏览（读取时才报不支持）`() = runBlocking {
        val dir = Files.createTempDirectory("aes-zip-probe").toFile()
        try {
            val file = aesZip(dir)
            val host = VfsUri.of("sftp", "nas:22", "/${file.name}")
            // 没给口令：旧行为是「可浏览不可读」，所以探测必须放行，不能挡掉整次挂载；
            // 也不能返回 NEEDED / WRONG —— 那样应用侧会一直弹口令框重试一个解不了的包。
            val noPassword = ArchiveVfs(host, ArchiveVfs.ArchiveKind.ZIP, file, env(dir), password = null)
            try {
                noPassword.connect()
                assertEquals(
                    "AES 包应可浏览（探测 OK）",
                    ArchiveVfs.PasswordCheck.OK,
                    noPassword.checkPassword(),
                )
                // 给错口令也一样：不该判成 WRONG 去无限重试
                val wrongPassword = ArchiveVfs(host, ArchiveVfs.ArchiveKind.ZIP, file, env(dir), password = "wrong")
                try {
                    wrongPassword.connect()
                    assertEquals(ArchiveVfs.PasswordCheck.OK, wrongPassword.checkPassword())
                } finally {
                    wrongPassword.close()
                }
            } finally {
                noPassword.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `强加密位（bit6）同样按不支持处理`() = runBlocking {
        val dir = Files.createTempDirectory("strong-enc").toFile()
        try {
            val file = File(dir, "strong.zip").apply {
                writeBytes(
                    HandmadeZip.build(
                        listOf(
                            HandmadeZip.Entry("x.txt", flags = 0x0041, method = 8),
                        ),
                    ),
                )
            }
            val host = VfsUri.of("sftp", "nas:22", "/${file.name}")
            val vfs = ArchiveVfs(host, ArchiveVfs.ArchiveKind.ZIP, file, env(dir), password = "pw")
            try {
                vfs.connect()
                val err = runCatching { vfs.openEntryStream("x.txt").use { it.read() } }.exceptionOrNull()
                assertTrue("强加密位必须报 Unsupported，实际 ${err?.javaClass?.name}", err is VfsException.Unsupported)
            } finally {
                vfs.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
