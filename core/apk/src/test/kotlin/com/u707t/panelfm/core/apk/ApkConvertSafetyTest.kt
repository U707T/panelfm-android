package com.u707t.panelfm.core.apk

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 第五批（2.10.4）APK 链路的四条真回归：
 *
 *  1. 零分包的外壳包（单 APK + OBB 的 `.xapk/.apkm`）被「合并 + 重签」→ 官方签名被换成内置证书；
 *  2. 合并阶段读 base 清单没有上限 → 清单炸弹直接 OOM（Android 上是整进程被杀）；
 *  3. p12 直接覆盖写 → 写坏后下次换证书 → 已装的包签名不一致；
 *  5. 签完不看产物结构 → apksig 少写 v2 也当成功。
 *
 * （第 4 条在 `:app` 的 `extractBundleBaseApk`，第 6 条在 [ApkPlanner.FEATURE_SPLIT_MERGE_WARNING]。）
 */
class ApkConvertSafetyTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun service(): ApksToApk = ApksToApk(
        workRoot = tmp.newFolder("work-${System.nanoTime()}"),
        signingKeyDir = tmp.newFolder("keys-${System.nanoTime()}"),
    )

    private fun apkBytes(entries: Map<String, ByteArray>): ByteArray =
        ByteArrayOutputStream().also { buffer ->
            ZipOutputStream(buffer).use { zip ->
                entries.forEach { (name, data) ->
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(data)
                    zip.closeEntry()
                }
            }
        }.toByteArray()

    // ------------------------------------------------------------------ 🟡1 单 APK 外壳包

    /** 单 APK + OBB 形态（APKPure 游戏基本如此）：零分包 → 必须「直接取出」，不能重签。 */
    @Test
    fun `零分包的外壳包直接取出，官方签名文件逐字节保留`() {
        // 夹具里的 base 清单是 bundletool 的「split-required base」（isSplitRequired=true、
        // uses-split=feature1），那不是可单装的包。这里用同一个 patcher 把它变成真正的
        // standalone 清单（等价于 APKPure 外壳里那个完整 APK 的清单）。
        val standaloneManifest = ApkManifestPatcher.patchForStandalone(Fixtures.baseManifest).bytes
        val inner = apkBytes(
            linkedMapOf(
                "AndroidManifest.xml" to standaloneManifest,
                "classes.dex" to dummy(64),
                "META-INF/CERT.SF" to dummy(24, seed = 3),
                "META-INF/CERT.RSA" to dummy(24, seed = 5),
                "META-INF/MANIFEST.MF" to dummy(16, seed = 7),
            ),
        )
        val bundle = File(tmp.root, "game.xapk")
        ZipOutputStream(bundle.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("com.example.game.apk"))
            zip.write(inner)
            zip.closeEntry()
            // OBB 之类的东西不是 .apk，不参与分包判定
            zip.putNextEntry(ZipEntry("Android/obb/com.example.game/main.1.obb"))
            zip.write(dummy(32))
            zip.closeEntry()
        }

        val service = service()
        val plan = service.plan(service.inspect(bundle), ConvertOptions())
        assertNotNull("零分包的外壳包必须走「直接取出」：${plan.skippedFeature}", plan.direct)
        assertFalse("不能进合并路径（会丢掉官方签名并被重签）", plan.needsMerge)

        val output = File(tmp.root, "game-out.apk")
        val result = service.convert(plan, output) {}
        assertTrue("结果必须标记为 direct", result.direct)
        assertArrayEquals("产物必须与源包逐字节一致（含 META-INF 签名文件）", inner, output.readBytes())
    }

    // ------------------------------------------------------------------ 🟡2 清单炸弹

    /** 清单解压超过 4 MB：必须抛可读的 IllegalArgumentException，不能 OOM。 */
    @Test(timeout = 60_000)
    fun `清单超过预算时转换抛可读异常而不是 OOM`() {
        // 6 MB 的“清单”：旧实现 readBytes() 全读（真实炸弹是 256 MB，这里用 6 MB 代表「超预算」）
        val bomb = ByteArray(6 * 1024 * 1024) { (it % 251).toByte() }
        val bundle = bundleOf(
            File(tmp.root, "bomb.apks"),
            linkedMapOf(
                "splits/base-master.apk" to linkedMapOf(
                    "AndroidManifest.xml" to bomb,
                    "classes.dex" to dummy(64),
                ),
                "splits/base-arm64_v8a.apk" to linkedMapOf(
                    "AndroidManifest.xml" to Fixtures.abiManifest,
                    "lib/arm64-v8a/libfoo.so" to dummy(32),
                ),
            ),
        )
        val service = service()
        val plan = service.plan(service.inspect(bundle), ConvertOptions(abis = setOf("arm64-v8a")))
        assertNull("inspect 阶段就读不出这份清单", plan.base?.manifest)
        assertEquals("有分包 → 必须合并（也就必须读清单）", 1, plan.merging.size)

        val error = assertThrows(IllegalArgumentException::class.java) {
            service.convert(plan, File(tmp.root, "bomb.apk")) {}
        }
        // 注意断言的是**预算那条**文案：AXML 解析失败也以「清单结构异常：」开头，
        // 只匹配前缀的话，回退旧实现（无上限读）时照样能通过（红对照失效）。
        assertTrue("错误必须点名「清单超过 4 MB」：${error.message}", error.message.orEmpty().contains("清单超过 4 MB"))
    }

    // ------------------------------------------------------------------ 🟡3 签名材料原子落盘

    /**
     * 落盘失败（这里用「临时路径被目录占住」模拟写不进去）不得截断旧文件 ——
     * 旧实现 `FileOutputStream(file)` 会先截断，写失败就只剩半截 p12。
     */
    @Test
    fun `签名材料写失败时旧文件不被截断且给出告警`() {
        val dir = tmp.newFolder("keys-atomic")
        val file = File(dir, "panelfm-test.p12").apply { writeBytes(byteArrayOf(1, 2, 3)) } // 上次写坏的残留
        File(dir, "panelfm-test.p12.tmp").mkdirs() // 让临时文件创建/写入失败
        val store = ApkSigningKeyStore(dir)
        assertNotNull("仍然要能给出可用的本次签名材料", store.loadOrCreate())
        assertTrue("必须明确告知「未能保存」：${store.lastWarning}", store.lastWarning.orEmpty().contains("未能保存"))
        assertArrayEquals("写失败不得破坏旧文件", byteArrayOf(1, 2, 3), file.readBytes())
    }

    /** 崩溃留下的半截 `.tmp` 不能被当成签名材料；好文件照常复用（同一个证书）。 */
    @Test
    fun `残留的 tmp 不会被当成签名材料`() {
        val dir = tmp.newFolder("keys-tmp-leftover")
        val first = ApkSigningKeyStore(dir).loadOrCreate()
        assertTrue("首次必须落盘", File(dir, "panelfm-test.p12").isFile)
        File(dir, "panelfm-test.p12.tmp").writeBytes(byteArrayOf(9, 9, 9))

        val store = ApkSigningKeyStore(dir)
        val second = store.loadOrCreate()
        assertArrayEquals("必须复用同一张证书", first.certificate.encoded, second.certificate.encoded)
        assertNull("读成功时不该有告警", store.lastWarning)
    }

    // ------------------------------------------------------------------ 🔵5 签名产物自检

    /** 签完自检：v2 必在；minSdk < 24 时 v1 也必须在（否则 Android 6 装不上）。 */
    @Test
    fun `签名产物结构自检：v2 必有，minSdk 低于 24 时还有 v1`() {
        val merged = zipOf(
            File(tmp.root, "verify-merged.apk"),
            linkedMapOf(
                "AndroidManifest.xml" to Fixtures.baseManifest,
                "classes.dex" to dummy(128),
            ),
        )
        val key = ApkSigningKeyStore(tmp.newFolder("verify-keys")).loadOrCreate()

        val legacy = File(tmp.root, "verify-v1.apk")
        ApkSignerService.sign(merged, legacy, key, 21) // 自检不过会抛 IllegalStateException
        val legacySchemes = ApkSignatures.detect(legacy)
        assertTrue("minSdk<24 必须同时有 v1", legacySchemes.v1)
        assertTrue("v2 必须存在", legacySchemes.v2)

        val modern = File(tmp.root, "verify-v2.apk")
        ApkSignerService.sign(merged, modern, key, 26)
        val modernSchemes = ApkSignatures.detect(modern)
        assertTrue("v2 必须存在", modernSchemes.v2)
        assertFalse("minSdk>=24 不写 v1", modernSchemes.v1)
    }

    // ------------------------------------------------------------------ 🔵6 功能模块警告

    private fun featureBundle(name: String = "feature.apks"): File = bundleOf(
        File(tmp.root, name),
        linkedMapOf(
            "splits/base-master.apk" to linkedMapOf(
                "AndroidManifest.xml" to Fixtures.baseManifest,
                "classes.dex" to dummy(64),
            ),
            "splits/feature1-master.apk" to linkedMapOf(
                "AndroidManifest.xml" to Fixtures.featureManifest,
                "classes.dex" to dummy(32),
                "res/layout/feature.xml" to dummy(8),
            ),
        ),
    )

    @Test
    fun `并进功能模块时结果里带明确警告`() {
        val service = service()
        val plan = service.plan(service.inspect(featureBundle()), ConvertOptions(includeFeatureSplits = true))
        assertEquals("功能模块必须真的进了合并列表", 1, plan.merging.count { it.kind == SplitKind.FEATURE })

        val result = service.convert(plan, File(tmp.root, "feature.apk")) {}
        assertTrue(
            "必须警告「模块资源/组件不生效」：${result.warnings}",
            result.warnings.any { it.contains("动态功能模块") },
        )
    }

    @Test
    fun `默认不并功能模块时没有那条警告`() {
        val service = service()
        val plan = service.plan(service.inspect(featureBundle("feature-skip.apks")), ConvertOptions())
        val result = service.convert(plan, File(tmp.root, "feature-skip.apk")) {}
        assertFalse(
            "没并模块就不该报这条警告：${result.warnings}",
            result.warnings.any { it.contains("动态功能模块") },
        )
    }
}
