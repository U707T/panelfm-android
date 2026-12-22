package com.u707t.panelfm.core.apk

import java.io.File

/**
 * 转换选项。
 *
 * @param abis ABI 白名单（`arm64-v8a` 这种目录名）；null = 全部保留
 * @param includeFeatureSplits 是否连动态功能模块一起并（默认不并：模块清单里的组件没法并进 base 清单）
 * @param deviceAbi 本机主 ABI（挑 `standalones/` 用）
 * @param deviceDensity 本机密度（挑 `standalones/` 用，0 = 未知）
 */
data class ConvertOptions(
    val abis: Set<String>? = null,
    val includeFeatureSplits: Boolean = false,
    val deviceAbi: String? = null,
    val deviceDensity: Int = 0,
)

/**
 * 转换计划。
 *
 * @param direct 非 null = 压缩包里本来就有完整单 APK（universal / 匹配本机的 standalone），
 *               直接取出来，不合并也不重签 —— 签名还是官方的，最省事也最安全
 * @param merging 要并进 base 的分包（ABI + 可选的功能模块）
 * @param skippedRes 密度 / 语言分包：内容是 `res/` + `resources.arsc`，没有资源表合并能力，并进去也用不上
 * @param skippedFeature 功能模块分包
 * @param skippedAbi 被 ABI 白名单过滤掉的原生库分包
 * @param unknownSplits 清单读不出来、分不清类型的条目（见 [ApkBundle.unreadableSplits]）。
 *                     它们**没有**参与合并，也不在 skipped* 里 —— 旧实现干脆不出现，于是
 *                     「转换出来的包缺功能」这件事在界面上完全无迹可查。这里如实列出，
 *                     提示文案（「清单读不出来已跳过」）留给 UI 决定，core 不做文案。
 */
data class ConvertPlan(
    val source: File,
    val direct: BundleApk?,
    val base: BundleApk?,
    val merging: List<BundleApk>,
    val skippedRes: List<BundleApk>,
    val skippedFeature: List<BundleApk>,
    val skippedAbi: List<BundleApk>,
    val keptAbis: Set<String>?,
    val unknownSplits: List<BundleApk> = emptyList(),
) {
    val needsMerge: Boolean get() = direct == null
}

object ApkPlanner {

    /**
     * 把动态功能模块并进主包时的固定警告（[ConvertPlan.merging] 里含 FEATURE 分包时给出）。
     *
     * 为什么警告而不是直接拒绝：core 是公共 API，合并 dex / assets 对「只缺代码」的模块确实有用；
     * 但 [ApkMerger] 会丢掉模块的 `res/`、`resources.arsc` 与清单声明 —— 模块的**资源与组件**
     * 在运行时全部失效，装上去「能启动但功能缺块」。UI 恒传 false，这条只影响直接调 core 的调用方。
     */
    const val FEATURE_SPLIT_MERGE_WARNING: String =
        "已把动态功能模块的代码并进主包，但模块的资源与清单组件不会生效（请确认目标设备不需要该模块）"

    /**
     * 制定转换计划。
     *
     * 「直接取出」有三种来源：
     *  1. `universal.apk`（本来就完整，签名是官方的）；
     *  2. ABI 匹配的 `standalones/`（官方预合并 + 官方签名）；
     *  3. **没有任何分包的外壳包**（2026-12-22 复核 🟡1）：APKPure 的「单 APK + OBB」`.xapk/.apkm`
     *     基本是这种形态 —— 里面就一个完整 APK。旧实现只认前两种，于是零分包也会进
     *     [ApkMerger]（丢掉 `META-INF` 签名文件）+ 重签，**官方签名被换成内置测试证书**，
     *     覆盖安装必然失败（用户得先卸载，游戏存档 / OBB 一起没）。
     *
     * 第 3 种的条件刻意保守，四条都成立才算：一个分包都没有、没有「清单读不出来」的条目、
     * base 清单可读、清单既没声明 `isSplitRequired` 也没有 `usesSplits`
     * （否则单独装 base 会被系统拒绝）。
     *
     * @throws IllegalStateException 没有基础包也没有可直接取出的单 APK
     */
    fun plan(bundle: ApkBundle, options: ConvertOptions): ConvertPlan {
        val standalone = ApkBundleReader.pickStandalone(
            bundle.standalones,
            options.deviceAbi,
            options.deviceDensity,
            requireAbiMatch = true,
        )
        val baseCandidate = bundle.base
        val singleApkShell = baseCandidate != null &&
            bundle.splits.isEmpty() &&
            bundle.unreadableSplits.isEmpty() &&
            baseCandidate.manifest?.let { !it.isSplitRequired && it.usesSplits.isEmpty() } == true
        val direct = bundle.universal ?: standalone ?: baseCandidate?.takeIf { singleApkShell }
        if (direct != null) {
            return ConvertPlan(
                source = bundle.file,
                direct = direct,
                base = null,
                merging = emptyList(),
                skippedRes = emptyList(),
                skippedFeature = emptyList(),
                skippedAbi = emptyList(),
                keptAbis = null,
                unknownSplits = bundle.unreadableSplits,
            )
        }
        val base = baseCandidate ?: error("找不到基础包（base.apk）")
        val merging = ArrayList<BundleApk>()
        val skippedRes = ArrayList<BundleApk>()
        val skippedFeature = ArrayList<BundleApk>()
        val skippedAbi = ArrayList<BundleApk>()
        for (split in bundle.splits) {
            when (split.kind) {
                SplitKind.ABI -> {
                    val folder = split.abiFolder
                    if (options.abis == null || folder == null || folder in options.abis) {
                        merging += split
                    } else {
                        skippedAbi += split
                    }
                }
                SplitKind.DENSITY, SplitKind.LANGUAGE -> skippedRes += split
                SplitKind.FEATURE, SplitKind.OTHER ->
                    if (options.includeFeatureSplits) merging += split else skippedFeature += split
            }
        }
        return ConvertPlan(
            source = bundle.file,
            direct = null,
            base = base,
            merging = merging,
            skippedRes = skippedRes,
            skippedFeature = skippedFeature,
            skippedAbi = skippedAbi,
            keptAbis = options.abis,
            unknownSplits = bundle.unreadableSplits,
        )
    }
}
