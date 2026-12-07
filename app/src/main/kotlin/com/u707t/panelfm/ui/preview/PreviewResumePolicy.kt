package com.u707t.panelfm.ui.preview

import java.io.File

/**
 * 打开预览后的「加载租约」时长。
 *
 * 打开时先落一条租约，加载稳定后撤回；进程在这段时间内被 ANR / OOM / 系统杀掉时租约还在，
 * 下次启动据此跳过自动恢复。阈值本身不参与卡顿判定 —— 主线程真被占满时延时回调根本不会跑，
 * 解除占用后才会到点。5 秒只是「正常打开在这之内肯定走完」的宽松值。
 */
internal const val PREVIEW_LOAD_LEASE_MILLIS = 5_000L

/**
 * 自动恢复文本文件的体积上限。
 *
 * 自动恢复发生在启动首屏：把上次正在编辑的大文本再整篇装进编辑器，等于把同样的卡顿/内存
 * 峰值重演一遍。超过这个体积只回到文件列表（用户仍可手动打开）。
 */
internal const val RESUME_TEXT_MAX_BYTES = 1024L * 1024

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

/**
 * 上次打开停在「加载中」没走完 —— ANR / OOM / 卡死被系统杀掉时不会留下 uncaught 崩溃日志，
 * 只看崩溃日志会漏判，于是重启后自动恢复同一个文件、再卡死一次（循环闪退）。
 */
internal fun previewLeaseBlocksResume(leaseAt: Long?): Boolean = leaseAt != null

/** 文本文件（含未识别格式）超过 [RESUME_TEXT_MAX_BYTES] 时不做自动恢复。 */
internal fun resumeTextTooHeavy(isText: Boolean, size: Long): Boolean =
    isText && size > RESUME_TEXT_MAX_BYTES
