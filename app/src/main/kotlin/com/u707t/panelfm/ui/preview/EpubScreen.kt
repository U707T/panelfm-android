package com.u707t.panelfm.ui.preview

import android.annotation.SuppressLint
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.u707t.panelfm.AppContainer
import com.u707t.panelfm.core.common.TextEncodings
import com.u707t.panelfm.core.data.PrefsStore
import com.u707t.panelfm.core.data.ReaderPositionRetention
import com.u707t.panelfm.core.ui.ErrorState
import com.u707t.panelfm.core.ui.LoadingState
import com.u707t.panelfm.core.ui.MtIcon
import com.u707t.panelfm.core.ui.MtIconButton
import com.u707t.panelfm.core.ui.MtScreenTopBar
import com.u707t.panelfm.core.ui.safeAreaPadding
import com.u707t.panelfm.core.vfs.FileMetadata
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.core.vfs.archive.ArchiveVfs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream

/**
 * EPUB 只读阅读器（EPUB2 / EPUB3 基础版）。
 *
 * v2.7.0 补齐三件（旧实现「先保证能读」，明确不做排版与进度）：
 *  - **排版**：字号 4 档 / 行距 3 档 / 主题 3 套（纸白 / 护眼 / 夜间）。
 *    实现是**在响应 HTML 时往 `<head>` 插一段 `!important` 的 CSS**，不修改书内文件、
 *    也不依赖 JS（JS 是关的，见下）；
 *  - **进度记忆**：离开时记下「第几章 + 章内百分比」，下次打开回到原地（按文件 URI 记）；
 *  - **章内进度**：底栏与副标题显示当前章百分比，滚动时按 500ms 轮询更新
 *    （JS 关闭时拿不到 scroll 事件，只能轮询 `scrollY / contentHeight`）。
 *
 * 安全边界不变：复用压缩包挂载（`.epub` 就是 zip）、**关掉 JS**（书本内容不可信）、
 * 外链全部拦下、文本类资源先按 [TextEncodings] 识别编码再转 UTF-8（中文 GBK 不乱码）。
 */
private const val EPUB_HOST = "epub.panelfm"
private const val EPUB_BASE_URL = "https://epub.panelfm/"
// 条目上限（正文 8 MB / 图片 12 MB）、mimeOfEntry 与超限文案在 EpubEntry.kt —— 纯函数，有隔离 JVM 单测

/** 字号档 → CSS 百分比（基准 100% = 书的原字号）。 */
private val EPUB_FONT_SCALE = listOf("85%", "100%", "120%", "145%")

/** 行距档 → CSS line-height。 */
private val EPUB_LINE_HEIGHT = listOf("1.35", "1.65", "2.0")

/** 阅读主题 → (背景色, 前景色)。 */
private fun epubColors(theme: String): Pair<String, String> = when (theme) {
    "sepia" -> "#F4ECD8" to "#5B4636"
    "night" -> "#101010" to "#C8C8C8"
    else -> "#FFFFFF" to "#1A1A1A"
}

/**
 * 生成注入用的 CSS（纯函数，单测在 `EpubStyleCssTest`）。
 *
 * 全部带 `!important`：书的自带样式（尤其固定字号 / 固定背景）必须被盖掉，
 * 否则「调了字号没反应」在带内联样式的书上必然复现。
 */
internal fun epubStyleCss(style: PrefsStore.EpubStyle): String {
    val (bg, fg) = epubColors(style.theme)
    val font = EPUB_FONT_SCALE[style.fontScale.coerceIn(0, EPUB_FONT_SCALE.lastIndex)]
    val line = EPUB_LINE_HEIGHT[style.lineHeight.coerceIn(0, EPUB_LINE_HEIGHT.lastIndex)]
    return """
        html {
          background: $bg !important;
          color: $fg !important;
          font-size: $font !important;
        }
        body {
          background: $bg !important;
          color: $fg !important;
          font-size: 1rem !important;
          line-height: $line !important;
          box-sizing: border-box !important;
          width: auto !important;
          max-width: 48rem !important;
          margin: 0 auto !important;
          padding: 16px !important;
          overflow-wrap: anywhere !important;
        }
        body, p, div, span, li, td, th {
          color: $fg !important;
          line-height: $line !important;
        }
        a { color: ${if (style.theme == "night") "#7FB2E5" else "#1A5FB4"} !important; }
        img, svg { max-width: 100% !important; height: auto !important; }
        pre { white-space: pre-wrap !important; overflow-wrap: anywhere !important; }
        table { display: block; max-width: 100%; overflow-x: auto; }
        * { -webkit-text-size-adjust: none !important; }
    """.trimIndent()
}

