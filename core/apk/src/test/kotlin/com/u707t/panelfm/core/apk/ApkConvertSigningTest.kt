package com.u707t.panelfm.core.apk

import com.android.apksig.ApkVerifier
import java.io.File
import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 转换流程里三处「看得见」的语义：
 *
 *  1. EXTRACT 进度用**外层累计**分母（旧实现每个条目都从 `(0, entry.size)` 重新上报，
 *     base + N 个分包时进度条要回落 N 次）；
 *  2. 签名用的 minSdk 取自 [ApkMerger.Stats]（合并时读到的清单），读不到时走保守值补 v1 ——
 *     旧实现用 inspect 的限量扫描结果再兜底猜 26，真实 minSdk < 24 的产物在 Android 6 上装不上；
 *  3. `isActive` 在进入签名前被检查一次（签名不可中断，但没必要在用户已取消后还整包重写）。
 */
class ApkConvertSigningTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun bundle(name: String = "progress.apks"): File = bundleOf(
        File(tmp.root, name),
        mapOf(
            "splits/base-master.apk" to mapOf(
                "AndroidManifest.xml" to Fixtures.baseManifest,
                "classes.dex" to dummy(2000),
                "resources.arsc" to dummy(300, seed = 1),
            ),
            "splits/base-arm64_v8a.apk" to mapOf(
                "AndroidManifest.xml" to Fixtures.abiManifest,
                "lib/arm64-v8a/libfoo.so" to dummy(700),
            ),
        ),
    )

    private fun service(): ApksToApk = ApksToApk(
        workRoot = tmp.newFolder("work-${System.nanoTime()}"),
        signingKeyDir = tmp.newFolder("keys-${System.nanoTime()}"),
    )

    @Test
    fun `EXTRACT 进度用外层累计分母，不会随分包回落到 0`() {
        val service = service()
        val plan = service.plan(service.inspect(bundle()), ConvertOptions(abis = setOf("arm64-v8a")))
        assertEquals(1, plan.merging.size)

        val extract = ArrayList<LongArray>() // [done, total]
        service.convert(plan, File(tmp.root, "progress.apk")) { progress ->
            if (progress.stage == ConvertStage.EXTRACT) extract += longArrayOf(progress.done, progress.total)
        }

        assertTrue("应当上报 EXTRACT 进度", extract.size >= 2)
        val expectedTotal = plan.base!!.size + plan.merging.sumOf { it.size }
        assertEquals("分母必须是外层累计大小", expectedTotal, extract.last()[1])
        var previous = -1L
        extract.forEach { (done, total) ->
            assertEquals("分母在整段解压里必须恒定", expectedTotal, total)
            assertTrue("done 不能回落（旧实现每个分包都从 0 重来）：$done < $previous", done >= previous)
            previous = done
        }
        assertEquals("解压收尾应走满分母", expectedTotal, extract.last()[0])
    }

    @Test
    fun `合并时读到的 minSdk 会进 Stats（签名阶段不再猜 26）`() {
        val base = zipOf(
            File(tmp.root, "minSdk-base.apk"),
            linkedMapOf(
                "AndroidManifest.xml" to Fixtures.baseManifest,
                "classes.dex" to dummy(64),
            ),
        )
        val stats = ApkMerger.merge(base, emptyList(), null, File(tmp.root, "minSdk-merged.apk"))
        assertEquals(24, stats.minSdk)
    }

    @Test
    fun `读不到 minSdk 时按保守值补 v1 签名（Android 6 及以下也能装）`() {
        val merged = zipOf(
            File(tmp.root, "v1-merged.apk"),
            linkedMapOf(
                "AndroidManifest.xml" to Fixtures.baseManifest,
                "classes.dex" to dummy(128),
            ),
        )
        val key = ApkSigningKeyStore(tmp.newFolder("v1-keys")).loadOrCreate()

        val conservative = File(tmp.root, "v1-signed.apk")
        ApkSignerService.sign(merged, conservative, key, ApkSignerService.CONSERVATIVE_MIN_SDK)
        val fallback = ApkVerifier.Builder(conservative).setMinCheckedPlatformVersion(21).build().verify()
        assertTrue("保守值必须走 v1 分支：${fallback.errors}", fallback.isVerifiedUsingV1Scheme)
        assertTrue("v2 仍要签：${fallback.errors}", fallback.isVerifiedUsingV2Scheme)

        // 明确读到 minSdk >= 24 时不该再写 v1（META-INF 里不该有签名文件）
        val modern = File(tmp.root, "v1-none.apk")
        ApkSignerService.sign(merged, modern, key, 26)
        val verified = ApkVerifier.Builder(modern).setMinCheckedPlatformVersion(26).build().verify()
        assertFalse(verified.isVerifiedUsingV1Scheme)
        assertTrue(verified.isVerifiedUsingV2Scheme)
    }

    @Test
    fun `签名前已取消时不产出文件`() {
        val service = service()
        val plan = service.plan(service.inspect(bundle("cancel.apks")), ConvertOptions(abis = setOf("arm64-v8a")))
        val output = File(tmp.root, "cancel.apk")

        assertThrows(CancellationException::class.java) {
            service.convert(plan, output, isActive = { false }) {}
        }
        assertFalse("取消后不能留半个 APK", output.exists())
    }
}
