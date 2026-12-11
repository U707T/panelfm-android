package com.u707t.panelfm.core.data

import java.io.IOException
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 设置流的容错层（审计 🟡1 / 🟡2 / 🟡3 / P2-1）。
 *
 * 这几条都是同一族问题：异常发生在「收集设置」的过程中，用户看到的是全部设置不生效、
 * 而且没有任何提示：
 *  1. 读侧 IOException → 旧实现让 `settings` Flow 结束，`settingsReady` 永不 complete；
 *  2. 键类型换过 → 擦除的 `get` 把 `checkcast` 留在使用点，`ClassCastException` 同样打死整条流；
 *  3. 写侧 IOException → 旧实现让异常逃到 Compose 作用域（进程退出 / 开关静默弹回）；
 *  4. 目录名里带竖线 → 旧实现的 `parts.size == 4` 把整条排序规则丢掉。
 *
 * 纯逻辑，没有任何 Android 依赖，可以在隔离 JVM 里跑（不需要 DataStore / Context）。
 */
class PrefsRecordsTest {

    // ------------------------------------------------------------ 读侧：IOException 容错

    @Test
    fun `读侧 IOException 仍发出默认值并正常结束（收集方不会再静默挂死）`() {
        runBlocking {
            var reported: IOException? = null
            // emptyPreferences() 的替身：这里只关心「有没有发出兜底值、流有没有结束」
            val emitted = flow<String> { throw IOException("panel_prefs.preferences_pb: EACCES") }
                .recoverIo(onError = { reported = it }) { "<empty>" }
                .toList()
            assertEquals(listOf("<empty>"), emitted)
            assertEquals("panel_prefs.preferences_pb: EACCES", reported?.message)
        }
    }

    @Test
    fun `非 IO 异常照旧向上抛（不吞掉真正的 bug）`() {
        runBlocking {
            val boom = IllegalStateException("programming error")
            var caught: Throwable? = null
            try {
                flow<String> { throw boom }.recoverIo(onError = { }) { "<empty>" }.toList()
            } catch (e: Throwable) {
                caught = e
            }
            assertSame(boom, caught)
        }
    }

    // ------------------------------------------------------------ 单键容错（P2-1）

    /**
     * 同形模型：`Preferences.get` 的签名是 `<T> get(key: Key<T>): T?`（**类型擦除**），
     * 所以旧写法把 `checkcast` 留在了调用点（`map` 里、`try` 之外）。这里复刻同一个签名，
     * 用来钉住两条事实：擦除读取的旧形状确实会漏出 CCE；`reified + as?` 的新形状不产生异常。
     */
    private class ErasedPreferenceStore(private val raw: Any?) {
        @Suppress("UNCHECKED_CAST")
        fun <T> get(): T? = raw as T
    }

    @Test
    fun `同形模型：擦除读取的转型会漏到使用点，reified 安全转型才只回落默认值`() {
        val store = ErasedPreferenceStore(raw = true) // 这个键历史上是 Boolean

        // 旧形状：擦除结果直接当 String 用 → checkcast 落在这一行（try 之外，recoverIo 接不到）
        var oldShapeThrew = false
        try {
            val escaped: String? = store.get()
            assertNull("Boolean 不该被当成 String", escaped)
        } catch (e: ClassCastException) {
            oldShapeThrew = true
        }
        assertTrue("旧形状应当抛 CCE —— 这正是 P2-1 实测到的漏网路径", oldShapeThrew)

        // 新形状（生产实现 read() 用的就是它）：类型不符 → null，不抛
        assertNull(store.get<String>().prefValueOrNull<String>())
        // 类型相符时照旧读得出来
        assertEquals(true, store.get<Boolean>().prefValueOrNull<Boolean>())
        assertEquals("mt", (null as Any?).prefValueOrNull<String>() ?: "mt")
    }

    @Test
    fun `同形模型：键类型不符时设置流只回落默认值、不结束`() {
        val store = ErasedPreferenceStore(raw = true) // 主题键被写成了布尔
        val values = runBlocking {
            // 与生产链路同形：flow(偏好) → map { read(键) ?: 默认值 }
            flowOf(Unit).map {
                val theme: String = store.get<String>().prefValueOrNull<String>() ?: "mt"
                theme
            }.toList()
        }
        assertEquals(listOf("mt"), values)
    }

    // ------------------------------------------------------------ 写侧：失败返回 false 且不抛

    @Test
    fun `写失败（磁盘满）只报告一次并返回 false，不向上抛`() {
        var reported = 0
        val failed: Boolean = guardWrite(report = { reported++ }) { throw IOException("ENOSPC: no space left") }
        assertFalse(failed)
        assertEquals(1, reported)
    }

    @Test
    fun `写成功返回 true 且不报告`() {
        var reported = 0
        val ok = guardWrite(report = { reported++ }) { /* 正常写入 */ }
        assertTrue(ok)
        assertEquals(0, reported)
    }

    @Test
    fun `编程错误（非 IOException）报告后照旧上抛，不被当成「没保存」`() {
        var reported = 0
        var thrown: Throwable? = null
        try {
            guardWrite(report = { reported++ }) { throw IllegalStateException("bug") }
        } catch (e: IllegalStateException) {
            thrown = e
        }
        assertEquals(1, reported)
        assertTrue("IllformedState 不该被吞成 false", thrown is IllegalStateException)
    }

    // ------------------------------------------------------------ 文件夹排序记录编码

    @Test
    fun `文件夹排序规则往返，路径含竖线中文与空格都不丢`() {
        val keys = listOf(
            "local://emulated/a",
            "smb://nas/share/a|b",
            "local://emulated/下载/2026 年 报告",
            "sftp://user@host:22/var/log/with space|and|two pipes",
            "dav://nas.example.com:5005/团队|共享/2026",
        )
        for (key in keys) {
            val line = encodeFolderSort(key, "NAME|true|true")
            val decoded = decodeFolderSort(line)
            assertNotNull("读不回来：$line", decoded)
            assertEquals(key, decoded!!.first)
            assertEquals("NAME|true|true", decoded.second)
        }
    }

    @Test
    fun `旧实现按 size 等于 4 会整条丢掉的规则现在读得回来`() {
        // 旧实现：split('|') 得到 5 段 → 判定非法 → 规则被丢弃（且每次修改都再写一条读不回的记录）。
        // ⚠️ 只在**第一个**竖线处切分是不够的：key 会被截成 "smb://nas/share/a"，
        // 值变成 "b|NAME|true|false"，于是规则存住了却对不上目录。必须从右数。
        val decoded = decodeFolderSort("smb://nas/share/a|b|NAME|true|false")
        assertEquals("smb://nas/share/a|b" to "NAME|true|false", decoded)
    }

    @Test
    fun `空 key 或没有值部分的脏行返回 null`() {
        assertNull(decodeFolderSort(""))
        assertNull(decodeFolderSort("|NAME|true|true"))
        assertNull(decodeFolderSort("local://emulated/a|"))
    }
}