/**
 * 把一段 CSS 插进 HTML 的 `<head>`（没有 head 就补一个）。
 *
 * 为什么用字符串处理而不是 DOM 解析：WebView 拿到的就是字节流，插一段 `<style>` 是
 * 最小改动；用正则去匹配 `<head>` 已经足够（EPUB 的 xhtml 结构规范），
 * 匹配不到时退化为「在文档最前面插一个完整 style + head」—— 浏览器容错会自己修正。
 */
internal fun injectStyle(html: String, css: String): String {
    val styleTag = "<style>$css</style>"
    val headMatch = Regex("<head[^>]*>", RegexOption.IGNORE_CASE).find(html)
    return if (headMatch != null) {
        val at = headMatch.range.last + 1
        html.substring(0, at) + styleTag + html.substring(at)
    } else {
        // 没有 head：在 <html> 之后补一个，或者在文档最前面插
        val htmlMatch = Regex("<html[^>]*>", RegexOption.IGNORE_CASE).find(html)
        val at = htmlMatch?.range?.last?.plus(1) ?: 0
        html.substring(0, at) + "<head>$styleTag</head>" + html.substring(at)
    }
}

@Composable
fun EpubScreen(container: AppContainer, item: FileMetadata, onBack: () -> Unit) {
    var error by remember(item.uri) { mutableStateOf<String?>(null) }
    var pageError by remember(item.uri) { mutableStateOf<String?>(null) }
    var archive by remember(item.uri) { mutableStateOf<ArchiveVfs?>(null) }
    var book by remember(item.uri) { mutableStateOf<EpubBook?>(null) }
    var index by remember(item.uri) { mutableIntStateOf(0) }
    var tocOpen by remember(item.uri) { mutableStateOf(false) }
    var style by remember(item.uri) { mutableStateOf(PrefsStore.EpubStyle()) }
    var chapterProgress by remember(item.uri) { mutableFloatStateOf(0f) }
    // 用户是否已手动改过排版：设置读回来是异步的，读回前用户改了字号不能被旧值覆盖。
    var userAdjusted by remember(item.uri) { mutableStateOf(false) }
    /** 第一条超限资源的主文案（null = 不占位）；措辞按类型（图片 / 正文）由纯函数给出 */
    var overflowHint by remember(item.uri) { mutableStateOf<String?>(null) }
    /**
     * 本书累计超限资源数（**权威计数**在原子量里）：WebView 的 `shouldInterceptRequest`
     * 可能并发调用，`overflowCount++` 这种读改写会丢计数；用 [java.util.concurrent.atomic.AtomicInteger]
     * 递增，再把结果写进 snapshot 状态供界面显示。
     */
    val overflowCounter = remember(item.uri) { java.util.concurrent.atomic.AtomicInteger(0) }
    /** 展示用的累计数：第一个只显示主文案，之后追加「另有 N 个资源超过上限未加载」 */
    var overflowCount by remember(item.uri) { mutableIntStateOf(0) }
    /** 用户点过「知道了」→ 不再弹（同一本书只打扰一次），但计数仍然继续 */
    var overflowDismissed by remember(item.uri) { mutableStateOf(false) }

    // 排版偏好独立读取；阅读位置与书籍一起就绪后才显示正文。
    LaunchedEffect(item.uri) {
        runCatching {
            val saved = container.prefs.epubStyle()
            if (!userAdjusted) style = saved
        }
    }

    LaunchedEffect(item.uri) {
        try {
            val start = loadEpubStart<Pair<ArchiveVfs, EpubBook>>(
                loadPosition = {
                    container.prefs.readingPosition(item.uri.toString())?.let {
                        EpubStartPosition(it.index, it.fraction)
                    }
                },
                chapterCount = { it.second.chapters.size },
                loadContent = {
                    withContext(Dispatchers.IO) {
                        val mounted = container.openArchive(item.uri)
                        val host = item.uri
                        fun readText(path: String): String? =
                            (readArchiveEntry(mounted, host, path) as? EntryRead.Read)
                                ?.let { TextEncodings.decode(it.bytes).text }

                        val containerXml = readText("META-INF/container.xml")
                            ?: throw IllegalStateException("不是有效的 EPUB（缺少 META-INF/container.xml）")
                        val opfPath = EpubParser.parseContainerXml(containerXml)
                            ?: throw IllegalStateException("EPUB 结构异常：container.xml 里没有 rootfile")
                        val opfXml = readText(opfPath)
                            ?: throw IllegalStateException("EPUB 结构异常：读不到 $opfPath")
                        mounted to EpubParser.parseBook(opfPath, opfXml, ::readText)
                    }
                },
            )
            val (vfs, parsed) = start.content
            index = start.position.index
            chapterProgress = start.position.fraction
            archive = vfs
            // 最后发布 book：首个 WebView 必须拿到已恢复的章内比例，不能先按 0% 创建。
            book = parsed
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            error = (e as? VfsException)?.userMessage ?: e.message ?: "打开 EPUB 失败"
        }
    }

    // 进度落盘：章变化 / 章内滚动停下时写一次（按 URI 记，一本书一条）。
    // book 只在书籍和记忆位置都就绪后发布，因此不会把加载期间的 0% 写回。
    // ⚠️ `chapterProgress` 是**章内比例**，不能拿它当「读完」判据（审计 P1-1）：
    // 把第 3 章滚到底曾经会删掉整本的续读点，下次打开回到第 1 章。只有最后一章到底才算读完。
    LaunchedEffect(index, chapterProgress, book) {
        val loaded = book ?: return@LaunchedEffect
        delay(800)
        container.prefs.saveReadingPosition(
            uri = item.uri.toString(),
            index = index,
            fraction = chapterProgress,
            finished = ReaderPositionRetention.epubFinished(index, loaded.chapters.size, chapterProgress),
        )
    }

    // 换章 / 换排版时清掉页面错误。
    // 旧实现 pageError 一旦置位永不复位，而 `pageError != null` 的分支排在 `current != null` 之前 ——
    // 任意一章加载失败（XHTML 损坏 / 编码异常 / 大图 OOM）之后，翻页、点目录、改字号全部无效，
    // 阅读器永久停在 ErrorState，只能退出重进。
    LaunchedEffect(index, style) { pageError = null }

    val current = book?.chapters?.getOrNull(index)

    Column(Modifier.fillMaxSize().safeAreaPadding()) {
        MtScreenTopBar(
            title = book?.title ?: item.name,
            subtitle = book?.let {
                buildString {
                    append("第 ${index + 1}/${it.chapters.size} 章")
                    if (chapterProgress > 0.02f) append(" · ${(chapterProgress * 100).toInt()}%")
                    append(" · 只读")
                }
            } ?: "EPUB · 只读",
            onBack = onBack,
            actions = {
                if (book != null) {
                    MtIconButton(
                        icon = MtIcon.CHEVRON_L,
                        contentDescription = "上一章",
                        onClick = { if (index > 0) { index--; chapterProgress = 0f } },
                    )
                    MtIconButton(
                        icon = MtIcon.MENU,
                        contentDescription = "目录",
                        onClick = { tocOpen = true },
                    )
                    MtIconButton(
                        icon = MtIcon.CHEVRON_R,
                        contentDescription = "下一章",
                        onClick = {
                            if (index < (book!!.chapters.size - 1)) { index++; chapterProgress = 0f }
                        },
                    )
                }
            },
        )
        when {
            error != null -> ErrorState(error!!)
            book == null || archive == null -> LoadingState("正在解析 EPUB…")
            pageError != null -> ErrorState(pageError!!)
            current != null -> {
                // ⚠️ WebView 必须包在 weight(1f) 的 Box 里。
                // 它的 AndroidView 是 fillMaxSize()，直接放进 Column 会吃掉整屏高度，
                // 紧随其后的 EpubBottomBar 只能分到 maxHeight = 0 ——
                // 字号 / 行距 / 主题三个按钮完全不可见、不可点（本版主打的排版功能整条不可达）。
                // 对照：PdfScreen 的滚动区就用了 weight(1f)。
                // 超限提示：压在正文上方而不是替换整页（资源没了但书还能读），同一本书只打扰一次。
                // 计数而不是只报第一个：后面的超限图否则就是静默破图。
                val hint = if (overflowDismissed) null else overflowHint
                hint?.let { message ->
                    val suffix = entryOverLimitSuffix(overflowCount)
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .padding(start = 14.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            if (suffix == null) message else "$message（$suffix）",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { overflowDismissed = true }) {
                            Text("知道了", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
                key(index, style) {
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        EpubWebView(
                            archive = archive!!,
                            host = item.uri,
                            chapter = current,
                            style = style,
                            initialProgress = chapterProgress,
                            onPageError = { pageError = it },
                            onProgress = { chapterProgress = it },
                            onEntryTooLarge = { path ->
                                // 回调来自 WebView 的 IO 线程：只写 snapshot 状态，读在组合线程，线程安全。
                                // 计数走原子量：并发请求下「谁是第一个」也要唯一。
                                val count = overflowCounter.incrementAndGet()
                                overflowCount = count
                                if (count == 1) overflowHint = entryOverLimitMessage(path)
                            },
                        )
                    }
                }
                EpubBottomBar(
                    style = style,
                    onStyleChange = { next ->
                        style = next
                        userAdjusted = true
                        container.scope.launch { container.prefs.setEpubStyle(next) }
                    },
                )
            }
        }
    }

    if (tocOpen && book != null) {
        val chapters = book!!.chapters
        AlertDialog(
            onDismissRequest = { tocOpen = false },
            title = { Text("目录（${chapters.size} 章）", style = MaterialTheme.typography.titleSmall) },
            text = {
                LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    items(chapters.size) { i ->
                        val chapter = chapters[i]
                        Text(
                            chapter.title,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (i == index) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    index = i
                                    chapterProgress = 0f
                                    tocOpen = false
                                }
                                .padding(vertical = 10.dp, horizontal = 4.dp),
                        )
                    }
                }
            },
            confirmButton = { TextButton(onClick = { tocOpen = false }) { Text("关闭") } },
        )
    }
}

