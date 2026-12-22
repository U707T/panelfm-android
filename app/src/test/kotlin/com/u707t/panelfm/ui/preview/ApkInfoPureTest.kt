package com.u707t.panelfm.ui.preview

import com.u707t.panelfm.core.apk.SignatureSchemes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「APK 详细信息」整页纯逻辑的回归（`ApkInfoPure.kt`）：
 *  - 签名摘要与结构判定互相兜底（API 26/27 缺 `GET_SIGNATURES` 时不再谎报「未签名」）
 *  - 校验值缓存的键与解析（解析不合格必须当未命中，不能显示半个值）
 *  - 权限清单：排序 / 去重 / 短名不撞车 / 系统标记
 */
class ApkInfoPureTest {

    // ------------------------------------------------------------------ 签名

    /**
     * 这条锁的是「整页说未签名、对话框说 V1 + V2 + V3」那种自相矛盾：
     * 系统证书摘要缺失时，必须看结构判定再下结论。
     */
    @Test
    fun `系统读不到证书但结构上有签名 → 不能说未签名`() {
        val signed = SignatureSchemes(v1 = true, v2 = true)
        val label = apkCertSummaryLabel(certDigest = null, schemes = signed)
        assertFalse("已签名的包不能报成「未签名」", label == SignatureSchemes.UNSIGNED)
        assertTrue("要说清是证书读不到，并带上方案（$label）", label.contains("证书读取失败"))
        assertTrue("方案要能看出来（$label）", label.contains("V1 + V2"))
    }

    @Test
    fun `系统摘要与结构判定一致时直接显示摘要`() {
        assertEquals("SHA-256: 0123456789abcdef…", apkCertSummaryLabel("SHA-256: 0123456789abcdef…", SignatureSchemes(v2 = true)))
        // 空白摘要按「没有」处理（PackageManager 在个别 ROM 上会给空串）
        assertEquals(
            "未签名",
            apkCertSummaryLabel("  ", SignatureSchemes.NONE),
        )
    }

    @Test
    fun `两边都没有签名信息才是未签名`() {
        assertEquals(SignatureSchemes.UNSIGNED, apkCertSummaryLabel(null, SignatureSchemes.NONE))
    }

    // ------------------------------------------------------------------ 校验值缓存

    @Test
    fun `缓存键由长度、修改时间与路径共同决定`() {
        val path = "/storage/emulated/0/Download/a.apk"
        val key = digestCacheKey(length = 12_345_678, lastModified = 1_700_000_000_000, path = path)
        assertEquals(
            "同路径同长度同修改时间必须得到同一个键",
            key,
            digestCacheKey(12_345_678, 1_700_000_000_000, path),
        )
        assertNotEquals("长度变了就是另一份字节", key, digestCacheKey(12_345_679, 1_700_000_000_000, path))
        assertNotEquals("修改时间变了也是另一份字节", key, digestCacheKey(12_345_678, 1_700_000_000_001, path))
        assertTrue("键要带 digest 前缀，方便和 base-*.apk 区分", key.startsWith("digest-"))
    }

    /**
     * 这条锁的是「显示错数据」：同批解压 / 同一秒拷贝出来的两个不同 APK，
     * 长度与 mtime 可能完全一样 —— 键里没有路径就会共用一份校验值。
     */
    @Test
    fun `同长度同修改时间但不同路径不能命中同一份缓存`() {
        val a = digestCacheKey(12_345_678, 1_700_000_000_000, "/storage/emulated/0/Download/a.apk")
        val b = digestCacheKey(12_345_678, 1_700_000_000_000, "/storage/emulated/0/Download/b.apk")
        assertNotEquals("不同文件必须得到不同的键（否则会显示另一个包的 MD5/SHA-256）", a, b)
        // 同目录不同文件名也要分开（同批解压的典型情况）
        assertNotEquals(
            digestCacheKey(1_024, 1_700_000_000_000, "/tmp/pkg-1.apk"),
            digestCacheKey(1_024, 1_700_000_000_000, "/tmp/pkg-2.apk"),
        )
    }

