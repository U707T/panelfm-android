package com.u707t.panelfm.ui.preview

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.u707t.panelfm.AppContainer
import com.u707t.panelfm.core.ui.LocalPanelDarkTheme
import com.u707t.panelfm.core.common.Fmt
import com.u707t.panelfm.core.common.definitelyExceeds
import com.u707t.panelfm.core.common.readBounded
import com.u707t.panelfm.core.common.Logx
import com.u707t.panelfm.core.common.OfficeFormats
import com.u707t.panelfm.core.common.RenderFormats
import com.u707t.panelfm.core.vfs.FileMetadata
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * WebView 预览的公共部分：Office 文档（docx/xlsx/pptx）与 Markdown / CSV 共用同一套页面与拦截规则
 * （见 `docs/OFFICE-PREVIEW.md`）。这里只抽「装配」——具体渲染仍在 `assets/office/viewer.js`。
 *
 * ⚠️ 三条铁律（改动前先看文档）：
 *  1. 主页面走同源 https + 全拦截，**不要**改回 `loadDataWithBaseURL`；
 *  2. data:/blob:/about: 内存资源交回 WebView；其他非 HTTPS 协议拒绝；
 *  3. 拦截响应必须禁缓存（`Cache-Control: no-store`）+ 页面 URL 带版本号。
 */
internal const val PREVIEW_HOST = "office.panelfm"
internal const val PREVIEW_BASE_URL = "https://office.panelfm/office/"

/** 每个 kind 的「文件字节」MIME（`/doc/current` 用）。 */
internal fun previewMimeOfKind(kind: String): String = when (kind) {
    OfficeFormats.KIND_DOCX -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    OfficeFormats.KIND_XLSX -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    OfficeFormats.KIND_PPTX -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
    RenderFormats.KIND_MARKDOWN -> "text/markdown"
    RenderFormats.KIND_CSV -> "text/csv"
    else -> "application/octet-stream"
}

/** 只服务两种请求：`/doc/current`（文件字节）与 office 前缀下的 assets，其余一律 404。 */
internal class PreviewWebViewClient(
    private val context: Context,
    private val bytes: ByteArray,
    private val kind: String,
    private val onPageError: (String) -> Unit,
) : WebViewClient() {

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
        val url = request.url ?: return null
        val scheme = url.scheme?.lowercase()
        // ⚠️ 非 http(s)（data: / blob: / about: …）必须返回 null 交回 WebView：
        // 早期实现一律回 404，主文档直接 ERR_HTTP_RESPONSE_CODE_FAILURE（整页打不开）。
        if (scheme == "data" || scheme == "blob" || scheme == "about") return null
        if (scheme != "https" || url.host != PREVIEW_HOST || url.port !in listOf(-1, 443)) return notFound()
        val path = url.path.orEmpty()
        return when {
            path == "/doc/current" -> WebResourceResponse(
                previewMimeOfKind(kind),
                if (previewMimeOfKind(kind).startsWith("text/")) "utf-8" else null,
                200,
                "OK",
                NO_STORE,
                ByteArrayInputStream(bytes),
            )
            path == "/office" || path == "/office/" || path == "/office/index.html" -> serveAsset("index.html")
            path.startsWith("/office/") -> serveAsset(path.removePrefix("/office/"))
            else -> notFound()
        }
    }

    /** 文件中的链接不能导航到新页面或执行 javascript:/intent:。 */
    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true

    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
        if (request.isForMainFrame) {
            onPageError("预览页加载失败：${error.description}（${error.errorCode}）")
        }
    }

    override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
        if (request.isForMainFrame) {
            onPageError("预览页加载失败：HTTP ${response.statusCode}")
        }
    }

    private fun serveAsset(assetPath: String): WebResourceResponse {
        // 归一化：去掉空段与 "."，遇到 ".." 直接拒绝（防目录穿越；AssetManager 不认 "./" 这类路径）
        val segments = assetPath.split('/').filter { it.isNotEmpty() && it != "." }
        if (segments.any { it == ".." }) return notFound()
        val normalized = segments.joinToString("/")
        if (normalized.isEmpty()) return notFound()
        return runCatching {
            val mime = when (assetPath.substringAfterLast('.', "").lowercase()) {
                "html" -> "text/html"
                "js" -> "application/javascript"
                "css" -> "text/css"
                "json" -> "application/json"
                else -> "application/octet-stream"
            }
            val encoding = if (mime.startsWith("text/") || mime == "application/javascript" || mime == "application/json") "utf-8" else null
            WebResourceResponse(mime, encoding, 200, "OK", NO_STORE, context.assets.open("office/$normalized"))
        }.getOrElse { notFound() }
    }

    private fun notFound(): WebResourceResponse =
        WebResourceResponse("text/plain", "utf-8", 404, "Not Found", NO_STORE, ByteArrayInputStream(ByteArray(0)))

    private companion object {
        /**
         * 拦截响应必须显式禁缓存（v2.0.3）：页面 / 脚本 URL 恒定，WebView 的 HTTP 缓存
         * 可能把旧版 `viewer.js` 一直喂给页面 —— 表现是「升级后行为完全没变、新版逻辑没执行」。
         * 页面 URL 侧还有一个 `&v=<版本号>` 双保险（见 [PreviewWebView] 的 loadUrl）。
         */
        val NO_STORE = mapOf(
            "Cache-Control" to "no-store, no-cache, must-revalidate",
            "Pragma" to "no-cache",
            "Content-Security-Policy" to "default-src 'none'; script-src 'self'; connect-src https://office.panelfm; img-src 'self' data: blob:; style-src 'self' 'unsafe-inline'; font-src 'self' data: blob:; object-src 'none'; frame-src 'none'; worker-src 'none'; base-uri 'none'; form-action 'none'",
            "Referrer-Policy" to "no-referrer",
            "X-Content-Type-Options" to "nosniff",
        )
    }
}

