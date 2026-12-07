package com.u707t.panelfm.tools

import com.u707t.panelfm.core.common.Fmt
import com.u707t.panelfm.core.vfs.FileMetadata
import java.net.URLEncoder
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * 远程管理（内置只读 HTTP 共享）的 Web UI 渲染与静态资源。
 *
 * 设计约束（详见 `docs/REMOTE-WEB.md`）：
 *  - **服务端渲染优先**：目录页把文件名/大小/时间/链接直接写进 HTML，浏览器禁用 JS 也能浏览、进入目录、下载；
 *    `ui.js` 只做增强（筛选、DOM 内排序、跳转式排序链接的拦截），不改动数据来源。
 *  - **强 CSP、无内联脚本**：页面不引入外部字体/CDN/图标库；样式在 `/{token}/__panelfm/ui.css`，
 *    脚本在 `/{token}/__panelfm/ui.js`，均由服务端以 `text/css` / `text/javascript` 返回。
 *  - **不内联整目录 JSON**：目录行本身就是 DOM 数据（`data-name` / `data-size` / `data-time`），
 *    避免给几千项目录再复制一份 JSON；渲染行数有上限（[MAX_DIRECTORY_ROWS]），响应体大小因此有界。
 *  - **文件类型只看扩展名**：inline 预览白名单（图片 / PDF / 纯文本 / 音频 / 视频）之外的类型一律
 *    `Content-Disposition: attachment` + `application/octet-stream`，不信任 VFS 返回的 MIME。
 */
internal object RemoteUi {

    /** 与远程页面的 CSP 完全一致；不包含 `unsafe-inline` / `unsafe-eval` / 外部源。 */
    const val CSP = "default-src 'none'; style-src 'self'; script-src 'self'; img-src 'self' data:; " +
        "base-uri 'none'; form-action 'none'; frame-ancestors 'none'"

    /** 保留命名空间：`/{token}/__panelfm/` 只提供内置静态资源，不落到 VFS。 */
    const val ASSET_PREFIX = "/__panelfm/"

    /**
     * 单页最多渲染的目录项数。
     *
     * 目录可能是几千项；全量渲染 5000 行左右仍可滚动、筛选且响应体约 1~2 MB，是「可用」与
     * 「不把局域网当无限带宽」的折中。超过上限时页面会明确提示，且只对已渲染行做筛选/排序。
     */
    const val MAX_DIRECTORY_ROWS = 5000

    class Asset(val path: String, val contentType: String, val body: String)

    private val cssAsset = Asset(ASSET_PREFIX + "ui.css", "text/css; charset=utf-8", REMOTE_CSS)
    private val jsAsset = Asset(ASSET_PREFIX + "ui.js", "text/javascript; charset=utf-8", REMOTE_JS)

    /** 精确匹配保留资源路径；不认识的保留路径按 404 处理，不触碰 VFS。 */
    fun asset(path: String): Asset? = when (path) {
        cssAsset.path -> cssAsset
        jsAsset.path -> jsAsset
        else -> null
    }

    fun isReservedPath(path: String): Boolean =
        path == ASSET_PREFIX.trimEnd('/') || path.startsWith(ASSET_PREFIX)

    /** 目录页全文；`rows` 已排序并截断，`totalCount` 是过滤符号链接后的真实条目数。 */
    fun directoryPage(
        token: String,
        path: String,
        rows: List<FileMetadata>,
        totalCount: Int,
        sort: RemoteSort,
    ): String {
        val segments = path.split('/').filter { it.isNotEmpty() }
        val currentName = segments.lastOrNull() ?: "共享根目录"
        val escapedPath = escapeHtml(path)
        val rootHref = "/$token/"
        val baseHref = "/$token${urlEncodePath(path)}"

        fun sortHref(key: RemoteSortKey): String {
            val target = if (key == sort.key) (if (sort.descending) "asc" else "desc") else "asc"
            return "$baseHref?sort=${key.wire}&order=$target"
        }

        fun sortLink(key: RemoteSortKey, label: String): String {
            val active = key == sort.key
            val className = if (active) "sortbtn is-active" else "sortbtn"
            val aria = if (active) " aria-current=\"true\"" else ""
            val targetOrder = if (active) (if (sort.descending) "asc" else "desc") else "asc"
            return "<a class=\"$className\" href=\"${escapeHtml(sortHref(key))}\" data-sort-key=\"${key.wire}\"" +
                " data-order=\"$targetOrder\"$aria>$label</a>"
        }

        return buildString(1024) {
            append(pageOpen(token, "${escapeHtml(currentName)} · PanelFM 远程浏览", sort))
            append(appbar(token))
            append("<main class=\"shell\">")
            append("<nav class=\"crumbs\" aria-label=\"所在路径\"><ol>")
            if (segments.isEmpty()) {
                append("<li><span class=\"crumb-current\" aria-current=\"page\">").append(HOME_ICON).append("根目录</span></li>")
            } else {
                append("<li><a href=\"").append(escapeHtml(rootHref)).append("\">").append(HOME_ICON).append("根目录</a></li>")
                segments.forEachIndexed { index, segment ->
                    if (index == segments.lastIndex) {
                        append("<li><span class=\"crumb-current\" aria-current=\"page\">")
                            .append(escapeHtml(segment)).append("</span></li>")
                    } else {
                        val cumulative = "/" + segments.take(index + 1).joinToString("/")
                        append("<li><a href=\"/").append(escapeHtml(token)).append(urlEncodePath(cumulative))
                            .append("\">").append(escapeHtml(segment)).append("</a></li>")
                    }
                }
            }
            append("</ol></nav>")

            append("<div class=\"pagehead\"><div class=\"pagehead-main\"><h1>")
                .append(escapeHtml(currentName))
                .append("</h1><p class=\"path\" title=\"").append(escapedPath).append("\">")
                .append(escapedPath)
                .append("</p></div><p class=\"count\"><span id=\"count-visible\">")
                .append(rows.size)
                .append("</span> 项</p></div>")

            if (rows.isEmpty()) {
                append("<section class=\"card\" aria-label=\"文件列表\">")
                append("<div class=\"empty empty-dir\">")
                append("<span class=\"empty-icon\">")
                append("<svg class=\"icon\" viewBox=\"0 0 24 24\" aria-hidden=\"true\"><use href=\"#i-empty\"/></svg></span>")
                append("<p class=\"empty-title\">这个文件夹是空的</p>")
                append("<p class=\"empty-text\">只读共享只显示当前目录中的内容。</p>")
                append("</div></section>")
            } else {
                append("<section class=\"toolbar\" aria-label=\"浏览工具\">")
                append("<label class=\"search\" for=\"filter\">")
                append("<svg class=\"icon\" viewBox=\"0 0 24 24\" aria-hidden=\"true\"><use href=\"#i-search\"/></svg>")
                append("<input id=\"filter\" type=\"search\" placeholder=\"筛选当前目录\" autocomplete=\"off\" spellcheck=\"false\" aria-label=\"筛选当前目录\">")
                append("<button class=\"search-clear\" id=\"filter-clear\" type=\"button\" aria-label=\"清空筛选\" hidden>")
                append("<svg class=\"icon\" viewBox=\"0 0 24 24\" aria-hidden=\"true\"><use href=\"#i-close\"/></svg></button>")
                append("</label>")
                append("<div class=\"sortgroup\" role=\"group\" aria-label=\"排序方式\">")
                append(sortLink(RemoteSortKey.NAME, "名称"))
                append(sortLink(RemoteSortKey.SIZE, "大小"))
                append(sortLink(RemoteSortKey.TIME, "时间"))
                val directionTarget = if (sort.descending) "asc" else "desc"
                val directionLabel = if (sort.descending) "当前按降序排列，点击切换为升序" else "当前按升序排列，点击切换为降序"
                val directionHref = "$baseHref?sort=${sort.key.wire}&order=$directionTarget"
                append("<a class=\"sortdir\" href=\"").append(escapeHtml(directionHref))
                    .append("\" data-sort-key=\"").append(sort.key.wire)
                    .append("\" data-order=\"").append(directionTarget)
                    .append("\" aria-label=\"").append(directionLabel).append("\" title=\"").append(directionLabel).append("\">")
                    .append(if (sort.descending) DOWN_ICON else UP_ICON)
                    .append("</a></div></section>")

                append("<section class=\"card\" aria-label=\"文件列表\">")
                append("<table class=\"files\" id=\"files\"><caption class=\"sr-only\">当前目录内容</caption>")
                append("<colgroup><col class=\"col-name\"><col class=\"col-size\"><col class=\"col-time\"><col class=\"col-act\"></colgroup>")
                append("<thead><tr>")
                append("<th scope=\"col\" class=\"c-name\" data-col=\"name\" aria-sort=\"").append(sort.aria).append("\">")
                append(headerLink("name", "名称", sortHref(RemoteSortKey.NAME), sort))
                append("</th>")
                append("<th scope=\"col\" class=\"c-size\" data-col=\"size\" aria-sort=\"").append(if (sort.key == RemoteSortKey.SIZE) sort.aria else "none").append("\">")
                append(headerLink("size", "大小", sortHref(RemoteSortKey.SIZE), sort))
                append("</th>")
                append("<th scope=\"col\" class=\"c-time\" data-col=\"time\" aria-sort=\"").append(if (sort.key == RemoteSortKey.TIME) sort.aria else "none").append("\">")
                append(headerLink("time", "修改时间", sortHref(RemoteSortKey.TIME), sort))
                append("</th>")
                append("<th scope=\"col\" class=\"c-act\"><span class=\"sr-only\">操作</span></th>")
                append("</tr></thead><tbody id=\"files-body\">")

                rows.forEach { item -> append(entryRow(token, path, item)) }

                append("</tbody></table>")

                append("<div class=\"empty empty-filter\" id=\"empty-match\" hidden>")
                append("<span class=\"empty-icon\"><svg class=\"icon\" viewBox=\"0 0 24 24\" aria-hidden=\"true\"><use href=\"#i-search\"/></svg></span>")
                append("<p class=\"empty-title\">没有匹配的项目</p>")
                append("<p class=\"empty-text\">换个关键词试试，或清空筛选。</p>")
                append("<button class=\"link-btn\" id=\"empty-reset\" type=\"button\">清空筛选</button></div>")

                if (totalCount > rows.size) {
                    append("<div class=\"notice\" role=\"status\"><svg class=\"icon\" viewBox=\"0 0 24 24\" aria-hidden=\"true\"><use href=\"#i-info\"/></svg>")
                    append("<span>目录项较多，仅显示前 ").append(rows.size).append(" 项（共 ").append(totalCount)
                    append(" 项）；筛选与排序只作用于已显示项。</span></div>")
                }

                append("</section>")
            }
            append(footer())
            append("</main>")
            append(SPRITE)
            append("</body></html>")
        }
    }

