package com.u707t.panelfm.open

import java.io.File

/**
 * 「用其他应用打开」落盘时的文件名处理（纯函数，可单测）。
 *
 * 外部 App 给的 `DISPLAY_NAME` 不可信：可能带路径分隔符、控制字符、Windows 非法字符，
 * 甚至就是 `..`。这里统一清洗，并保证：
 *  - 不逃出 `cache/incoming`；
 *  - 长度可控（保留扩展名）；
 *  - 同名不覆盖（追加 ` (1)`、` (2)`）。
 */

private const val MAX_NAME_BYTES = 200
private const val MAX_EXTENSION_BYTES = 32

internal fun sanitizeIncomingName(raw: String): String {
    // 只取最后一段：既处理 `/` 也处理 Windows 的 `\`，再清洗非法字符。
    val base = raw.substringAfterLast('/').substringAfterLast('\\')
    val cleaned = base
        .replace(Regex("[\\x00-\\x1F<>:\"|?*]"), "_")
        .trim()
        .trimEnd('.')
    if (cleaned.isBlank() || cleaned == "." || cleaned == "..") {
        return "incoming-${System.currentTimeMillis()}"
    }
    val dot = cleaned.lastIndexOf('.')
    // 按 **UTF-8 字节** 截断，不是按字符数（审计 🔵6）：旧上限 120 个字符对 CJK 等于 360 字节，
    // 超过 ext4/多数文件系统的 NAME_MAX = 255 字节 → 121 个汉字的名字接收必失败（ENAMETOOLONG）。
    // 200 字节给扩展名和 ` (1)` 冲突后缀留出余量。
    val ext = if (dot > 0) truncateUtf8(cleaned.substring(dot), MAX_EXTENSION_BYTES) else ""
    val stem = if (dot > 0) cleaned.substring(0, dot) else cleaned
    val keep = (MAX_NAME_BYTES - ext.toByteArray(Charsets.UTF_8).size).coerceAtLeast(1)
    // 截断时保留扩展名：`very-long-name.pdf` 不能变成 `very-long-na`。
    return (truncateUtf8(stem, keep) + ext).ifBlank { "incoming-${System.currentTimeMillis()}" }
}

/** 按 UTF-8 字节上限截断，不切断代理对或多字节序列（截断后的字符串一定能编码回 ≤ maxBytes）。 */
private fun truncateUtf8(text: String, maxBytes: Int): String {
    if (maxBytes <= 0) return ""
    if (text.toByteArray(Charsets.UTF_8).size <= maxBytes) return text
    val out = StringBuilder(text.length)
    var used = 0
    var index = 0
    while (index < text.length) {
        val codePoint = text.codePointAt(index)
        val chunk = String(Character.toChars(codePoint))
        val bytes = chunk.toByteArray(Charsets.UTF_8).size
        if (used + bytes > maxBytes) break
        out.append(chunk)
        used += bytes
        index += Character.charCount(codePoint)
    }
    return out.toString()
}

internal fun uniqueIncomingTarget(dir: File, name: String): File {
    val first = File(dir, name)
    if (!first.exists()) return first
    val dot = name.lastIndexOf('.')
    val stem = if (dot > 0) name.substring(0, dot) else name
    val ext = if (dot > 0) name.substring(dot) else ""
    var i = 1
    while (true) {
        val candidate = File(dir, "$stem ($i)$ext")
        if (!candidate.exists()) return candidate
        i++
    }
}