/** 统一的预览 WebView（Office / Markdown / CSV 共用）：设置、控制台转发、URL 拼装。 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun PreviewWebView(
    kind: String,
    bytes: ByteArray,
    forceText: Boolean,
    logs: MutableList<String>,
    onPageError: (String) -> Unit,
) {
    val dark = LocalPanelDarkTheme.current
    AndroidView(
        factory = { ctx ->
            WebView(ctx).apply {
                settings.javaScriptEnabled = true
                // 纯离线只读预览：不要文件/内容访问、不要 JS 桥；DOM storage 开着
                // （个别渲染库会摸 sessionStorage，且页面只加载我们自己的资产、不联网）
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                // 复审 F20：显式关掉两条 file:// URL 的同源放宽（纵深防御；页面全部走
                // 拦截器提供的同一 https 源，不依赖 file:// 加载）
                settings.allowFileAccessFromFileURLs = false
                settings.allowUniversalAccessFromFileURLs = false
                settings.domStorageEnabled = true
                settings.setSupportZoom(true)
                settings.builtInZoomControls = true
                settings.displayZoomControls = false
                settings.useWideViewPort = true
                // 布局由页面按文件类型适配，概览缩放会把表格/长段落缩成小字。
                settings.loadWithOverviewMode = false
                setBackgroundColor(if (dark) 0xFF17191C.toInt() else 0xFFF2F2F2.toInt())
                webViewClient = PreviewWebViewClient(ctx, bytes, kind, onPageError)
                webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                        Logx.d("PreviewWeb", "${msg.message()} @${msg.sourceId()}:${msg.lineNumber()}")
                        // 同时留一份给「预览诊断」（用户可复制回传；见 PreviewDiagnosticsDialog）
                        logs.add("${msg.message()} @${msg.sourceId()}:${msg.lineNumber()}".take(500))
                        if (logs.size > 200) logs.removeAt(0)
                        return true
                    }
                }
                // 主页面走同源 https + 拦截（不要用 loadDataWithBaseURL：主文档是 data: URL，
                // 一旦被拦截返回非 2xx 就整页 ERR_HTTP_RESPONSE_CODE_FAILURE）。
                // `&v=<版本号>` 破缓存（v2.0.3）：改版后页面/脚本可能被 WebView 缓存成旧版，
                // 导致「新版逻辑根本没执行」（拦截器侧同时补了 Cache-Control: no-store）。
                val url = PREVIEW_BASE_URL + "index.html?kind=" + kind +
                    "&v=" + com.u707t.panelfm.BuildConfig.VERSION_NAME +
                    "&theme=" + (if (dark) "dark" else "light") +
                    (if (forceText) "&mode=text" else "")
                loadUrl(url)
            }
        },
        onRelease = { webView -> runCatching { webView.destroy() } },
        modifier = Modifier.fillMaxSize(),
    )
}

/** 诊断报告（纯文本，可复制）：版本 / 引擎 / 渲染模式 / 页面控制台最近若干条 */
internal fun buildPreviewDiagnosticsReport(
    context: Context,
    item: FileMetadata,
    kind: String,
    forceText: Boolean,
    pageError: String?,
    logs: List<String>,
): String = buildString {
    appendLine("PanelFM ${com.u707t.panelfm.BuildConfig.VERSION_NAME}")
    appendLine("文件：${item.name}（${Fmt.size(item.size)}，kind=$kind）")
    val autoMode = if (kind == OfficeFormats.KIND_DOCX) "自动（标准→兼容→纯文本）" else "自动"
    appendLine("渲染模式：${if (forceText) "纯文本（手动）" else autoMode}")
    appendLine(
        "WebView：" + runCatching {
            val p = WebView.getCurrentWebViewPackage()
            "${p?.packageName} ${p?.versionName}"
        }.getOrDefault("未知")
    )
    appendLine(
        "系统 UA：" + runCatching { WebSettings.getDefaultUserAgent(context) }.getOrDefault("未知")
    )
    pageError?.let { appendLine("页面错误：$it") }
    append("---- 页面控制台（最近 ${logs.size} 条）----")
    logs.forEach { append('\n').append(it) }
}