    /** 授权路径不可用时的错误页（401/403 之外的读取失败、路径不存在、存储断开）。 */
    fun errorPage(token: String, path: String, title: String, message: String): String = buildString(512) {
        append(pageOpen(token, "${escapeHtml(title)} · PanelFM 远程浏览", null))
        append(appbar(token))
        append("<main class=\"shell state-shell\"><div class=\"state-card\">")
        append("<span class=\"state-icon\"><svg class=\"icon\" viewBox=\"0 0 24 24\" aria-hidden=\"true\"><use href=\"#i-alert\"/></svg></span>")
        append("<p class=\"state-kicker\">远程浏览 · 只读共享</p>")
        append("<h1>").append(escapeHtml(title)).append("</h1>")
        append("<p class=\"state-text\">").append(escapeHtml(message)).append("</p>")
        append("<p class=\"state-path\" title=\"").append(escapeHtml(path)).append("\">").append(escapeHtml(path)).append("</p>")
        append("<a class=\"btn btn-primary\" href=\"/").append(escapeHtml(token)).append("/\">返回共享根目录</a>")
        append("</div>")
        append(footer())
        append("</main>")
        append(SPRITE)
        append("</body></html>")
    }

    private fun headerLink(col: String, label: String, href: String, sort: RemoteSort): String {
        val active = sort.key.wire == col
        val icon = when {
            !active -> "i-sort"
            sort.descending -> "i-arrow-down"
            else -> "i-arrow-up"
        }
        val targetOrder = if (active) (if (sort.descending) "asc" else "desc") else "asc"
        val aria = if (active) " aria-current=\"true\"" else ""
        return "<a class=\"th-sort\" href=\"${escapeHtml(href)}\" data-sort-key=\"$col\" data-order=\"$targetOrder\"$aria>" +
            escapeHtml(label) +
            "<svg class=\"icon\" viewBox=\"0 0 24 24\" aria-hidden=\"true\"><use href=\"#$icon\"/></svg></a>"
    }

    private fun entryRow(token: String, path: String, item: FileMetadata): String {
        val isDirectory = item.isDirectory
        val directorySuffix = if (isDirectory) "/" else ""
        val relative = path.trimEnd('/') + "/" + item.name + directorySuffix
        val href = "/$token${urlEncodePath(relative)}"
        val kind = kindOf(item)
        val name = escapeHtml(item.name)
        val sizeText = if (!isDirectory && item.size >= 0) escapeHtml(Fmt.size(item.size)) else ""
        val timeText = if (item.lastModified > 0) escapeHtml(formatRemoteTime(item.lastModified)) else ""
        val previewable = !isDirectory && previewContentType(item.name) != null
        return buildString(512) {
            append("<tr data-name=\"").append(name)
                .append("\" data-dir=\"").append(if (isDirectory) "1" else "0")
                .append("\" data-size=\"").append(item.size)
                .append("\" data-time=\"").append(item.lastModified)
                .append("\" data-kind=\"").append(kind.cssClass).append("\">")
            append("<td class=\"c-name\"><a class=\"file-link\" href=\"").append(escapeHtml(href)).append("\"")
            if (!isDirectory) {
                val title = if (previewable) "预览" else "下载"
                append(" title=\"").append(title).append(" ").append(name).append("\"")
            }
            append("><span class=\"ficon ").append(kind.cssClass).append("\" aria-hidden=\"true\">")
            append("<svg class=\"icon\" viewBox=\"0 0 24 24\"><use href=\"#").append(kind.iconId).append("\"/></svg></span>")
            append("<span class=\"fname\">").append(name)
            if (isDirectory) append("<span class=\"slash\">/</span>")
            append("</span></a></td>")
            append("<td class=\"c-size\">").append(sizeText).append("</td>")
            append("<td class=\"c-time\">").append(timeText).append("</td>")
            append("<td class=\"c-act\">")
            if (isDirectory) {
                append("<a class=\"row-action\" href=\"").append(escapeHtml(href))
                    .append("\" aria-label=\"打开 ").append(name).append("\" title=\"打开\">")
                append("<svg class=\"icon\" viewBox=\"0 0 24 24\" aria-hidden=\"true\"><use href=\"#i-chevron\"/></svg></a>")
            } else {
                val downloadHref = href + "?download=1"
                append("<a class=\"row-action\" href=\"").append(escapeHtml(downloadHref))
                    .append("\" download aria-label=\"下载 ").append(name).append("\" title=\"下载\">")
                append("<svg class=\"icon\" viewBox=\"0 0 24 24\" aria-hidden=\"true\"><use href=\"#i-download\"/></svg></a>")
            }
            append("</td></tr>")
        }
    }