/**
 * 排版底栏（v2.7.0）：字号 / 行距 / 主题三组「点一下切下一档」按钮。
 *
 * 三档的东西做成下拉是过度设计，而且阅读时视线不必离开正文去找菜单。
 */
@Composable
private fun EpubBottomBar(
    style: PrefsStore.EpubStyle,
    onStyleChange: (PrefsStore.EpubStyle) -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
            .padding(horizontal = 8.dp, vertical = 2.dp),
    ) {
        TextButton(onClick = {
            onStyleChange(style.copy(fontScale = (style.fontScale + 1) % EPUB_FONT_SCALE.size))
        }) { Text("字号 ${style.fontScale + 1}/${EPUB_FONT_SCALE.size}") }
        TextButton(onClick = {
            onStyleChange(style.copy(lineHeight = (style.lineHeight + 1) % EPUB_LINE_HEIGHT.size))
        }) { Text("行距 ${style.lineHeight + 1}/${EPUB_LINE_HEIGHT.size}") }
        TextButton(onClick = {
            val themes = PrefsStore.EPUB_THEMES
            val next = themes[(themes.indexOf(style.theme).coerceAtLeast(0) + 1) % themes.size]
            onStyleChange(style.copy(theme = next))
        }) {
            Text(
                when (style.theme) {
                    "sepia" -> "护眼"
                    "night" -> "夜间"
                    else -> "纸白"
                },
            )
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun EpubWebView(
    archive: ArchiveVfs,
    host: VfsUri,
    chapter: EpubChapter,
    style: PrefsStore.EpubStyle,
    /** 进入时要恢复的章内比例（0..1）；改排版重建 WebView 后用它回到原处。 */
    initialProgress: Float,
    onPageError: (String) -> Unit,
    onProgress: (Float) -> Unit,
    /** 条目超限（大图被省略）→ 页面提示一次 */
    onEntryTooLarge: (String) -> Unit = {},
) {
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    // 页面是否已加载完成。加载前 contentHeight 还是 0/很小，
    // 此时上报会把 chapterProgress 写成 0，覆盖掉刚恢复的位置。
    var pageLoaded by remember { mutableStateOf(false) }
    var restoreApplied by remember { mutableStateOf(false) }

    // 章内进度：JS 关闭时拿不到 scroll 事件，只能轮询 scrollY / 可滚动高度。
    // 只在「加载完成 + 位置已恢复」之后才开始上报，否则会用初始的 0 覆盖记忆。
    LaunchedEffect(webViewRef, pageLoaded, restoreApplied) {
        val wv = webViewRef ?: return@LaunchedEffect
        if (!pageLoaded || !restoreApplied) return@LaunchedEffect
        while (true) {
            delay(500)
            val range = (wv.contentHeight * wv.scale - wv.height).coerceAtLeast(1f)
            onProgress((wv.scrollY / range).coerceIn(0f, 1f))
        }
    }

    AndroidView(
        factory = { ctx ->
            WebView(ctx).apply {
                // ⚠️ 书本内容不可信：**不开** JS（script / on* 处理器不会执行）
                settings.javaScriptEnabled = false
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.domStorageEnabled = false
                settings.setSupportZoom(true)
                settings.builtInZoomControls = true
                settings.displayZoomControls = false
                // 阅读正文按设备宽度排版，避免无 viewport 的章节按桌面宽度缩成小字。
                settings.useWideViewPort = false
                settings.loadWithOverviewMode = false
                setBackgroundColor(android.graphics.Color.parseColor(epubColors(style.theme).first))
                webViewClient = EpubWebViewClient(
                    archive = archive,
                    host = host,
                    style = style,
                    onPageError = onPageError,
                    onEntryTooLarge = onEntryTooLarge,
                    onPageFinished = {
                        pageLoaded = true
                        // 加载完成后恢复章内位置：改字号/行距/主题会重建 WebView，
                        // 不恢复就会一律跳回章首（审计发现的缺陷）。
                        if (!restoreApplied) {
                            restoreApplied = true
                            if (initialProgress > 0.01f) {
                                val range = (contentHeight * scale - height).coerceAtLeast(1f)
                                scrollTo(0, (range * initialProgress).toInt())
                            }
                        }
                    },
                )
                loadUrl(EPUB_BASE_URL + android.net.Uri.encode(chapter.path, "/"))
                webViewRef = this
            }
        },
        onRelease = { webView ->
            webViewRef = null
            runCatching { webView.destroy() }
        },
        modifier = Modifier.fillMaxSize(),
    )
}

/**
 * 只服务一本书：把 `https://epub.panelfm/<压缩包内路径>` 映射到挂载好的 [ArchiveVfs]，其余 404。
 *
 * v2.7.0：HTML 响应会注入 [epubStyleCss]（字号 / 行距 / 主题），
 * 这是 JS 关闭前提下唯一能改排版的位置。
 */
private class EpubWebViewClient(
    private val archive: ArchiveVfs,
    private val host: VfsUri,
    private val style: PrefsStore.EpubStyle,
    private val onPageError: (String) -> Unit,
    private val onPageFinished: () -> Unit,
    /** 条目超过上限（大图被省略）→ 页面给一次可见提示；旧实现当 404 静默丢掉 */
    private val onEntryTooLarge: (String) -> Unit = {},
) : WebViewClient() {

    override fun onPageFinished(view: WebView, url: String?) {
        super.onPageFinished(view, url)
        // 主框架加载完成：此时 contentHeight 才有意义，位置恢复与进度上报都从这里开始。
        onPageFinished()
    }

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
        val url = request.url ?: return null
        val scheme = url.scheme?.lowercase()
        // 非 http(s)（data: / about: …）交回 WebView
        if (scheme != "http" && scheme != "https") return null
        if (url.host != EPUB_HOST) return notFound()
        val path = url.path.orEmpty().trimStart('/')
        if (path.isEmpty()) return notFound()
        return runCatching {
            when (val entry = readArchiveEntry(archive, host, path)) {
                // 超限 ≠ 不存在：先告诉用户（本书累计一次 + 计数，见 EpubScreen 的 overflowCount），再给 413。
                EntryRead.TooLarge -> {
                    onEntryTooLarge(path)
                    tooLarge(path)
                }
                EntryRead.Missing -> notFound()
                is EntryRead.Read -> respond(path, entry.bytes)
            }
        }.getOrElse { notFound() }
    }

    /** 正常响应：文本类先识别编码再转 UTF-8（中文 GBK 不乱码），HTML 额外注入排版 CSS */
    private fun respond(path: String, bytes: ByteArray): WebResourceResponse {
        val mime = mimeOfEntry(path)
        val textLike = mime.startsWith("text/") || mime == "application/xml" || mime == "image/svg+xml"
        val body = if (textLike) {
            // 页面里没有 JS，转码只做一次
            var text = TextEncodings.decode(bytes).text
            // 只给 HTML 注入排版 CSS（CSS / XML / SVG 注入会破坏其语法）
            if (mime == "text/html") text = injectStyle(text, epubStyleCss(style))
            text.toByteArray(Charsets.UTF_8)
        } else {
            bytes
        }
        return WebResourceResponse(mime, if (textLike) "utf-8" else null, 200, "OK", NO_STORE, ByteArrayInputStream(body))
    }

    /** 书内锚点可跳；外链一律拦下（预览页不联网）。 */
    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        val url = request.url ?: return true
        val scheme = url.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return false
        return url.host != EPUB_HOST
    }

    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
        if (request.isForMainFrame) {
            onPageError("页面加载失败：${error.description}（${error.errorCode}）")
        }
    }

    private fun notFound(): WebResourceResponse =
        WebResourceResponse("text/plain", "utf-8", 404, "Not Found", NO_STORE, ByteArrayInputStream(ByteArray(0)))

    /** 超过上限：413 + 空体（不给半张图，浏览器把它当加载失败 → 该处留空，正文照常） */
    private fun tooLarge(path: String): WebResourceResponse =
        WebResourceResponse(mimeOfEntry(path), null, 413, "Payload Too Large", NO_STORE, ByteArrayInputStream(ByteArray(0)))

    private companion object {
        val NO_STORE = mapOf(
            "Cache-Control" to "no-store, no-cache, must-revalidate",
            "Pragma" to "no-cache",
        )
    }
}

