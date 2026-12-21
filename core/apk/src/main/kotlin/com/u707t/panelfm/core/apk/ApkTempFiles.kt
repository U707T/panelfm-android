package com.u707t.panelfm.core.apk

import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * APK 长操作（`.apks/.xapk/.apkm` → 单 APK 的合并 / 重签）的**工作根目录**（2026-12-22 复核 🔵1）。
 *
 * 旧实现把 `convert-<ts>/` 直接建在 `cache/tmp` 根：进程被杀时 `finally` 不执行，中间产物
 * （解压出的分包 + merged.apk + 待签名产物，峰值可达 3× 输入）就永久留在那里，
 * 而 `cache/tmp` 根没有「这个目录的东西可以按龄清」的边界。现在统一放 `cache/tmp/apkwork/`。
 *
 * [root] 由 `:app` 经 `ApksToApk(workRoot = ...)` 传入（见 AppContainer）；这里只负责
 * 「本进程正在用哪些工作目录」的登记，供清理方当 keep 用。
 */
object ApkTempFiles {

    /** 工作目录名（`cache/tmp/` 下的子目录） */
    const val DIR_NAME = "apkwork"

    /** 本进程正在使用的工作目录（绝对路径） */
    private val active = ConcurrentHashMap.newKeySet<String>()

    /** 建一个 `convert-<ts>` 工作目录并登记 */
    internal fun newWorkDir(root: File, name: String): File {
        val dir = File(root, name).apply { mkdirs() }
        active.add(dir.absolutePath)
        return dir
    }

    /** 用完：注销登记（目录树的删除由调用方负责） */
    internal fun release(dir: File) {
        active.remove(dir.absolutePath)
    }

    /** 清理方用的 keep 集合（规范化绝对路径） */
    fun activePaths(): Set<String> = HashSet(active)
}