    private fun pageOpen(token: String, title: String, sort: RemoteSort?): String = buildString(512) {
        append("<!doctype html><html lang=\"zh-CN\"")
        if (sort != null) {
            append(" data-sort=\"").append(sort.key.wire).append("\" data-order=\"")
                .append(if (sort.descending) "desc" else "asc").append("\"")
        }
        append("><head><meta charset=\"utf-8\">")
        append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">")
        append("<meta name=\"color-scheme\" content=\"light dark\">")
        append("<meta name=\"theme-color\" content=\"#ffffff\" media=\"(prefers-color-scheme: light)\">")
        append("<meta name=\"theme-color\" content=\"#1b1b1b\" media=\"(prefers-color-scheme: dark)\">")
        append("<title>").append(title).append("</title>")
        // 内联 data: favicon：避免浏览器向「不带 token 的 /favicon.ico」发请求（那会被 403 拒绝）。
        append("<link rel=\"icon\" href=\"data:image/svg+xml,%3Csvg%20xmlns='http://www.w3.org/2000/svg'%20viewBox='0%200%2024%2024'%3E")
        append("%3Crect%20width='24'%20height='24'%20rx='6'%20fill='%231976d2'/%3E")
        append("%3Crect%20x='5'%20y='6'%20width='6'%20height='12'%20rx='1.5'%20fill='white'/%3E")
        append("%3Crect%20x='13'%20y='6'%20width='6'%20height='12'%20rx='1.5'%20fill='white'/%3E%3C/svg%3E\">")
        append("<link rel=\"stylesheet\" href=\"/").append(escapeHtml(token)).append(cssAsset.path).append("\">")
        append("<script src=\"/").append(escapeHtml(token)).append(jsAsset.path).append("\" defer></script>")
        append("</head><body>")
    }

    private fun appbar(token: String): String = buildString(256) {
        append("<header class=\"appbar\"><a class=\"brand\" href=\"/").append(escapeHtml(token))
        append("/\" aria-label=\"PanelFM 共享根目录\"><span class=\"brand-mark\" aria-hidden=\"true\">")
        append("<svg class=\"icon\" viewBox=\"0 0 24 24\"><use href=\"#i-logo\"/></svg></span>")
        append("<span class=\"brand-name\">PanelFM</span>")
        append("<span class=\"brand-sep\" aria-hidden=\"true\"></span>")
        append("<span class=\"brand-sub\">远程浏览</span></a>")
        append("<span class=\"appbar-note\">只读共享</span></header>")
    }

    private fun footer(): String =
        "<footer class=\"foot\"><span>PanelFM · 远程浏览</span><span>只读共享 · 仅限可信网络</span></footer>"

    private const val HOME_ICON =
        "<svg class=\"icon\" viewBox=\"0 0 24 24\" aria-hidden=\"true\"><use href=\"#i-home\"/></svg>"
    private const val UP_ICON =
        "<svg class=\"icon\" viewBox=\"0 0 24 24\" aria-hidden=\"true\"><use href=\"#i-arrow-up\"/></svg>"
    private const val DOWN_ICON =
        "<svg class=\"icon\" viewBox=\"0 0 24 24\" aria-hidden=\"true\"><use href=\"#i-arrow-down\"/></svg>"
}

// ---------------------------------------------------------------------------
// 排序 / 查询参数：目录页的「无 JS 回退」由服务端参与排序，筛选只在浏览器端做
// ---------------------------------------------------------------------------

internal enum class RemoteSortKey(val wire: String) {
    NAME("name"),
    SIZE("size"),
    TIME("time");

    companion object {
        fun parse(raw: String?): RemoteSortKey = entries.firstOrNull { it.wire == raw } ?: NAME
    }
}

internal data class RemoteSort(
    val key: RemoteSortKey = RemoteSortKey.NAME,
    val descending: Boolean = false,
) {
    /** `aria-sort` 的合法取值。 */
    val aria: String get() = if (descending) "descending" else "ascending"
}

/** 解析 `?sort=name|size|time&order=asc|desc`；未知值一律回落到名称升序，不抛异常。 */
internal fun parseRemoteSort(query: String?): RemoteSort {
    if (query.isNullOrEmpty()) return RemoteSort()
    var sortKey: String? = null
    var order: String? = null
    query.split('&').forEach { pair ->
        val separator = pair.indexOf('=')
        if (separator <= 0) return@forEach
        when (pair.substring(0, separator)) {
            "sort" -> if (sortKey == null) sortKey = pair.substring(separator + 1)
            "order" -> if (order == null) order = pair.substring(separator + 1)
        }
    }
    return RemoteSort(RemoteSortKey.parse(sortKey), order == "desc")
}

/** `?download=1`（也接受 `?download` / `?download=true`）强制附件下载。 */
internal fun hasRemoteDownloadFlag(query: String?): Boolean {
    if (query.isNullOrEmpty()) return false
    return query.split('&').any { pair ->
        val separator = pair.indexOf('=')
        val key = if (separator < 0) pair else pair.substring(0, separator)
        if (key != "download") return@any false
        val value = if (separator < 0) "" else pair.substring(separator + 1)
        value.isEmpty() || value == "1" || value == "true"
    }
}

/** 过滤符号链接后排序并截断，保证单页渲染量有界（行数 + 名称总字符数双上限）。 */
internal fun remoteDirectoryRows(items: List<FileMetadata>, sort: RemoteSort): List<FileMetadata> {
    val sorted = sortRemoteEntries(items, sort)
    val rows = ArrayList<FileMetadata>(minOf(sorted.size, RemoteUi.MAX_DIRECTORY_ROWS))
    var budget = MAX_DIRECTORY_NAME_CHARS
    for (item in sorted) {
        if (rows.size >= RemoteUi.MAX_DIRECTORY_ROWS) break
        // 名称长度预算防止异常 VFS 返回超长文件名时把响应体撑爆（正常目录远达不到）。
        val cost = item.name.length + 24
        if (rows.isNotEmpty() && cost > budget) break
        budget -= cost
        rows.add(item)
    }
    return rows
}

/** 目录页文件名（含 HTML 转义前的原始字符）总预算；5000 行 × 数十字符的常见目录远低于此值。 */
private const val MAX_DIRECTORY_NAME_CHARS = 1_000_000

internal fun sortRemoteEntries(items: List<FileMetadata>, sort: RemoteSort): List<FileMetadata> {
    val directoryFirst = Comparator<FileMetadata> { a, b ->
        when {
            a.isDirectory == b.isDirectory -> 0
            a.isDirectory -> -1
            else -> 1
        }
    }
    val name = Comparator<FileMetadata> { a, b -> compareRemoteNames(a.name, b.name) }
    val primary = Comparator<FileMetadata> { a, b ->
        when (sort.key) {
            RemoteSortKey.NAME -> if (sort.descending) name.compare(b, a) else name.compare(a, b)
            RemoteSortKey.SIZE -> compareMissingLast(a.size, b.size, sort.descending)
            RemoteSortKey.TIME -> compareMissingLast(a.lastModified, b.lastModified, sort.descending)
        }
    }
    return items.sortedWith(directoryFirst.thenComparing(primary).thenComparing(name))
}

/** 未知大小/时间（负数）永远排在有值项之后，不受升/降序影响。 */
private fun compareMissingLast(a: Long, b: Long, descending: Boolean): Int = when {
    a < 0 && b < 0 -> 0
    a < 0 -> 1
    b < 0 -> -1
    descending -> b.compareTo(a)
    else -> a.compareTo(b)
}

/**
 * 名称比较：大小写不敏感 + 数字按数值（`file2` 排在 `file10` 前）。
 * `ui.js` 里是同一条逐字符算法，保证「点击表头排序」与「无 JS 刷新排序」结果一致。
 */