/**
 * 读压缩包内条目（顺序读，带上限与目录判断），结果分**三态**：
 * [EntryRead.Read] / [EntryRead.Missing] / [EntryRead.TooLarge]。
 *
 * 旧实现把「超限」也返回 null（= 404）：一张 9 MB 的扫描图在 WebView 里静默消失，
 * 用户只知道「图没了」，没有任何提示。现在超限单独成态，由调用方给一次可见提示。
 *
 * 上限：图片走 [EPUB_MAX_IMAGE_BYTES]，其余 [EPUB_MAX_ENTRY_BYTES]（见 [entryReadLimit]）；
 * 运行时仍由 `readBounded` 兜底 —— 压缩包条目（尤其 gz）的 size 常为 -1，
 * 光比 `meta.size` 等于对这类条目完全不设限。
 */
internal fun readArchiveEntry(archive: ArchiveVfs, host: VfsUri, path: String): EntryRead = runBlocking {
    val uri = ArchiveVfs.uriFor(host, archive.kind, path)
    val meta = runCatching { archive.stat(uri) }.getOrNull() ?: return@runBlocking EntryRead.Missing
    if (meta.isDirectory) return@runBlocking EntryRead.Missing
    // 已知大小就能当场判定超限（图片有单独的更大上限）
    if (entryTooLarge(path, meta.size)) return@runBlocking EntryRead.TooLarge
    val limit = entryReadLimit(path)
    val reader = archive.openRead(uri)
    val bytes = try {
        com.u707t.panelfm.core.common.readBounded(limit) { buf, off, len -> reader.read(buf, off, len) }
    } finally {
        runCatching { reader.close() }
    }
    // readBounded 返回 null = 运行时真的超过了上限（size 未知的条目走这里）
    if (bytes == null) EntryRead.TooLarge else EntryRead.Read(bytes)
}
