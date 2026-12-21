package com.u707t.panelfm.core.vfs.archive

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 长操作临时件的落点与「正在用」登记（2026-12-22 复核 🔵1）。
 *
 * 旧实现用 `File.createTempFile` 直接落 `cache/tmp` 根：进程被杀时 `finally` 不执行，
 * 残留既没有独立目录、也没有「哪些是本进程正在用」的登记 —— 清理方无从下手
 * （删了可能碰到正在重写的整包副本，不删就只能等系统清缓存）。
 *
 * ⚠️ [ArchiveTempFiles] 是 **JVM 全局单例**：本类改根的行为会作用于整个测试 JVM，
 * 所以本套件必须串行（JUnit 4 默认就是），并且每个用例结束后在 [tearDown] 里复位。
 */
class ArchiveTempFilesTest {

    @After
    fun tearDown() {
        // 恢复默认根：否则自定义根会泄漏给同 JVM 里后续的归档用例
        ArchiveTempFiles.setRoot(null)
    }

    @Test
    fun `临时件落在独立的 zipwork 子目录并登记为使用中`() {
        assertEquals("目录名是对外契约，AppContainer 的清理按它定位", "zipwork", ArchiveTempFiles.DIR_NAME)
        val file = ArchiveTempFiles.createFile("panelfm-test-", ".zip")
        try {
            assertEquals("必须落在 zipwork 子目录", ArchiveTempFiles.DIR_NAME, file.parentFile?.name)
            assertTrue("必须登记进 activePaths（清理方的 keep）", file.absolutePath in ArchiveTempFiles.activePaths())
        } finally {
            ArchiveTempFiles.release(file)
            file.delete()
        }
        assertFalse("release 只注销登记，之后不能再被当成「正在用」", file.absolutePath in ArchiveTempFiles.activePaths())
    }

    @Test
    fun `setRoot 之后临时件落到指定目录，setRoot-null 复位默认根`() {
        val custom = File(java.nio.file.Files.createTempDirectory("zipwork-root").toFile(), "zipwork")
        ArchiveTempFiles.setRoot(custom)
        val file = ArchiveTempFiles.createFile("panelfm-root-", ".zip")
        try {
            assertEquals(custom.absolutePath, file.parentFile?.absolutePath)
        } finally {
            ArchiveTempFiles.release(file)
            file.delete()
        }

        ArchiveTempFiles.setRoot(null)
        val defaultRooted = ArchiveTempFiles.createFile("panelfm-reset-", ".zip")
        try {
            assertEquals(
                "setRoot(null) 必须回到默认根（系统临时目录下的 zipwork）",
                ArchiveTempFiles.DIR_NAME,
                defaultRooted.parentFile?.name,
            )
            assertFalse("不能还留在自定义根下", defaultRooted.parentFile?.absolutePath == custom.absolutePath)
        } finally {
            ArchiveTempFiles.release(defaultRooted)
            defaultRooted.delete()
        }
    }
}
