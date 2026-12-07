package com.u707t.panelfm.ui.preview

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PreviewResumePolicyTest {
    @Test fun `startup restore may apply only while its original navigation remains`() {
        val initial = listOf("Browser")
        val attempt = PreviewResumeAttempt(initial)
        assertTrue(attempt.isCurrent(initial, hasExplicitRequest = false))
        assertFalse(attempt.isCurrent(initial + "Settings", hasExplicitRequest = false))
    }

    @Test fun `leaving and returning to browser invalidates pending restore`() {
        val initial = listOf("Browser")
        val returned = (initial + "Settings").dropLast(1)
        assertEquals(initial, returned)
        assertFalse(PreviewResumeAttempt(initial).isCurrent(returned, hasExplicitRequest = false))
    }

    @Test fun `incoming file or task notification takes precedence before navigation updates`() {
        val initial = listOf("Browser")
        assertFalse(PreviewResumeAttempt(initial).isCurrent(initial, hasExplicitRequest = true))
    }

    @Test fun `consumed incoming request still invalidates restore while a batch picker stays open`() {
        val initial = listOf("Browser")
        val attempt = PreviewResumeAttempt(initial)
        attempt.invalidate()
        // Incoming 已被消费回 Idle，但用户还在挑文件或压缩包仍在挂载，导航栈未改变。
        assertFalse(attempt.isCurrent(initial, hasExplicitRequest = false))
    }

    @get:Rule val temporary = TemporaryFolder()
    private val openedAt = 1_800_000_000_000L

    private fun log(name: String, at: Long): File = temporary.newFile(name).also {
        assertTrue(it.setLastModified(at))
    }

    @Test fun `normal process reclamation without a crash still resumes`() {
        assertFalse(previewCrashedSince(openedAt, emptyList()))
    }

    @Test fun `fatal crash after saving preview blocks automatic reopen`() {
        val fatal = log("crash-20261207-185429-000-uncaught.txt", openedAt + 1_000)
        assertTrue(previewCrashedSince(openedAt, listOf(fatal)))
    }

    @Test fun `crash in same timestamp tick also blocks automatic reopen`() {
        val fatal = log("crash-same-tick-uncaught.txt", openedAt)
        assertTrue(previewCrashedSince(openedAt, listOf(fatal)))
    }

    @Test fun `old crash does not block a later manually opened preview`() {
        val fatal = log("crash-old-uncaught.txt", openedAt - 1_000)
        assertFalse(previewCrashedSince(openedAt, listOf(fatal)))
    }

    @Test fun `handled coroutine errors do not disable normal resume`() {
        val handled = log("crash-new-coroutine.txt", openedAt + 1_000)
        val oldFatal = log("crash-old-uncaught.txt", openedAt - 1_000)
        assertFalse(previewCrashedSince(openedAt, listOf(handled, oldFatal)))
    }

    @Test fun `newer handled log does not hide the fatal crash`() {
        val fatal = log("crash-fatal-uncaught.txt", openedAt + 1_000)
        val handled = log("crash-new-coroutine.txt", openedAt + 2_000)
        assertTrue(previewCrashedSince(openedAt, listOf(handled, fatal)))
    }

    @Test fun `unrelated files and directories are not fatal crash records`() {
        val unrelated = log("other-uncaught.txt", openedAt + 1_000)
        val directory = temporary.newFolder("crash-directory-uncaught.txt")
        val removed = log("crash-removed-uncaught.txt", openedAt + 1_000)
        assertTrue(removed.delete())
        assertFalse(previewCrashedSince(openedAt, listOf(unrelated, directory, removed)))
    }

    @Test fun `lease left behind by an interrupted load blocks one automatic restore`() {
        // ANR / OOM / 卡死被系统杀掉不会留下 uncaught 崩溃日志，只能靠加载租约识别
        assertTrue(previewLeaseBlocksResume(openedAt))
        assertFalse(previewLeaseBlocksResume(null))
    }

    @Test fun `large text files are not auto-restored at startup`() {
        assertFalse(resumeTextTooHeavy(isText = true, size = RESUME_TEXT_MAX_BYTES))
        assertTrue(resumeTextTooHeavy(isText = true, size = RESUME_TEXT_MAX_BYTES + 1))
        // 视频 / 图片不受这条限制：自动恢复本来就是为了它们
        assertFalse(resumeTextTooHeavy(isText = false, size = 200L * 1024 * 1024))
    }

    @Test fun `archive inner files are not auto-restored at startup`() {
        // 重启后宿主包要先重新挂载（远程包还要整包下载）才能 stat；包内文本又大，
        // 自动恢复会把「解压 + 整篇装载」的内存峰值再演一遍 → 不记录、不恢复
        assertTrue(resumeBlockedForScheme("archive"))
        assertFalse(resumeBlockedForScheme("local"))
        assertFalse(resumeBlockedForScheme("sftp"))
        assertFalse(resumeBlockedForScheme("smb"))
    }
}