internal fun compareRemoteNames(a: String, b: String): Int {
    var i = 0
    var j = 0
    while (i < a.length && j < b.length) {
        val ca = a[i]
        val cb = b[j]
        if (ca.isDigit() && cb.isDigit()) {
            var endA = i
            while (endA < a.length && a[endA].isDigit()) endA++
            var endB = j
            while (endB < b.length && b[endB].isDigit()) endB++
            val digitsA = a.substring(i, endA).trimStart('0').ifEmpty { "0" }
            val digitsB = b.substring(j, endB).trimStart('0').ifEmpty { "0" }
            if (digitsA.length != digitsB.length) return digitsA.length - digitsB.length
            val numeric = digitsA.compareTo(digitsB)
            if (numeric != 0) return numeric
            i = endA
            j = endB
        } else {
            val lowerA = ca.lowercaseChar()
            val lowerB = cb.lowercaseChar()
            if (lowerA != lowerB) return lowerA.compareTo(lowerB)
            i++
            j++
        }
    }
    return (a.length - i) - (b.length - j)
}

// ---------------------------------------------------------------------------
// 文件类型 / inline 预览白名单
// ---------------------------------------------------------------------------

internal enum class RemoteFileKind(val iconId: String, val cssClass: String) {
    FOLDER("i-folder", "k-folder"),
    IMAGE("i-image", "k-image"),
    VIDEO("i-video", "k-video"),
    AUDIO("i-audio", "k-audio"),
    ARCHIVE("i-archive", "k-archive"),
    DOCUMENT("i-doc", "k-doc"),
    CODE("i-code", "k-code"),
    APK("i-apk", "k-apk"),
    DATABASE("i-db", "k-db"),
    OTHER("i-file", "k-other"),
}

internal fun kindOf(item: FileMetadata): RemoteFileKind {
    if (item.isDirectory) return RemoteFileKind.FOLDER
    return when (item.extension) {
        "png", "jpg", "jpeg", "gif", "webp", "bmp", "avif", "ico", "heic", "heif", "svg" -> RemoteFileKind.IMAGE
        "mp4", "m4v", "mkv", "webm", "mov", "avi", "wmv", "flv", "3gp", "ts" -> RemoteFileKind.VIDEO
        "mp3", "m4a", "aac", "ogg", "oga", "wav", "flac", "opus", "wma", "amr", "mid", "midi" -> RemoteFileKind.AUDIO
        "zip", "rar", "7z", "tar", "gz", "bz2", "xz", "tgz", "tbz", "txz", "zst", "lz4", "cab", "iso" -> RemoteFileKind.ARCHIVE
        "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "odt", "ods", "odp", "rtf", "epub", "txt", "md", "markdown", "log", "csv", "tsv" -> RemoteFileKind.DOCUMENT
        "kt", "kts", "java", "js", "mjs", "cjs", "ts", "tsx", "jsx", "py", "rb", "go", "rs", "c", "h", "cpp", "hpp", "cs", "php", "swift", "sh", "bash", "zsh", "ps1", "bat", "cmd", "html", "htm", "css", "scss", "less", "json", "xml", "yml", "yaml", "toml", "ini", "cfg", "conf", "lua", "pl", "r", "sql" -> RemoteFileKind.CODE
        "apk", "apks", "aab", "xapk" -> RemoteFileKind.APK
        "db", "sqlite", "sqlite3", "mdb", "realm" -> RemoteFileKind.DATABASE
        else -> RemoteFileKind.OTHER
    }
}

/**
 * inline 预览白名单（只按扩展名判断，忽略 VFS 的 mimeType）：
 *  - 图片：光栅格式，**不含 SVG**（SVG 可携带脚本，强制下载）；
 *  - PDF：浏览器内置阅读器；
 *  - 纯文本：仅无害的纯文本扩展名，统一 `text/plain`（HTML/XML/JS 等脚本/标记类型不进入白名单）；
 *  - 音频 / 视频：常见容器格式。
 *
 * 其余一律 `application/octet-stream` + `attachment`，与旧行为一致。
 */
internal fun previewContentType(name: String): String? =
    when (name.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "bmp" -> "image/bmp"
        "avif" -> "image/avif"
        "ico" -> "image/x-icon"
        "heic" -> "image/heic"
        "heif" -> "image/heif"
        "pdf" -> "application/pdf"
        "txt", "log", "md", "markdown", "csv", "tsv", "ini", "cfg", "conf", "yaml", "yml" ->
            "text/plain; charset=utf-8"
        "mp3" -> "audio/mpeg"
        "m4a" -> "audio/mp4"
        "aac" -> "audio/aac"
        "ogg", "oga" -> "audio/ogg"
        "wav" -> "audio/wav"
        "flac" -> "audio/flac"
        "opus" -> "audio/opus"
        "mp4", "m4v" -> "video/mp4"
        "webm" -> "video/webm"
        "ogv" -> "video/ogg"
        "mov" -> "video/quicktime"
        else -> null
    }

/**
 * 构造 `Content-Disposition`。
 *
 * 文件名同时给 ASCII 回退与 RFC 5987 `filename*`；控制字符/引号在回退中被替换，
 * `filename*` 对所有非 attr-char 字节做百分号编码 —— 因此文件名里的 CR/LF 不可能注入响应头。
 */
internal fun remoteContentDisposition(name: String, inline: Boolean): String {
    val headerName = name.take(180)
    val fallback = buildString(headerName.length) {
        headerName.forEach { ch ->
            if (ch.code in 32..126 && ch != '"' && ch != '\\') append(ch) else append('_')
        }
    }.ifEmpty { "download" }
    return (if (inline) "inline" else "attachment") +
        "; filename=\"" + fallback + "\"; filename*=UTF-8''" + rfc5987(headerName)
}

private fun rfc5987(value: String): String {
    val hex = "0123456789ABCDEF"
    return buildString(value.length * 3) {
        for (byte in value.toByteArray(Charsets.UTF_8)) {
            val code = byte.toInt() and 0xFF
            val safe = code in 'A'.code..'Z'.code || code in 'a'.code..'z'.code ||
                code in '0'.code..'9'.code || code == '-'.code || code == '.'.code ||
                code == '_'.code || code == '~'.code
            if (safe) append(code.toChar()) else {
                append('%').append(hex[code shr 4]).append(hex[code and 0x0F])
            }
        }
    }
}

/** MT 列表同款时间：`yy-MM-dd HH:mm`（Web 端固定此格式；秒级精度对本场景无价值）。 */
private val remoteTimeFormat = DateTimeFormatter.ofPattern("yy-MM-dd HH:mm", Locale.ROOT)

internal fun formatRemoteTime(epochMs: Long): String =
    if (epochMs <= 0) "" else remoteTimeFormat.format(Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()))

// ---------------------------------------------------------------------------
// HTML / URL 转义（安全关键：所有文件名、路径都必须先过这里）
// ---------------------------------------------------------------------------

internal fun escapeHtml(s: String): String = s.replace("&", "&amp;").replace("<", "&lt;")
    .replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")

internal fun urlEncodePath(path: String): String = path.split('/').joinToString("/") {
    URLEncoder.encode(it, "UTF-8").replace("+", "%20")
}

// ---------------------------------------------------------------------------
// 内联 SVG 雪碧图（无外部图标库/CDN；行内只放 <use>，控制每行体积）
// ---------------------------------------------------------------------------

