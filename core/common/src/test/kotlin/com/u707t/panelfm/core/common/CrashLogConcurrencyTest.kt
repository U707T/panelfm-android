package com.u707t.panelfm.core.common

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * `CrashLog.record()` 的并发行为（回归：共享 `SimpleDateFormat` + 无锁 trim）。
 *
 * 真实调用点是**三处并发**：崩溃线程（默认 `UncaughtExceptionHandler`）、
 * `AppContainer` 的 `CoroutineExceptionHandler`、主线程（编辑器里的手动记录）。
 * 旧实现两个坑：
 *  1. 共享 `SimpleDateFormat` 的 `format()` 并发会抛 `ArrayIndexOutOfBoundsException`
 *     （然后被 `runCatching` 吞掉 → 日志静默丢失）；
 *  2. 文件名精确到毫秒，同毫秒同来源会**互相覆盖**，`trim()` 的 listFiles/delete 也无锁。
 */
class CrashLogConcurrencyTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** 与 `CrashLog.MAX_FILES` 保持一致（私有常量，测试里写死并注明来源）。 */
    private val maxFiles = 5

    @Test
    fun `多线程并发 record 全部成功且文件名唯一`() {
        val dir = tmp.newFolder("logs")
        CrashLog.install(dir.absolutePath)

        val threads = 8
        val perThread = 12
        val total = threads * perThread
        val start = CountDownLatch(1)
        val failures = AtomicInteger(0)
        val written = java.util.Collections.synchronizedList(mutableListOf<File>())

        val workers = (0 until threads).map { t ->
            Thread({
                start.await()
                repeat(perThread) { i ->
                    // 同一 tag 反复写：旧实现同毫秒同来源会覆盖前一条
                    val file = CrashLog.record("concurrent", IllegalStateException("boom-$t-$i"), thread = "t$t")
                    if (file == null) failures.incrementAndGet() else written.add(file)
                }
            }, "writer-$t")
        }
        workers.forEach { it.start() }
        start.countDown()
        workers.forEach { it.join(TimeUnit.SECONDS.toMillis(30)) }

        // 1) 没有一次写入失败（旧实现里异常被 runCatching 吞掉，返回 null）
        assertEquals("record() 不应返回 null（写入异常表示日志被吞）", 0, failures.get())
        assertEquals(total, written.size)

        // 2) 文件名唯一 —— 同一毫秒的并发调用要顺延，不能互相覆盖
        val names = written.map { it.name }
        assertEquals("文件名必须唯一（$total 次写入）", total, names.toSet().size)

        // 3) 命名格式不变：crash-<yyyyMMdd-HHmmss-SSS>-<来源>.txt（docs 与排查流程依赖）
        val pattern = Regex("""crash-\d{8}-\d{6}-\d{3}-concurrent\.txt""")
        names.forEach { name ->
            assertTrue("文件名格式变了：$name", pattern.matches(name))
        }

        // 4) 裁剪生效且落在 MAX_FILES 之内；留下的每条都可读、内容是完整正文
        val survivors = CrashLog.list()
        assertEquals("裁剪后应只剩 $maxFiles 条", maxFiles, survivors.size)
        assertEquals("list() 最新在前", survivors.map { it.name }.sortedDescending(), survivors.map { it.name })
        survivors.forEach { file ->
            val text = CrashLog.read(file)
            assertTrue("内容读不到：${file.name}", text.isNotBlank())
            assertTrue("缺少正文头：${file.name}", text.contains("来源   concurrent"))
            assertTrue("堆栈丢失：${file.name}", text.contains("IllegalStateException"))
        }
    }

    @Test
    fun `并发记录后仍能读出最新一条且不互相污染`() {
        val dir = tmp.newFolder("logs2")
        CrashLog.install(dir.absolutePath)

        val threads = 4
        val start = CountDownLatch(1)
        val workers = (0 until threads).map { t ->
            Thread({
                start.await()
                repeat(10) { i -> CrashLog.record("multi", RuntimeException("marker-$t-$i"), thread = "w$t") }
            }, "writer2-$t")
        }
        workers.forEach { it.start() }
        start.countDown()
        workers.forEach { it.join(TimeUnit.SECONDS.toMillis(30)) }

        val latest = CrashLog.latest()
        assertNotNull("应至少留下一条日志", latest)
        val text = CrashLog.read(latest!!)
        // 每条正文只含自己的 marker，两条记录不串（旧实现并发 format 会写出错乱时间/丢正文）
        assertEquals("正文里应恰好出现一次 marker", 1, Regex("""marker-\d+-\d+""").findAll(text).count())
        assertTrue("时间行缺失：$text", text.contains("时间   "))
    }
}