    @Test
    fun `缓存键可以直接当文件名（不含路径分隔符与空白）`() {
        val path = "/storage/emulated/0/Download/中文 名（1）.apk"
        val keys = listOf(
            digestCacheKey(0, 0, path),
            digestCacheKey(Long.MAX_VALUE, -1, path),
            digestCacheKey(-1, 1_700_000_000_000, path),
        )
        val safe = Regex("^[A-Za-z0-9._-]+$")
        keys.forEach { assertTrue("键里有不安全字符：$it", safe.matches(it)) }
    }

    @Test
    fun `缓存解析：合格的两行才认`() {
        val md5 = "0123456789abcdef0123456789abcdef"
        val sha = "0123456789abcdef".repeat(4)
        assertEquals(md5 to sha, parseDigestCache("$md5\n$sha\n"))
        // 大小写归一 + 容忍空行
        assertEquals(
            md5 to sha,
            parseDigestCache("${md5.uppercase()}\n\n${sha.uppercase()}\n\n"),
        )
    }

    @Test
    fun `缓存解析：不合格一律当未命中（宁可重算）`() {
        val md5 = "0123456789abcdef0123456789abcdef"
        val sha = "0123456789abcdef".repeat(4)
        assertNull("只有一行", parseDigestCache(md5))
        assertNull("MD5 长度不对", parseDigestCache("${md5.dropLast(1)}\n$sha"))
        assertNull("SHA-256 长度不对", parseDigestCache("$md5\n${sha.dropLast(1)}"))
        assertNull("有非十六进制字符", parseDigestCache("${md5.dropLast(1)}z\n$sha"))
        assertNull("空文件", parseDigestCache(""))
        assertNull("三行", parseDigestCache("$md5\n$sha\n$md5"))
    }

    // ------------------------------------------------------------------ 权限清单

    @Test
    fun `权限排序：系统权限在前，同组按全名`() {
        val rows = permissionRows(
            listOf(
                "com.example.permission.WRITE",
                "android.permission.READ_EXTERNAL_STORAGE",
                "android.permission.CAMERA",
            ),
        )
        assertEquals(
            listOf(
                "android.permission.CAMERA",
                "android.permission.READ_EXTERNAL_STORAGE",
                "com.example.permission.WRITE",
            ),
            rows.map { it.full },
        )
        assertEquals(listOf(true, true, false), rows.map { it.system })
    }

    @Test
    fun `权限去重并按全名判定，短名相同也不会被合并`() {
        val rows = permissionRows(
            listOf(
                "android.permission.INTERNET",
                "android.permission.INTERNET",           // 重复声明
                " com.google.android.c2dm.permission.RECEIVE ",
                "com.example.permission.RECEIVE",        // 短名与上面相同
            ),
        )
        assertEquals(3, rows.size)
        assertTrue("首尾空白要吃掉", rows.any { it.full == "com.google.android.c2dm.permission.RECEIVE" })
        val receivers = rows.filter { it.short == "RECEIVE" }
        assertEquals("短名相同的两行都要保留", 2, receivers.size)
        assertEquals(2, receivers.map { it.full }.distinct().size)
    }

    @Test
    fun `权限里的空串与纯空白不占行`() {
        val rows = permissionRows(listOf("", "   ", "android.permission.INTERNET"))
        assertEquals(1, rows.size)
        assertEquals("INTERNET", rows.single().short)
        assertEquals("", permissionRows(emptyList()).let { if (it.isEmpty()) "" else "非空" })
    }

    // ------------------------------------------------------------------ 校验值进度节流