private const val SPRITE = """<svg class="sprite" xmlns="http://www.w3.org/2000/svg" aria-hidden="true" focusable="false">
<symbol id="i-logo" viewBox="0 0 24 24"><rect x="3.5" y="5" width="7" height="14" rx="1.8"/><rect x="13.5" y="5" width="7" height="14" rx="1.8"/></symbol>
<symbol id="i-home" viewBox="0 0 24 24"><path d="M4 10.5 12 4l8 6.5"/><path d="M6.5 9.8V19a1 1 0 0 0 1 1h9a1 1 0 0 0 1-1V9.8"/></symbol>
<symbol id="i-folder" viewBox="0 0 24 24"><path d="M3.5 8a2 2 0 0 1 2-2h3.1l1.9 2.2h8a2 2 0 0 1 2 2V17a2 2 0 0 1-2 2h-13a2 2 0 0 1-2-2z"/></symbol>
<symbol id="i-image" viewBox="0 0 24 24"><rect x="3.5" y="4.5" width="17" height="15" rx="2.5"/><circle cx="8.8" cy="9.6" r="1.5"/><path d="M4.5 17.2l4.2-4a1.9 1.9 0 0 1 2.6 0l3.9 3.7 1.6-1.5a1.9 1.9 0 0 1 2.6 0l1.1 1"/></symbol>
<symbol id="i-video" viewBox="0 0 24 24"><rect x="3.5" y="5" width="17" height="14" rx="2.5"/><path d="M10 9.3v5.4l4.5-2.7z" fill="currentColor" stroke="none"/></symbol>
<symbol id="i-audio" viewBox="0 0 24 24"><path d="M9 17.5V7.2l9-1.7v10"/><circle cx="6.7" cy="17.8" r="2.4"/><circle cx="15.7" cy="15.5" r="2.4"/></symbol>
<symbol id="i-archive" viewBox="0 0 24 24"><rect x="4" y="3.5" width="16" height="17" rx="2.2"/><path d="M9 3.8v3.4h6V3.8"/><path d="M12 7.2v4.6"/><path d="M10.4 11.8h3.2v2.8h-3.2z"/></symbol>
<symbol id="i-doc" viewBox="0 0 24 24"><path d="M6.5 3.5h7l4 4V20a.6.6 0 0 1-.6.6H7.1a.6.6 0 0 1-.6-.6z"/><path d="M13.5 3.5V8h4"/><path d="M9 12h6M9 15.2h6M9 18.4h3.8"/></symbol>
<symbol id="i-code" viewBox="0 0 24 24"><path d="M9 7.8 4.8 12 9 16.2"/><path d="M15 7.8 19.2 12 15 16.2"/></symbol>
<symbol id="i-apk" viewBox="0 0 24 24"><path d="M7 11.2a5 5 0 0 1 10 0v4.9a1.9 1.9 0 0 1-1.9 1.9H8.9A1.9 1.9 0 0 1 7 16.1z"/><path d="M8.5 7.2 7 5M15.5 7.2 17 5"/><circle cx="9.9" cy="10.8" r=".7" fill="currentColor" stroke="none"/><circle cx="14.1" cy="10.8" r=".7" fill="currentColor" stroke="none"/></symbol>
<symbol id="i-db" viewBox="0 0 24 24"><ellipse cx="12" cy="6" rx="7" ry="2.6"/><path d="M5 6v12c0 1.4 3.1 2.6 7 2.6s7-1.2 7-2.6V6"/><path d="M5 12c0 1.4 3.1 2.6 7 2.6s7-1.2 7-2.6"/></symbol>
<symbol id="i-file" viewBox="0 0 24 24"><path d="M7 3.5h7l4 4V20a.6.6 0 0 1-.6.6H7.6A.6.6 0 0 1 7 20z"/><path d="M14 3.5V8h4"/></symbol>
<symbol id="i-search" viewBox="0 0 24 24"><circle cx="10.8" cy="10.8" r="5.8"/><path d="M15.2 15.2 20 20"/></symbol>
<symbol id="i-close" viewBox="0 0 24 24"><path d="M6.5 6.5l11 11M17.5 6.5l-11 11"/></symbol>
<symbol id="i-download" viewBox="0 0 24 24"><path d="M12 3.8v10.4M7.6 10.2 12 14.6l4.4-4.4"/><path d="M4.8 15.6v2.9a1.4 1.4 0 0 0 1.4 1.4h11.6a1.4 1.4 0 0 0 1.4-1.4v-2.9"/></symbol>
<symbol id="i-chevron" viewBox="0 0 24 24"><path d="M9.5 6l6 6-6 6"/></symbol>
<symbol id="i-arrow-up" viewBox="0 0 24 24"><path d="M12 19V5.5M6.2 11.3 12 5.5l5.8 5.8"/></symbol>
<symbol id="i-arrow-down" viewBox="0 0 24 24"><path d="M12 5v13.5M6.2 12.7 12 18.5l5.8-5.8"/></symbol>
<symbol id="i-sort" viewBox="0 0 24 24"><path d="M8 9.4 12 5.4l4 4"/><path d="M8 14.6l4 4 4-4"/></symbol>
<symbol id="i-empty" viewBox="0 0 24 24"><path d="M3.5 8a2 2 0 0 1 2-2h3.1l1.9 2.2h8a2 2 0 0 1 2 2V17a2 2 0 0 1-2 2h-13a2 2 0 0 1-2-2z"/><path d="M9.2 13.6h5.6"/></symbol>
<symbol id="i-alert" viewBox="0 0 24 24"><path d="M12 4 3.6 19h16.8z"/><path d="M12 9.4v4.2"/><circle cx="12" cy="16.7" r=".8" fill="currentColor" stroke="none"/></symbol>
<symbol id="i-info" viewBox="0 0 24 24"><circle cx="12" cy="12" r="8.2"/><path d="M12 11v5.2"/><circle cx="12" cy="7.8" r=".8" fill="currentColor" stroke="none"/></symbol>
</svg>"""

// ---------------------------------------------------------------------------
// 样式 / 脚本（作为字符串资源随服务端下发；CSP 只允许 same-origin）
// ---------------------------------------------------------------------------

