package com.u707t.panelfm.ui.preview

// ================================================================================================
// EPUB 条目读取的**纯逻辑**（无 Android / Compose 依赖，`EpubEntryTest` 直接锁）：
//  - mimeOfEntry：书本内文件 → MIME（原本在 EpubScreen.kt，挪出来才能被隔离 JVM 单测真正跑到）
//  - entryReadLimit / entryTooLarge：单条目上限与「确定超限」判定
//  - EntryRead：「读到 / 不存在 / 超限」三态
//
// 为什么要把「超限」和「不存在」分开：旧实现两者都返回 null → 一律 404，
// 一张 9 MB 的扫描图在 WebView 里就是**静默消失**（旁边文字还在，图没了，用户以为书坏了）。
// ================================================================================================

/** 默认条目上限（8 MB）：正文 / 样式 / 目录。 */
internal const val EPUB_MAX_ENTRY_BYTES = 8L * 1024 * 1024

/**
 * 图片条目的单独上限（12 MB）。
 *
 * 为什么不再用统一的 8 MB：扫描版 EPUB 的整页图常见 9–12 MB，按 8 MB 一刀切会让它们全部 404。
 *
 * 为什么是 12 MB 而不是更高（内存取舍，审计点名过 OOM 风险）：
 *  - 字节峰值 ≈ 3× 上限：`readBounded` 的 `ByteArrayOutputStream` 按倍增扩容（最坏 2×），
 *    再加一次 `toByteArray()` 拷贝（1×）。12 MB → 约 36 MB 活对象；
 *  - 之后 WebView 还要真正解码：4000×6000 的图按 ARGB_8888 就是 ~96 MB，**解码这一半控制不了**
 *    （WebView 不会按 CSS 宽度采样原图），所以字节侧只能少给一点；
 *  - 8 MB 会误杀正常扫描页，24 MB 首尾相加已经接近小内存机型的可用堆。
 * 结论：12 MB 是「扫描页能看」与「不把堆打满」的交点；再大请用户自己转成压缩过的图。
 */
internal const val EPUB_MAX_IMAGE_BYTES = 12L * 1024 * 1024

/** 书本内文件 → MIME（够用即可；渲染主要靠 WebView 自己按扩展名/内容判定） */
internal fun mimeOfEntry(path: String): String = when (path.substringAfterLast('.', "").lowercase()) {
    "xhtml", "html", "htm" -> "text/html"
    "css" -> "text/css"
    "xml", "ncx", "opf" -> "application/xml"
    "svg" -> "image/svg+xml"
    "png" -> "image/png"
    "jpg", "jpeg" -> "image/jpeg"
    "gif" -> "image/gif"
    "webp" -> "image/webp"
    "bmp" -> "image/bmp"
    "ttf" -> "font/ttf"
    "otf" -> "font/otf"
    "woff" -> "font/woff"
    "woff2" -> "font/woff2"
    else -> "application/octet-stream"
}

/**
 * 单个条目允许读多少字节（纯函数）：**图片放宽到 [imageMax]**，其余沿用 [defaultMax]。
 *
 * 判据复用 [mimeOfEntry]（同一个后缀表），避免出现「按后缀判图片」的两套规则。
 */
internal fun entryReadLimit(
    path: String,
    defaultMax: Long = EPUB_MAX_ENTRY_BYTES,
    imageMax: Long = EPUB_MAX_IMAGE_BYTES,
): Long = if (mimeOfEntry(path).startsWith("image/")) imageMax else defaultMax

/**
 * 「确定超限」判定（纯函数）。
 *
 * `sizeHint < 0`（gz 压缩条目 / 目录未知）**不预判** —— 交给运行时 `readBounded` 的上限，
 * 否则会把「大小未知」误判成「超限」（旧实现只比 `meta.size > max`，对 -1 完全跳过检查，
 * 那是另一个极端）。
 */
internal fun entryTooLarge(
    path: String,
    sizeHint: Long,
    defaultMax: Long = EPUB_MAX_ENTRY_BYTES,
    imageMax: Long = EPUB_MAX_IMAGE_BYTES,
): Boolean = sizeHint >= 0 && sizeHint > entryReadLimit(path, defaultMax, imageMax)

/** 上限的 MB 写法（向上取整：宁可说大一号，也不显示「0 MB」） */
internal fun entryLimitMb(limit: Long): Long = (limit + 1024 * 1024 - 1) / (1024 * 1024)

/**
 * 超限提示的主文案（纯函数）：**措辞跟着资源类型走**。
 *
 * 旧实现（第三轮）把文案写死成「图片超过 24 MB，已省略（正文不受影响）」——
 * 正文 / 样式条目超 8 MB 时，数字和结论都是错的（正文确实显示不出来，不是「不受影响」）。
 */
internal fun entryOverLimitMessage(
    path: String,
    defaultMax: Long = EPUB_MAX_ENTRY_BYTES,
    imageMax: Long = EPUB_MAX_IMAGE_BYTES,
): String {
    val mb = "${entryLimitMb(entryReadLimit(path, defaultMax, imageMax))} MB"
    return if (mimeOfEntry(path).startsWith("image/")) "图片超过 $mb，已省略" else "内容超过 $mb，无法显示"
}

/**
 * 同一本书里第 N 个超限资源的补充文案；第一个返回 null（主文案已经说明过了）。
 *
 * 为什么要计数：只提示第一个的话，后面再超限的图就是**静默破图** —— 用户看到的是一堆空白。
 */
internal fun entryOverLimitSuffix(overflowCount: Int): String? =
    if (overflowCount <= 1) null else "另有 ${overflowCount - 1} 个资源超过上限未加载"

/** 压缩包内条目的读取结果：**三态必须分开**（旧实现把「超限」也当「不存在」）。 */
internal sealed class EntryRead {
    /** 读到的内容 */
    internal class Read(val bytes: ByteArray) : EntryRead()

    /** 条目不存在 / 是目录 / stat 失败 */
    internal object Missing : EntryRead()

    /** 存在但超过上限（可提示用户，而不是当 404 静默丢掉） */
    internal object TooLarge : EntryRead()
}