/** 预览诊断弹窗：把现场信息摊开 + 一键复制 + 一键切「纯文本预览」（老引擎渲染不可用时先保证能读）。 */
@Composable
internal fun PreviewDiagnosticsDialog(
    report: String,
    forceText: Boolean,
    onToggleTextMode: () -> Unit,
    onDismiss: () -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("预览诊断") },
        text = {
            Column(
                Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    report,
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { clipboard.setText(AnnotatedString(report)) }) {
                Text("复制诊断信息")
            }
        },
        dismissButton = {
            Row {
                TextButton(onClick = onToggleTextMode) {
                    Text(if (forceText) "切回排版预览" else "纯文本预览")
                }
                TextButton(onClick = onDismiss) { Text("关闭") }
            }
        },
    )
}

/**
 * 读取文件字节（带大小上限）。
 *
 * ⚠️ 上限必须**判定在读取过程中**，不能只看 `item.size`：远端 VFS / 压缩包条目的
 * size 可能是 -1（未知，见 `FileMetadata.size` 默认值与 `ArchiveVfs` 的 gz 分支），
 * 这时 `item.size > max` 恒为 false —— 旧实现会把「前 max 字节」当整份文档交给渲染器，
 * 用户看到的是**被截断的文档**（表格少一半、PPT 缺页），而且没有任何提示。
 * 现在统一走 `readBounded`（多读 1 字节即可区分「正好 max」与「超过 max」），
 * 与编辑器同一口径。
 */
internal suspend fun readPreviewBytes(container: AppContainer, item: FileMetadata, max: Long): ByteArray {
    if (definitelyExceeds(item.size, max)) throw tooLargeForPreview(max)
    // resolveSession：会话被回收 / URI 丢过连接号时自动重连（与预览页一致，
    // 旧写法只用 locator.find，网络盘放一会儿再进来会直接报「会话不可用」）
    val vfs = container.resolveSession(item.uri) ?: throw IllegalStateException("会话不可用")
    val reader = vfs.openRead(item.uri)
    try {
        return readBounded(max) { buf, off, len -> reader.read(buf, off, len) }
            ?: throw tooLargeForPreview(max)
    } finally {
        runCatching { reader.close() }
    }
}

private fun tooLargeForPreview(max: Long) = IllegalStateException(
    "文件超过 ${Fmt.size(max)}，暂不支持内置预览。\n\n请用「打开方式…」交给外部应用。",
)
