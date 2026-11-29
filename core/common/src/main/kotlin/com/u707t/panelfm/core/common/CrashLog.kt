package com.u707t.panelfm.core.common

import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 崩溃日志落盘（「闪退」类问题唯一的取证手段）。
 *
 * 背景：release 包没有 logcat 可看，用户报「闪退」时我们手上**什么都没有** ——
 * 只能靠猜（批量重命名就吃过这个亏：改了执行链路仍然崩，因为没有堆栈）。
 * 这里把未捕获异常（主线程 / 任意线程 / 应用级协程作用域）落成一条文本，
 * 用户在「设置 → 关于 → 崩溃日志」里就能看到并复制出来。
 *
 * 只做三件事，别的都不做：
 *  1. 写文件（`cache/logs/crash-<时间>-<来源>.txt`），最多保留 [MAX_FILES] 条；
 *  2. 写文件过程中**任何**异常都吞掉 —— 崩溃处理里再抛异常会顶掉原始堆栈；
 *  3. 仍然把控制权交回原来的处理器（默认处理器会弹「应用已停止」），**不静默吞崩溃**。
 */
object CrashLog {

    private const val MAX_FILES = 5
    private const val PREFIX = "crash-"

    /** 单条日志的最大字符数（递归异常 / 超长 `Caused by` 链能到几十 MB）。 */
    private const val MAX_CHARS = 120_000

    private val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.ROOT)

    @Volatile
    private var dir: File? = null

    /** 安装前的处理器：链式调用，保证系统仍能弹「应用已停止」。 */
    private var previous: Thread.UncaughtExceptionHandler? = null

    private var installed = false

    /**
     * 安装全局处理器。只调用一次（`Application.onCreate`）；重复调用幂等。
     *
     * @param logsDir `cache/logs`；目录不存在会尝试创建。
     */
    fun install(logsDir: String) {
        dir = runCatching { File(logsDir).also { it.mkdirs() } }.getOrNull()
        if (installed) return
        installed = true
        val before = Thread.getDefaultUncaughtExceptionHandler()
        previous = before
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            record("uncaught", throwable, thread = thread.name)
            // 交回原处理器：系统的「应用已停止」提示与厂商崩溃上报都依赖它。
            // 没有旧处理器时主动结束进程，避免卡在坏状态里。
            if (before != null) {
                before.uncaughtException(thread, throwable)
            } else {
                runCatching { android.os.Process.killProcess(android.os.Process.myPid()) }
            }
        }
    }

    /**
     * 记录一条异常。[tag] 区分来源（`uncaught` / `coroutine` / 业务名）。
     *
     * @return 写出的文件；失败（磁盘满 / 无目录）返回 null，调用方不需要关心。
     */
    fun record(tag: String, throwable: Throwable, thread: String = "-", extra: String? = null): File? {
        val target = dir ?: return null
        return runCatching {
            target.mkdirs()
            trim(target)
            val file = File(target, "$PREFIX${stamp.format(Date())}-$tag.txt")
            file.writeText(describe(tag, throwable, thread, extra))
            file
        }.getOrNull()
    }

    /** 现有崩溃日志，最新在前。 */
    fun list(): List<File> {
        val target = dir ?: return emptyList()
        return runCatching {
            target.listFiles { f -> f.isFile && f.name.startsWith(PREFIX) }
                ?.sortedByDescending { it.name }
                .orEmpty()
        }.getOrDefault(emptyList())
    }

    fun latest(): File? = list().firstOrNull()

    /** 读一条日志（带字符上限：界面与剪贴板都怕几十 MB 的文本）。 */
    fun read(file: File, maxChars: Int = MAX_CHARS): String = runCatching {
        val text = file.readText()
        if (text.length <= maxChars) text else text.take(maxChars) + "\n…（已截断，共 ${text.length} 字符）"
    }.getOrDefault("（读取失败）")

    fun clear() {
        list().forEach { runCatching { it.delete() } }
    }

    // ------------------------------------------------------------------ 内部

    /** 只保留最新 [MAX_FILES] 条（写新文件前先裁剪，避免日志把缓存写满）。 */
    private fun trim(target: File) {
        runCatching {
            target.listFiles { f -> f.isFile && f.name.startsWith(PREFIX) }
                ?.sortedByDescending { it.name }
                ?.drop(MAX_FILES - 1)
                ?.forEach { it.delete() }
        }
    }

    private fun describe(tag: String, throwable: Throwable, thread: String, extra: String?): String {
        val sw = StringWriter()
        PrintWriter(sw).use { throwable.printStackTrace(it) }
        val stack = sw.toString()
        return buildString {
            append("时间   ").append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date())).append('\n')
            append("来源   ").append(tag).append("  (thread=").append(thread).append(")\n")
            append("设备   ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" · Android ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
            append("版本   ").append(BuildInfo.versionName).append(" (").append(BuildInfo.versionCode).append(")\n")
            extra?.let { append("附加   ").append(it).append('\n') }
            append('\n')
            append(if (stack.length <= MAX_CHARS) stack else stack.take(MAX_CHARS) + "\n…（堆栈已截断）")
        }
    }
}

/**
 * 版本号桥接：`core:common` 不能依赖 `app` 的 `BuildConfig`，
 * 由 `app` 在启动时注入一次（见 `PanelApp.onCreate`）。
 */
object BuildInfo {
    @Volatile var versionName: String = "?"
    @Volatile var versionCode: Int = -1

    fun install(name: String, code: Int) {
        versionName = name
        versionCode = code
    }
}