    /**
     * 字节与时间**双阈值**：只按字节节流时，本地 SSD 上一次 1 MB 读几毫秒，
     * 几百 MB 的包会每秒写上千次 Compose 状态。
     */
    @Test
    fun `进度回调必须同时满足字节与时间阈值`() {
        assertFalse(
            "字节够了但时间没到 → 不报（这正是本轮的抖动来源）",
            shouldReportDigestProgress(DIGEST_REPORT_STEP_BYTES * 4, DIGEST_REPORT_MIN_NANOS / 4),
        )
        assertFalse(
            "时间到了但字节没够 → 不报",
            shouldReportDigestProgress(DIGEST_REPORT_STEP_BYTES - 1, DIGEST_REPORT_MIN_NANOS * 4),
        )
        assertTrue(
            "都满足才报",
            shouldReportDigestProgress(DIGEST_REPORT_STEP_BYTES, DIGEST_REPORT_MIN_NANOS),
        )
    }

    @Test
    fun `进度阈值下限是合理的（1MB 与 50ms）`() {
        assertEquals("字节阈值 1 MB", 1L shl 20, DIGEST_REPORT_STEP_BYTES)
        assertTrue("时间阈值要在 16–50ms 之间", DIGEST_REPORT_MIN_NANOS in 16_000_000L..50_000_000L)
        // 20 次/秒上限：500ms 里最多 10 次
        val perSecond = 1_000_000_000L / DIGEST_REPORT_MIN_NANOS
        assertEquals("最多 20 次/秒", 20L, perSecond)
    }

    // ------------------------------------------------------------------ digest 缓存清理

    private val day = 24L * 60 * 60 * 1000

    /** 数量超限：**按 mtime 从旧到新删**，只留最新的那些（删新的等于把命中率清掉）。 */
    @Test
    fun `缓存数量超限时保留最新的一批`() {
        val now = 1_700_000_000_000
        // 205 份缓存，最新在前（mtime 递减）
        val entries = (0 until 205).map { i ->
            DigestCacheEntry(name = "digest-$i.txt", lastModified = now - i * 1_000L)
        }
        val doomed = digestCacheEvictions(entries = entries, now = now, maxFiles = 200)
        assertEquals("多出的 5 份要删掉", 5, doomed.size)
        assertEquals(
            "删掉的必须是最旧的 5 份（index 200..204）",
            (200 until 205).map { "digest-$it.txt" }.sorted(),
            doomed,
        )
        assertTrue("最新的那份绝不能删", "digest-0.txt" !in doomed)
    }

    /** 超龄删除，但**本进程刚写的那份不动**（时钟回拨时它的 mtime 可能显得很旧）。 */
    @Test
    fun `超龄缓存会删掉但本进程刚写的绝不删`() {
        val now = 1_700_000_000_000
        val entries = listOf(
            DigestCacheEntry("digest-old-a.txt", now - 40 * day),
            DigestCacheEntry("digest-old-b.txt", now - 31 * day),
            // 刚写的那份：mtime 落在很远的过去（时钟回拨 / 复制文件带过来的时间戳）
            DigestCacheEntry("digest-just-written.txt", now - 400 * day),
            DigestCacheEntry("digest-fresh.txt", now - day),
        )
        val doomed = digestCacheEvictions(
            entries = entries,
            now = now,
            keepNames = setOf("digest-just-written.txt"),
        )
        assertEquals(
            listOf("digest-old-a.txt", "digest-old-b.txt"),
            doomed.sorted(),
        )
        assertTrue("刚写的那份不许删", "digest-just-written.txt" !in doomed)
        assertTrue("没超龄也没超量的不许删", "digest-fresh.txt" !in doomed)
    }

    @Test
    fun `既没超龄也没超量时一个都不删`() {
        val now = 1_700_000_000_000
        val entries = (0 until 10).map { DigestCacheEntry("digest-$it.txt", now - it * day) }
        assertEquals(
            emptyList<String>(),
            digestCacheEvictions(entries = entries, now = now),
        )
    }
}