private val REMOTE_CSS = """
:root {
  color-scheme: light dark;
  --bg: #f7f7f7;
  --surface: #ffffff;
  --surface-2: #f2f2f2;
  --surface-3: #ececec;
  --text: rgba(0, 0, 0, .93);
  --text-2: rgba(0, 0, 0, .60);
  --text-3: rgba(0, 0, 0, .42);
  --line: #e0e0e0;
  --line-soft: #ececec;
  --line-strong: #bbbbbb;
  --accent: #1976d2;
  --accent-soft: rgba(25, 118, 210, .08);
  --accent-soft-2: rgba(25, 118, 210, .14);
  --on-accent: #ffffff;
  --danger: #d93025;
  --row-hover: #f7f7f7;
  --row-active: #f2f2f2;
  --icon-folder: #1976d2;
  --icon-image: #43a047;
  --icon-video: #e53935;
  --icon-audio: #8e24aa;
  --icon-archive: #fb8c00;
  --icon-doc: #546e7a;
  --icon-code: #1e88e5;
  --icon-apk: #00a152;
  --icon-db: #00897b;
  --icon-other: #607d8b;
  --radius: 14px;
  --radius-sm: 10px;
  --font: -apple-system, BlinkMacSystemFont, "Segoe UI", "Noto Sans SC", "PingFang SC", "Microsoft YaHei", sans-serif;
  --mono: ui-monospace, SFMono-Regular, "Cascadia Mono", "JetBrains Mono", Consolas, "Liberation Mono", monospace;
}
@media (prefers-color-scheme: dark) {
  :root {
    --bg: #121212;
    --surface: #1b1b1b;
    --surface-2: #212121;
    --surface-3: #262626;
    --text: #d0d0d0;
    --text-2: rgba(196, 196, 196, .66);
    --text-3: rgba(196, 196, 196, .44);
    --line: #3a3a3a;
    --line-soft: #262626;
    --line-strong: #505050;
    --accent: #42a5f5;
    --accent-soft: rgba(66, 165, 245, .12);
    --accent-soft-2: rgba(66, 165, 245, .22);
    --on-accent: #08203f;
    --danger: #ff6b5f;
    --row-hover: #212121;
    --row-active: #262626;
    --icon-folder: #42a5f5;
    --icon-image: #66bb6a;
    --icon-video: #ef5350;
    --icon-audio: #ab47bc;
    --icon-archive: #ffa726;
    --icon-doc: #90a4ae;
    --icon-code: #42a5f5;
    --icon-apk: #69f0ae;
    --icon-db: #4db6ac;
    --icon-other: #78909c;
  }
}
* { box-sizing: border-box; }
html { -webkit-text-size-adjust: 100%; }
body {
  margin: 0;
  background: var(--bg);
  color: var(--text);
  font: 14px/1.5 var(--font);
  -webkit-font-smoothing: antialiased;
}
@media (prefers-reduced-motion: reduce) {
  *, *::before, *::after { transition-duration: .01ms !important; animation-duration: .01ms !important; }
}
a { color: var(--accent); text-decoration: none; }
.icon {
  width: 18px;
  height: 18px;
  flex: none;
  fill: none;
  stroke: currentColor;
  stroke-width: 1.7;
  stroke-linecap: round;
  stroke-linejoin: round;
}
.sr-only {
  position: absolute;
  width: 1px;
  height: 1px;
  padding: 0;
  margin: -1px;
  overflow: hidden;
  clip: rect(0 0 0 0);
  white-space: nowrap;
  border: 0;
}
.sprite { position: absolute; width: 0; height: 0; overflow: hidden; }
:focus-visible { outline: 2px solid var(--accent); outline-offset: 2px; border-radius: 6px; }
.skip-link {
  position: absolute;
  left: 12px;
  top: -48px;
  z-index: 20;
  padding: 8px 12px;
  background: var(--surface);
  border: 1px solid var(--line-strong);
  border-radius: 8px;
  color: var(--text);
  font-size: 13px;
  transition: top .12s ease;
}
.skip-link:focus { top: 10px; }
.appbar {
  position: sticky;
  top: 0;
  z-index: 10;
  display: flex;
  align-items: center;
  gap: 10px;
  height: 56px;
  padding: 0 24px;
  background: var(--surface);
  border-bottom: 1px solid var(--line);
}
.brand { display: flex; align-items: center; gap: 9px; min-width: 0; color: var(--text); }
.brand-mark {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 24px;
  height: 24px;
  border-radius: 7px;
  background: var(--accent);
  color: var(--on-accent);
}
.brand-mark .icon { width: 15px; height: 15px; stroke-width: 1.9; }
.brand-name { font-size: 14.5px; font-weight: 650; letter-spacing: .1px; transition: color .12s ease; }
.brand:hover .brand-name { color: var(--accent); }
.brand-sep { width: 1px; height: 14px; background: var(--line-strong); opacity: .6; }
.brand-sub { font-size: 12px; color: var(--text-2); }
.appbar-note {
  margin-left: auto;
  padding: 3px 9px;
  border: 1px solid var(--line);
  border-radius: 999px;
  color: var(--text-3);
  font-size: 11.5px;
  white-space: nowrap;
}
.shell { max-width: 1080px; margin: 0 auto; padding: 22px 24px 40px; }
.crumbs { margin: 0 0 14px; font-size: 12.5px; color: var(--text-2); }
.crumbs ol {
  display: flex;
  align-items: center;
  min-width: 0;
  margin: 0;
  padding: 0;
  overflow-x: auto;
  list-style: none;
  scrollbar-width: none;
  white-space: nowrap;
}
.crumbs ol::-webkit-scrollbar { display: none; }
.crumbs li { display: inline-flex; align-items: center; min-width: 0; }
.crumbs li + li::before { content: "/"; margin: 0 7px; color: var(--text-3); }
.crumbs a {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 2px 4px;
  border-radius: 6px;
  color: var(--text-2);
}
.crumbs a:hover { color: var(--accent); background: var(--accent-soft); }
.crumbs .icon { width: 13px; height: 13px; }
.crumb-current {
  max-width: 46vw;
  padding: 2px 4px;
  overflow: hidden;
  color: var(--text);
  font-weight: 500;
  text-overflow: ellipsis;
}
.pagehead { display: flex; align-items: flex-end; justify-content: space-between; gap: 16px; margin-bottom: 16px; }
.pagehead-main { min-width: 0; }
.pagehead h1 {
  margin: 0 0 3px;
  font-size: 21px;
  font-weight: 650;
  line-height: 1.25;
  letter-spacing: .1px;
  overflow-wrap: anywhere;
}
.pagehead .path {
  max-width: min(70vw, 720px);
  margin: 0;
  overflow: hidden;
  color: var(--text-3);
  font: 12px/1.5 var(--mono);
  text-overflow: ellipsis;
  white-space: nowrap;
}
.count {
  flex: none;
  margin: 0 0 2px;
  padding: 6px 10px;
  background: var(--surface-2);
  border: 1px solid var(--line);
  border-radius: 999px;
  color: var(--text-2);
  font: 11.5px/1 var(--mono);
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}
.toolbar { display: flex; flex-wrap: wrap; align-items: center; gap: 10px; margin: 0 0 12px; }
.search {
  display: flex;
  flex: 1 1 260px;
  align-items: center;
  gap: 8px;
  max-width: 420px;
  height: 38px;
  padding: 0 10px;
  background: var(--surface);
  border: 1px solid var(--line);
  border-radius: var(--radius-sm);
  transition: border-color .12s ease, box-shadow .12s ease;
}
.search:focus-within { border-color: var(--accent); box-shadow: 0 0 0 3px var(--accent-soft); }
.search .icon { width: 15px; height: 15px; color: var(--text-3); }
.search input {
  flex: 1;
  min-width: 0;
  padding: 0;
  background: transparent;
  border: 0;
  outline: 0;
  color: var(--text);
  font: 13.5px var(--font);
}
.search input::placeholder { color: var(--text-3); }
.search input::-webkit-search-cancel-button { display: none; }
.search-clear {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 24px;
  height: 24px;
  padding: 0;
  background: transparent;
  border: 0;
  border-radius: 6px;
  color: var(--text-3);
  cursor: pointer;
}
.search-clear:hover { color: var(--text); background: var(--surface-3); }
.search-clear .icon { width: 13px; height: 13px; }
.search-clear[hidden] { display: none; }
.sortgroup {
  display: flex;
  align-items: center;
  gap: 2px;
  margin-left: auto;
  padding: 2px;
  background: var(--surface-2);
  border: 1px solid var(--line);
  border-radius: var(--radius-sm);
}
.sortbtn { padding: 6px 11px; border-radius: 8px; color: var(--text-2); font-size: 12.5px; line-height: 1.2; }
.sortbtn:hover { color: var(--text); background: var(--surface); }
.sortbtn.is-active { color: var(--accent); background: var(--accent-soft-2); font-weight: 600; }
.sortdir {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 32px;
  height: 32px;
  margin-left: 2px;
  border-radius: 8px;
  color: var(--text-2);
}
.sortdir:hover { color: var(--accent); background: var(--accent-soft); }
.sortdir .icon { width: 15px; height: 15px; }
.card { overflow: hidden; background: var(--surface); border: 1px solid var(--line); border-radius: var(--radius); }
.files { width: 100%; border-collapse: collapse; table-layout: fixed; }
.col-size { width: 104px; }
.col-time { width: 148px; }
.col-act { width: 52px; }
.files thead th {
  padding: 9px 14px;
  background: var(--surface-2);
  border-bottom: 1px solid var(--line);
  color: var(--text-2);
  font-size: 11.5px;
  font-weight: 600;
  letter-spacing: .2px;
  text-align: left;
  white-space: nowrap;
}
.files thead th.c-size, .files thead th.c-time { text-align: right; }
.th-sort {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  margin: -4px -6px;
  padding: 4px 6px;
  border-radius: 6px;
  color: inherit;
}
.th-sort:hover { color: var(--accent); background: var(--accent-soft); }
.th-sort .icon { width: 13px; height: 13px; opacity: .55; }
th[aria-sort="none"] .th-sort .icon { opacity: .35; }
th[aria-sort="ascending"] .th-sort,
th[aria-sort="descending"] .th-sort { color: var(--accent); }
th[aria-sort="ascending"] .th-sort .icon,
th[aria-sort="descending"] .th-sort .icon { opacity: .9; }
.files tbody td { height: 46px; padding: 0 14px; border-top: 1px solid var(--line-soft); vertical-align: middle; }
.files tbody tr:first-child td { border-top: 0; }
.files tbody tr { transition: background-color .1s ease; }
.files tbody tr:hover { background: var(--row-hover); }
.files tbody tr:active { background: var(--row-active); }
.files tbody tr[hidden] { display: none; }
.c-name { overflow: hidden; }
.file-link { display: flex; align-items: center; gap: 10px; min-width: 0; padding: 8px 0; color: var(--text); }
.file-link:hover .fname { color: var(--accent); text-decoration: underline; text-decoration-thickness: 1px; text-underline-offset: 3px; }
.ficon { display: inline-flex; color: var(--icon-other); }
.fname { overflow: hidden; font-size: 13.5px; text-overflow: ellipsis; white-space: nowrap; }
[data-dir="1"] .fname { font-weight: 600; }
[data-dir="1"] .ficon { color: var(--icon-folder); }
.slash { color: var(--text-3); font-weight: 400; }
.c-size, .c-time {
  color: var(--text-2);
  font-family: var(--mono);
  font-size: 11.5px;
  font-variant-numeric: tabular-nums;
  text-align: right;
  white-space: nowrap;
}
.c-act { text-align: right; }
.row-action {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 28px;
  height: 28px;
  border-radius: 8px;
  color: var(--text-3);
  vertical-align: middle;
}
.row-action:hover { color: var(--accent); background: var(--accent-soft); }
.row-action .icon { width: 15px; height: 15px; }
@media (hover: hover) {
  .row-action { opacity: .6; }
  tr:hover .row-action, .row-action:focus-visible { opacity: 1; }
}
.k-folder { color: var(--icon-folder); }
.k-image { color: var(--icon-image); }
.k-video { color: var(--icon-video); }
.k-audio { color: var(--icon-audio); }
.k-archive { color: var(--icon-archive); }
.k-doc { color: var(--icon-doc); }
.k-code { color: var(--icon-code); }
.k-apk { color: var(--icon-apk); }
.k-db { color: var(--icon-db); }
.k-other { color: var(--icon-other); }
.empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 6px;
  padding: 46px 20px 50px;
  text-align: center;
}
.empty[hidden] { display: none; }
.empty-icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 52px;
  height: 52px;
  margin-bottom: 4px;
  background: var(--surface-2);
  border-radius: 50%;
  color: var(--text-3);
}
.empty-icon .icon { width: 24px; height: 24px; }
.empty-title { margin: 0; color: var(--text); font-size: 14px; font-weight: 600; }
.empty-text { margin: 0; color: var(--text-2); font-size: 12.5px; }
.empty-filter { border-top: 1px solid var(--line-soft); }
.link-btn {
  margin-top: 8px;
  padding: 6px 12px;
  background: var(--surface);
  border: 1px solid var(--line);
  border-radius: 8px;
  color: var(--accent);
  font: 12.5px var(--font);
  cursor: pointer;
}
.link-btn:hover { background: var(--accent-soft); border-color: var(--accent); }
.notice {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  padding: 11px 14px;
  background: var(--surface-2);
  border-top: 1px solid var(--line-soft);
  color: var(--text-2);
  font-size: 12px;
}
.notice .icon { width: 15px; height: 15px; margin-top: 1px; color: var(--accent); }
.foot {
  display: flex;
  justify-content: space-between;
  gap: 12px;
  margin-top: 26px;
  padding: 0 2px;
  color: var(--text-3);
  font-size: 11.5px;
}
.state-shell { display: flex; flex-direction: column; align-items: center; padding-top: 8vh; }
.state-shell .foot { width: 100%; }
.state-card {
  width: 100%;
  max-width: 430px;
  padding: 30px 28px 26px;
  background: var(--surface);
  border: 1px solid var(--line);
  border-radius: 16px;
  text-align: center;
}
.state-icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 46px;
  height: 46px;
  margin-bottom: 12px;
  background: var(--accent-soft);
  border-radius: 50%;
  color: var(--accent);
}
.state-icon .icon { width: 22px; height: 22px; }
.state-kicker { margin: 0 0 4px; color: var(--text-3); font-size: 11px; letter-spacing: .8px; text-transform: uppercase; }
.state-card h1 { margin: 0 0 8px; font-size: 18px; font-weight: 650; }
.state-text { margin: 0; color: var(--text-2); font-size: 13px; }
.state-path {
  margin: 14px 0 18px;
  padding: 8px 10px;
  overflow-wrap: anywhere;
  background: var(--surface-2);
  border: 1px solid var(--line);
  border-radius: 8px;
  color: var(--text-2);
  font: 11.5px/1.5 var(--mono);
}
.btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  height: 36px;
  padding: 0 16px;
  border-radius: 9px;
  font-size: 13px;
  font-weight: 500;
}
.btn-primary { background: var(--accent); color: var(--on-accent); }
.btn-primary:hover { filter: brightness(1.06); }
@media (max-width: 720px) {
  .appbar { padding: 0 16px; }
  .brand-sub, .appbar-note { display: none; }
  .shell { padding: 16px 14px 28px; }
  .crumbs { margin-bottom: 12px; }
  .pagehead { flex-wrap: wrap; align-items: flex-start; }
  .pagehead .path { max-width: 82vw; }
  .count { margin-left: auto; }
  .search { flex-basis: 100%; max-width: none; }
  .search input { font-size: 16px; }
  .sortgroup { margin-left: 0; }
  .card { overflow: visible; background: transparent; border: 0; border-radius: 0; }
  .files, .files tbody { display: block; width: 100%; }
  .files thead, .files colgroup { display: none; }
  .files tbody { display: grid; gap: 8px; }
  .files tbody tr {
    display: grid;
    grid-template-columns: minmax(0, 1fr) auto auto;
    grid-template-areas: "name name action" "size time action";
    align-items: center;
    column-gap: 10px;
    row-gap: 2px;
    padding: 9px 12px;
    background: var(--surface);
    border: 1px solid var(--line);
    border-radius: 12px;
  }
  .files tbody tr:hover { background: var(--surface); }
  .files tbody td { display: block; height: auto; padding: 0; border-top: 0; }
  .c-name { grid-area: name; }
  .file-link { padding: 0; }
  .c-size { grid-area: size; text-align: left; font-size: 11px; }
  .c-time { grid-area: time; text-align: right; font-size: 11px; }
  .c-act { grid-area: action; align-self: center; }
  .row-action { opacity: .7; }
  .empty-dir, .empty-filter {
    background: var(--surface);
    border: 1px solid var(--line);
    border-radius: 12px;
  }
  .empty-filter { border-top: 1px solid var(--line); }
  .notice { margin-top: 8px; border: 1px solid var(--line); border-radius: 12px; }
  .foot { flex-direction: column; gap: 4px; }
}
""".trimIndent()

