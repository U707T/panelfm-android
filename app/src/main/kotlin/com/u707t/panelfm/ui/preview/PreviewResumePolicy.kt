package com.u707t.panelfm.ui.preview

import java.io.File

/** 导航离开又回来也算新意图：比较栈的身份，而非只有相同页面名称。 */
internal class PreviewResumeAttempt(private val initialStack: List<*>) {
    private var invalidated = false

    fun invalidate() { invalidated = true }

    fun isCurrent(stack: List<*>, hasExplicitRequest: Boolean): Boolean =
        !invalidated && stack === initialStack && !hasExplicitRequest
}

/** 保存预览后发生进程级崩溃时，启动回到文件列表，避免自动恢复再次触发同一崩溃。 */
internal fun previewCrashedSince(openedAt: Long, crashLogs: List<File>): Boolean = crashLogs.any {
    it.name.startsWith("crash-") && it.name.endsWith("-uncaught.txt") &&
        it.isFile && it.lastModified() >= openedAt
}
