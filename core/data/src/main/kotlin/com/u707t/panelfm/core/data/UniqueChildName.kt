package com.u707t.panelfm.core.data

/**
 * 「同名时取一个不冲突的子名」的命名规则（纯函数，可单测）。
 *
 * 背景（2026-12-22 审计 🟡：`AppContainer.uniqueChild` 重名编号）：
 * 旧实现是 `"$baseName ($i)"`，于是重名时 `app.apk` 变成 `app.apk (1)` ——
 * 扩展名被挪到序号前面，**产物不再被识别**：APK 安装器 / 预览器 / 解压器都按最后一个 `.`
 * 之后判类型，`app.apk (1)` 的类型是 `apk (1)`。
 *
 * 现在的规则：把序号插在**扩展名之前** —— `app.apk` → `app (1).apk`；
 * 没有扩展名（目录、`README`、`.nomedia`）仍然保持 `dir (1)`。
 *
 * 放在 `core:data` 而不是 `core:common` / `core:vfs-api`：本文件不依赖 Android 也不需要
 * 模块间新依赖，放这里能让它跟任务记录的纯逻辑一起在隔离纯 JVM runner 里跑（本机没有 Android SDK）。
 */

/** 视为「扩展名」的最大长度：超过这个长度的尾段多半是名字的一部分（版本号 / 时间戳），不是类型后缀。 */
private const val MAX_EXTENSION_LENGTH = 10

/**
 * 第 [index] 个不冲突候选名：`name.ext` → `name (index).ext`，无扩展名 → `name (index)`。
 *
 * [index] 从 1 开始，与 MT「同名自动加 (1)(2)…」的行为一致。
 */
fun numberedChildName(baseName: String, index: Int): String {
    val ext = extensionOf(baseName) ?: return "$baseName ($index)"
    val stem = baseName.substring(0, baseName.length - ext.length)
    return "$stem ($index)$ext"
}

/**
 * 取「扩展名」（**带前导点**），判定不稳就返回 null（= 当成没有扩展名）。
 *
 * 判定条件，全部满足才算扩展名：
 *  1. 最后一个 `.` 不在首位 —— `.nomedia` / `.gitignore` 这类隐藏文件不是「空名 + 扩展名」；
 *  2. `.` 不在末尾 —— `name.` 视为无扩展名（否则会生成 `name (1).`）；
 *  3. 尾段非空、长度 ≤ [MAX_EXTENSION_LENGTH] —— `backup.2024-12-22` 这种不是类型后缀；
 *  4. 尾段不含路径分隔符 —— 防御性检查（正常文件名不该有，但 baseName 来自压缩包条目 / 外部名）。
 *
 * 多段扩展名按**最后一段**拆：`a.tar.gz` → `a.tar (1).gz`。仍然是可用文件（`.gz` 类型不变），
 * 比 `a.tar.gz (1)`（类型变成 `gz (1)`）好得多。
 */
private fun extensionOf(baseName: String): String? {
    val dot = baseName.lastIndexOf('.')
    if (dot <= 0 || dot == baseName.length - 1) return null
    val body = baseName.substring(dot + 1)
    if (body.isEmpty() || body.length > MAX_EXTENSION_LENGTH) return null
    if (body.any { it == '/' || it == '\\' }) return null
    return baseName.substring(dot)
}