private val REMOTE_JS = """
(function () {
  'use strict';
  var table = document.getElementById('files');
  if (!table) { return; }
  var tbody = document.getElementById('files-body');
  if (!tbody) { return; }
  var rows = Array.prototype.slice.call(tbody.querySelectorAll('tr[data-name]'));
  var state = {
    key: document.documentElement.getAttribute('data-sort') || 'name',
    order: document.documentElement.getAttribute('data-order') === 'desc' ? 'desc' : 'asc'
  };
  var state = {
    key: document.documentElement.getAttribute('data-sort') || 'name',
    order: document.documentElement.getAttribute('data-order') === 'desc' ? 'desc' : 'asc'
  };

  rows.forEach(function (row) {
    row.remoteName = row.getAttribute('data-name') || '';
    row.remoteLower = row.remoteName.toLowerCase();
    row.remoteDir = row.getAttribute('data-dir') === '1';
    row.remoteSize = parseInt(row.getAttribute('data-size') || '-1', 10);
    row.remoteTime = parseInt(row.getAttribute('data-time') || '-1', 10);
  });

  function isDigit(ch) {
    return ch >= '0' && ch <= '9';
  }

  // 与 Kotlin 端 compareRemoteNames 完全一致的逐字符比较（大小写不敏感 + 数字按数值）。
  function compareName(a, b) {
    var i = 0;
    var j = 0;
    while (i < a.length && j < b.length) {
      var left = a.charAt(i);
      var right = b.charAt(j);
      if (isDigit(left) && isDigit(right)) {
        var endA = i;
        while (endA < a.length && isDigit(a.charAt(endA))) { endA += 1; }
        var endB = j;
        while (endB < b.length && isDigit(b.charAt(endB))) { endB += 1; }
        var digitsA = a.slice(i, endA).replace(/^0+/, '') || '0';
        var digitsB = b.slice(j, endB).replace(/^0+/, '') || '0';
        if (digitsA.length !== digitsB.length) { return digitsA.length - digitsB.length; }
        if (digitsA !== digitsB) { return digitsA < digitsB ? -1 : 1; }
        i = endA;
        j = endB;
      } else {
        var lowerA = left.toLowerCase();
        var lowerB = right.toLowerCase();
        if (lowerA !== lowerB) { return lowerA < lowerB ? -1 : 1; }
        i += 1;
        j += 1;
      }
    }
    return (a.length - i) - (b.length - j);
  }

  function compareValue(a, b) {
    var left = state.key === 'size' ? a.remoteSize : a.remoteTime;
    var right = state.key === 'size' ? b.remoteSize : b.remoteTime;
    var leftMissing = !(left >= 0);
    var rightMissing = !(right >= 0);
    if (leftMissing || rightMissing) {
      if (leftMissing && rightMissing) { return 0; }
      return leftMissing ? 1 : -1;
    }
    var diff = state.order === 'desc' ? right - left : left - right;
    return diff < 0 ? -1 : diff > 0 ? 1 : 0;
  }

  function compareRows(a, b) {
    if (a.remoteDir !== b.remoteDir) { return a.remoteDir ? -1 : 1; }
    var diff = 0;
    if (state.key === 'name') {
      diff = compareName(a.remoteName, b.remoteName);
      if (state.order === 'desc') { diff = -diff; }
    } else {
      diff = compareValue(a, b);
    }
    if (diff !== 0) { return diff; }
    return compareName(a.remoteName, b.remoteName);
  }

  function queryFor(key, order) {
    return location.pathname + '?sort=' + encodeURIComponent(key) + '&order=' + (order === 'desc' ? 'desc' : 'asc');
  }

  function setIcon(scope, symbolId) {
    var use = scope.querySelector('use');
    if (use) { use.setAttribute('href', '#' + symbolId); }
  }

  function updateSortUi() {
    Array.prototype.forEach.call(document.querySelectorAll('a[data-sort-key]'), function (link) {
      var key = link.getAttribute('data-sort-key');
      if (link.className.indexOf('sortdir') !== -1) {
        var direction = state.order === 'asc' ? 'desc' : 'asc';
        link.setAttribute('data-sort-key', state.key);
        link.setAttribute('data-order', direction);
        link.setAttribute('href', queryFor(state.key, direction));
        link.setAttribute('aria-label', state.order === 'asc' ? '当前按升序排列，点击切换为降序' : '当前按降序排列，点击切换为升序');
        setIcon(link, state.order === 'asc' ? 'i-arrow-up' : 'i-arrow-down');
        return;
      }
      var target = key === state.key ? (state.order === 'asc' ? 'desc' : 'asc') : 'asc';
      link.setAttribute('data-order', target);
      link.setAttribute('href', queryFor(key, target));
      if (key === state.key) {
        link.classList.add('is-active');
        link.setAttribute('aria-current', 'true');
      } else {
        link.classList.remove('is-active');
        link.removeAttribute('aria-current');
      }
    });
    Array.prototype.forEach.call(document.querySelectorAll('th[data-col]'), function (th) {
      var key = th.getAttribute('data-col');
      var active = key === state.key;
      th.setAttribute('aria-sort', active ? (state.order === 'asc' ? 'ascending' : 'descending') : 'none');
      setIcon(th, active ? (state.order === 'asc' ? 'i-arrow-up' : 'i-arrow-down') : 'i-sort');
    });
  }

  function applySort(key, order) {
    state.key = key;
    state.order = order === 'desc' ? 'desc' : 'asc';
    var sorted = rows.slice().sort(compareRows);
    var fragment = document.createDocumentFragment();
    sorted.forEach(function (row) { fragment.appendChild(row); });
    tbody.appendChild(fragment);
    document.documentElement.setAttribute('data-sort', state.key);
    document.documentElement.setAttribute('data-order', state.order);
    updateSortUi();
    try { history.replaceState(null, '', queryFor(state.key, state.order)); } catch (ignore) { }
  }

  Array.prototype.forEach.call(document.querySelectorAll('a[data-sort-key]'), function (link) {
    link.addEventListener('click', function (event) {
      if (event.metaKey || event.ctrlKey || event.shiftKey || event.altKey || event.button !== 0) { return; }
      event.preventDefault();
      var key = link.getAttribute('data-sort-key');
      var order = link.getAttribute('data-order') === 'desc' ? 'desc' : 'asc';
      applySort(key, order);
    });
  });

  var input = document.getElementById('filter');
  var clear = document.getElementById('filter-clear');
  var count = document.getElementById('count-visible');
  var emptyMatch = document.getElementById('empty-match');
  var reset = document.getElementById('empty-reset');
  var total = rows.length;
  var timer = 0;

  function applyFilter() {
    var query = input ? input.value.trim().toLowerCase() : '';
    var shown = 0;
    rows.forEach(function (row) {
      var match = !query || row.remoteLower.indexOf(query) !== -1;
      if (match) {
        row.removeAttribute('hidden');
        shown += 1;
      } else {
        row.setAttribute('hidden', 'hidden');
      }
    });
    if (count) { count.textContent = query ? shown + ' / ' + total : String(total); }
    if (emptyMatch) { emptyMatch.hidden = !(total > 0 && shown === 0); }
    if (clear) { clear.hidden = !query; }
  }

  if (input) {
    input.addEventListener('input', function () {
      if (timer) { clearTimeout(timer); }
      timer = setTimeout(function () { timer = 0; applyFilter(); }, 60);
    });
    input.addEventListener('keydown', function (event) {
      if (event.key === 'Escape' || event.key === 'Esc') {
        input.value = '';
        applyFilter();
      }
    });
  }
  function resetFilter() {
    if (input) { input.value = ''; input.focus(); }
    applyFilter();
  }
  if (clear) { clear.addEventListener('click', resetFilter); }
  if (reset) { reset.addEventListener('click', resetFilter); }

  document.addEventListener('keydown', function (event) {
    if (event.key !== '/' || event.metaKey || event.ctrlKey || event.altKey) { return; }
    var target = event.target;
    var tag = target && target.tagName ? target.tagName.toLowerCase() : '';
    if (tag === 'input' || tag === 'textarea' || tag === 'select' || (target && target.isContentEditable)) { return; }
    if (input) {
      event.preventDefault();
      input.focus();
    }
  });

  updateSortUi();
})();
""".trimIndent()
