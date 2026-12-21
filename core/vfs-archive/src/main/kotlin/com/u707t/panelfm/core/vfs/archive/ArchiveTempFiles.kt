package com.u707t.panelfm.core.vfs.archive

import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 归档长操作（整包重写 / 压缩到临时文件）的**工作目录**（2026-12-22 复核 🔵1）。
 *
 * 为什么要有独立目录：这些临时产物以前直接落在 `cache/tmp` 根，进程被杀时 `finally` 不执行，
 * 残留只能靠系统清缓存；而 `cache/tmp` 根还混着导出、转换、压缩包缓存的临时件，
 * 「按龄回收」没有安全的边界。现在统一放 `cache/tmp/zipwork/`，回收只动这个目录。
 *
 * [root] 由 `:app` 在容器构造时指到 `cache/tmp/zipwork`（[setRoot]）；JVM 测试 / 其它调用方
 * 不设置时回落到系统临时目录下的同名子目录，行为与旧代码最接近（不会写进应用私有目录）。
 *
 * [activePaths] 是**本进程正在用**的文件：清理方必须把它当 keep 传进去，绝不能被删。
 * 进程被杀后这些路径自然消失（新进程的 active 集合是空的）——那正是要清掉的那批。
 *
 * ⚠️ 这是 **JVM 全局单例**（`object`）：`setRoot` 改的是进程级状态，同进程内的单测必须
 * **串行**跑；测试用完请 `setRoot(null)` 复位（见 [setRoot] 的说明）。
 */
object ArchiveTempFiles {

    /** 工作目录名（`cache/tmp/` 下的子目录） */
    const val DIR_NAME = "zipwork"

    /** 本进程正在使用的临时文件（绝对路径） */
    private val active = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var rootOverride: File? = null

    /**
     * `:app` 启动时调用：把工作目录固定到 `cache/tmp/zipwork`。
     *
     * @param dir `null` = 恢复默认根（系统临时目录下的 `zipwork`）。单测在 `@After` 里调用它复位，
     *            避免把自定义根泄漏给同进程的后续用例（本对象是 JVM 全局单例）。
     */
    fun setRoot(dir: File?) {
        rootOverride = dir
        if (dir != null) runCatching { dir.mkdirs() }
    }

    /** 当前工作目录（不存在则创建；创建失败也不抛，让 createTempFile 自己报错给调用方） */
    fun root(): File {
        val dir = rootOverride ?: File(System.getProperty("java.io.tmpdir") ?: ".", DIR_NAME)
        if (!dir.isDirectory) runCatching { dir.mkdirs() }
        return dir
    }

    /**
     * 在工作目录里建一个临时文件，并登记进 [activePaths]。
     * 调用方**必须**在 `finally` 里 [release]（删除 + 注销），否则会一直被当成「正在用」。
     */
    fun createFile(prefix: String, suffix: String): File {
        val file = File.createTempFile(prefix, suffix, root())
        active.add(file.absolutePath)
        return file
    }

    /** 用完：**只注销登记、不删文件** —— 删除仍由调用方在 `finally` 里做（与旧代码语义一致）。 */
    fun release(file: File) {
        active.remove(file.absolutePath)
    }

    /** 清理方用的 keep 集合（规范化绝对路径） */
    fun activePaths(): Set<String> = HashSet(active)
}
