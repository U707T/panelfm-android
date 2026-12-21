package com.u707t.panelfm.ui.preview

import android.content.Intent
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntSize
import com.u707t.panelfm.core.ui.safeAreaPadding
import com.u707t.panelfm.core.ui.MtScreenTopBar
import com.u707t.panelfm.core.ui.MtIcon
import com.u707t.panelfm.core.ui.MtIconButton
import com.u707t.panelfm.AppContainer
import com.u707t.panelfm.core.common.MimeTypes
import com.u707t.panelfm.core.common.ImageTransform
import com.u707t.panelfm.core.common.imageDoubleTapTransform
import com.u707t.panelfm.core.common.imageIsPannable
import com.u707t.panelfm.core.common.imageTransform
import com.u707t.panelfm.core.common.imageViewportMetrics
import com.u707t.panelfm.core.common.RenderFormats
import com.u707t.panelfm.core.common.SqliteFormats
import com.u707t.panelfm.core.model.ConflictPolicy
import com.u707t.panelfm.core.model.TransferOp
import com.u707t.panelfm.core.ui.ErrorState
import com.u707t.panelfm.core.ui.LoadingState
import com.u707t.panelfm.core.vfs.FileMetadata
import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.core.vfs.local.LocalVolumes
import com.u707t.panelfm.open.selfExclusion
import com.u707t.panelfm.ui.browser.PaneSide
import com.u707t.panelfm.ui.browser.enqueueDetailed
import com.u707t.panelfm.ui.browser.revealIn
import com.u707t.panelfm.ui.browser.transferRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File
import com.u707t.panelfm.core.ui.ClaudeDropdownMenu
import com.u707t.panelfm.core.ui.ClaudeMenuItem

/**
 * 预览调度：按 MIME / 扩展名分派到 播放器 / 编辑器 / 字体 / 图片 / 文本。
 *  - 播放器、编辑器、字体预览自带整屏界面（整页接管，不再叠加外壳）
 *  - 顶栏 ⋮ 菜单按文件类型给项（文本/代码/未识别 → 文本+编辑；字体/PDF/APK → 各自入口；本地文件 → 外部应用）
 */
@androidx.media3.common.util.UnstableApi
@Composable
fun PreviewScreen(container: AppContainer, request: PreviewRequest, onBack: () -> Unit) {
    val uri = request.uri
    // 记录「当前打开着的文件」，同时落一条**加载租约**：
    // 加载走完才算这次打开是稳定的；进程在加载期间被系统杀掉（ANR / OOM / 卡死）时
    // 租约撤不掉，下次启动据此跳过自动恢复 —— 避免「打开就卡死 → 重启又打开」的循环。
    // 用户主动返回（onDispose）会清掉这条记录与租约，所以「看完返回列表再退出」不会自动跳回。
    val leaseAt = remember { arrayOfNulls<Long>(1) }
    // 「这次装载真的走完」的标记：由查看器回调（编辑器整篇装载结束时最慢，见 EditorScreen 的
    // onLoadSettled；其余查看器在元数据 / 模式解析完成后就算走完）。
    val contentReady = remember(request) { mutableStateOf(false) }
    LaunchedEffect(request) {
        // 压缩包内文件不写自动恢复记录 / 加载租约：重启后宿主包要先重新挂载（远程包还要整包下载）
        // 才能 stat，挂载时序不确定；而包内文本往往很大，自动恢复会把「解压 + 整篇装载 +
        // 格式化副本」的内存峰值再演一遍（2026-12-08 压缩包内格式化闪退修复）。
        // 不记录就不会自动恢复；用户仍可从列表手动打开。
        if (resumeBlockedForScheme(uri.scheme)) return@LaunchedEffect
        val at = runCatching { container.prefs.saveLastOpenedPreview(request.mode.name, uri.toString()) }
            .getOrNull() ?: return@LaunchedEffect
        leaseAt[0] = at
        runCatching { container.prefs.markPreviewOpenLease(at) }
        try {
            // 撤租约改由「内容就绪」驱动：旧实现固定 delay(5 s) 后无条件撤，与这次装载是否走完
            // 无关 —— 远程 / 压缩包 / 大文本预览超过 5 秒时，第 5 秒就失去保护，v2.8.9 想堵的
            // 崩溃循环仍可能复现（审计 🟡）。
            //
            // 但「就绪」只是元数据 / 模式解析完（编辑器是整篇装载结束），不等于首帧内容已画出来：
            // PDF / 图片 / EPUB 的解码与渲染排在后面几帧，被 native OOM / ANR 杀掉时没有 uncaught
            // 日志，只能靠租约识别。所以分两段：先等就绪（最多 30 秒），就绪后再守
            // [PREVIEW_LOAD_LEASE_MIN_HOLD_MILLIS]（首帧渲染窗口），不能一到就撤（复核阻塞 1）。
            if (!contentReady.value) {
                kotlinx.coroutines.withTimeoutOrNull(previewLeaseHoldMs(contentReady = false)) {
                    androidx.compose.runtime.snapshotFlow { contentReady.value }
                        .first { it }
                }
            }
            kotlinx.coroutines.delay(previewLeaseHoldMs(contentReady = true))
        } finally {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                runCatching { container.prefs.clearPreviewOpenLease(at) }
            }
        }
    }
    androidx.compose.runtime.DisposableEffect(uri) {
        onDispose {
            // 带「期望值」清理：只清仍是我们离开时那一条记录 ——
            // 快速「返回 → 打开新文件」时，异步的 clear 可能晚于新 save 执行，
            // 无条件清理会把新记录误删（2026-10-08 重审 §2）。
            runCatching {
                container.scope.launch {
                    container.prefs.clearLastOpenedPreview(uri.toString())
                    leaseAt[0]?.let { container.prefs.clearPreviewOpenLease(it) }
                }
            }
        }
    }

    // 同一路由调用点可能切换文件或显式模式。重新创建整个查看器子树，
    // 不只清外壳状态，也取消旧媒体/编辑器/WebView 的效果。
    key(request) {
        PreviewRequestContent(container, request, onBack, onContentReady = { contentReady.value = true })
    }
}

@androidx.media3.common.util.UnstableApi
@Composable
private fun PreviewRequestContent(
    container: AppContainer,
    request: PreviewRequest,
    onBack: () -> Unit,
    /** 这次装载走完（元数据 / 模式解析完成，或查看器自己报就绪）→ 外壳撤回加载租约。 */
    onContentReady: () -> Unit = {},
) {
    val uri = request.uri
    val context = LocalContext.current
    var meta by remember { mutableStateOf<FileMetadata?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    /**
     * 首屏 stat 失败（可重试）。
     *
     * 与 [error] 分开：`error` 是菜单动作的即时提示（「文件不存在」「没有可用的应用」…），
     * 那些重试没有意义。首屏失败恰恰相反 —— 多半是网络会话刚被空闲回收，
     * 重来一次就能连上；旧实现只给一屏死文案，用户唯一出路是退出重进。
     */
    var loadError by remember { mutableStateOf<String?>(null) }
    /** 点「重试」自增 → 重新跑一次首屏装载（stat） */
    var retryToken by remember { mutableStateOf(0) }
    var effective by remember { mutableStateOf(request.mode) }
    var modeMenu by remember { mutableStateOf(false) }

    LaunchedEffect(uri, retryToken) {
        loadError = null
        try {
            // resolveSession：会话被回收 / URI 丢过连接号时自动重连，避免整页变成
            // 「会话不可用」而用户什么都没法做
            val loaded = kotlinx.coroutines.withContext(container.dispatchers.io) {
                val vfs = container.resolveSession(uri) ?: throw IllegalStateException("会话不可用")
                vfs.stat(uri)
            }
            currentCoroutineContext().ensureActive()
            meta = loaded
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            loadError = (e as? com.u707t.panelfm.core.vfs.VfsException)?.userMessage ?: (e.message ?: "读取失败")
        }
    }

    val item = meta
    // 图片预览可以左右翻页：翻页后顶栏标题与「定位到文件 / 外部应用」必须作用于当前那张，
    // 而不是入参文件（v2.7.6，审计 🟡10）。非图片模式不会置位，回落到入参。
    var pagedItem by remember(uri) { mutableStateOf<FileMetadata?>(null) }
    val shownItem = pagedItem ?: item
    val shownUri = shownItem?.uri ?: uri
    val resolved: PreviewMode? = if (item != null && !item.isDirectory) {
        var r = effective
        if (r == PreviewMode.AUTO) {
            val kind = MimeTypes.kindOf(item.extension)
            r = when {
                // 未识别但确实是数据库 → SQLite 浏览（别把二进制当文本预览显示一屏乱码）
                kind == MimeTypes.Kind.OTHER && SqliteFormats.isSqlite(item.extension) -> PreviewMode.SQLITE
                kind == MimeTypes.Kind.IMAGE -> PreviewMode.IMAGE
                kind == MimeTypes.Kind.AUDIO || kind == MimeTypes.Kind.VIDEO -> PreviewMode.MEDIA
                kind == MimeTypes.Kind.FONT -> PreviewMode.FONT
                // MT 的 PDF 走内置查看器；PanelFM 用系统 PdfRenderer（只读，非逆向）
                kind == MimeTypes.Kind.PDF -> PreviewMode.PDF
                // APK：只读信息（PackageManager 解析），不做 dex/arsc 编辑
                kind == MimeTypes.Kind.APK -> PreviewMode.APK_INFO
                // 文本 / 代码 / 未识别 → 编辑器（v2.0.17：文本只有一个页面，查看与编辑合一）
                kind == MimeTypes.Kind.TEXT || kind == MimeTypes.Kind.CODE -> PreviewMode.EDITOR
                // Office 文档（docx/xlsx/pptx；旧 .doc/.ppt 进页面后给说明）：只读文档预览
                kind == MimeTypes.Kind.DOCUMENT -> PreviewMode.OFFICE
                // 未识别格式：同样交给编辑器（打开趟数由 EditorScreen 的打开档位把关）
                else -> PreviewMode.EDITOR
            }
        }
        r
    } else null
    // 非编辑器查看器：元数据 + 模式都解析完，这次打开就算「装载走完」，可以提前撤加载租约。
    // 编辑器整篇装载（setText 建文档）最慢，继续由它装载结束后自己回调（onLoadSettled）。
    LaunchedEffect(item, resolved) {
        if (item != null && resolved != null && resolved != PreviewMode.EDITOR) onContentReady()
    }
    // 独立整屏界面（自带顶栏）：播放器 / 编辑器 / 字体预览
    if (item != null && resolved != null) {
        when (resolved) {
            PreviewMode.MEDIA -> {
                MediaScreen(container, item.uri, item.name, onBack = onBack)
                return
            }
            PreviewMode.EDITOR -> {
                com.u707t.panelfm.ui.editor.EditorScreen(
                    container,
                    item.uri,
                    onBack = onBack,
                    onLoadSettled = onContentReady,
                )
                return
            }
            PreviewMode.FONT -> {
                FontScreen(container, item.uri, onBack = onBack)
                return
            }
            PreviewMode.PDF -> {
                PdfScreen(container, item, onBack = onBack)
                return
            }
            PreviewMode.APK_INFO -> {
                ApkInfoScreen(container, item, onBack = onBack)
                return
            }
            PreviewMode.OFFICE -> {
                OfficeScreen(container, item, onBack = onBack)
                return
            }
            PreviewMode.RENDER -> {
                RenderScreen(container, item, onBack = onBack)
                return
            }
            PreviewMode.SQLITE -> {
                SqliteScreen(container, item, onBack = onBack)
                return
            }
            PreviewMode.EPUB -> {
                EpubScreen(container, item, onBack = onBack)
                return
            }
            else -> Unit
        }
    }

    Column(Modifier.fillMaxSize().safeAreaPadding()) {
        // 顶栏：← 返回 · 文件名（单行省略，不会被按钮挤成竖排）· ⋮
        MtScreenTopBar(
            title = shownItem?.name ?: uri.name,
            onBack = onBack,
        ) {
            Box {
                MtIconButton(
                    icon = MtIcon.MORE,
                    contentDescription = "更多菜单",
                    onClick = { modeMenu = true },
                )
                ClaudeDropdownMenu(expanded = modeMenu, onDismissRequest = { modeMenu = false }) {
                    // 菜单按类型给项：文本/代码/未识别 → 只有「编辑文本」（v2.0.17：不再有文本查看器页面）；
                    // 字体/PDF/APK → 各自入口；本地文件才有「外部应用」。
                    // 媒体/图片/压缩包在当前查看器里即可，不再堆无关入口。
                    val kind = item?.extension?.let { MimeTypes.kindOf(it) }
                    val textLike = kind == null ||
                        kind == MimeTypes.Kind.TEXT || kind == MimeTypes.Kind.CODE || kind == MimeTypes.Kind.OTHER
                    if (textLike) {
                        ClaudeMenuItem(
                            label = "编辑文本",
                            icon = MtIcon.EDIT,
                            checked = resolved == PreviewMode.EDITOR,
                        ) { effective = PreviewMode.EDITOR; modeMenu = false }
                    }
                    if (kind == MimeTypes.Kind.DOCUMENT) {
                        ClaudeMenuItem(
                            label = "文档预览",
                            icon = MtIcon.DESC,
                            checked = resolved == PreviewMode.OFFICE,
                        ) { effective = PreviewMode.OFFICE; modeMenu = false }
                    }
                    // Markdown / CSV：渲染预览（marked / SheetJS；默认进编辑器，可在这里或「打开方式」里切）
                    if (item != null && RenderFormats.isRenderable(item.extension)) {
                        ClaudeMenuItem(
                            label = "渲染预览",
                            icon = MtIcon.WEB,
                            checked = resolved == PreviewMode.RENDER,
                        ) { effective = PreviewMode.RENDER; modeMenu = false }
                    }
                    // SQLite 数据库：只读浏览
                    if (item != null && SqliteFormats.isSqlite(item.extension)) {
                        ClaudeMenuItem(
                            label = "SQLite 浏览",
                            icon = MtIcon.FILE,
                            checked = resolved == PreviewMode.SQLITE,
                        ) { effective = PreviewMode.SQLITE; modeMenu = false }
                    }
                    if (kind == MimeTypes.Kind.FONT) {
                        ClaudeMenuItem(
                            label = "字体",
                            icon = MtIcon.FONT,
                            checked = resolved == PreviewMode.FONT,
                        ) { effective = PreviewMode.FONT; modeMenu = false }
                    }
                    if (kind == MimeTypes.Kind.PDF) {
                        ClaudeMenuItem(
                            label = "PDF",
                            icon = MtIcon.DESC,
                            checked = resolved == PreviewMode.PDF,
                        ) { effective = PreviewMode.PDF; modeMenu = false }
                    }
                    if (kind == MimeTypes.Kind.APK) {
                        ClaudeMenuItem(
                            label = "APK 信息",
                            icon = MtIcon.ANDROID,
                            checked = resolved == PreviewMode.APK_INFO,
                        ) { effective = PreviewMode.APK_INFO; modeMenu = false }
                    }
                    if (item != null && uri.scheme == "local" &&
                        uri.authority == LocalVolumes.AUTHORITY_INCOMING
                    ) {
                        ClaudeMenuItem(label = "保存到当前窗格", icon = MtIcon.SAVE) {
                            modeMenu = false
                            saveIncomingToCurrentPane(container, item)
                        }
                    }
                    // 「定位此文件」：跳回列表并高亮它（不进多选，只是指路）。
                    // 必须 onBack()：只改 browser 状态而不离开预览页，用户看不到任何变化。
                    // 用 shownUri：图片翻页后作用于当前那张（v2.7.6，审计 🟡10）。
                    if (shownUri.scheme == "local") {
                        ClaudeMenuItem(label = "定位到文件", icon = MtIcon.FOLDER) {
                            modeMenu = false
                            val parent = shownUri.parent
                            if (parent == null) {
                                error = "该文件位于根目录，无法定位"
                            } else {
                                container.browser.revealIn(
                                    container.browser.state.value.focused,
                                    parent,
                                    shownUri,
                                    connectionId = null,
                                    label = null,
                                )
                                onBack()
                            }
                        }
                    }
                    if (shownUri.scheme == "local") {
                        ClaudeMenuItem(label = "外部应用", icon = MtIcon.SHARE) {
                            modeMenu = false
                            val file = runCatching { File(container.localVfs.absolutePath(shownUri)) }.getOrNull()
                            if (file == null || !file.exists()) {
                                error = "文件不存在（可能已被移动或删除）"
                            } else {
                                val shareUri = com.u707t.panelfm.open.fileProviderUri(context, file)
                                if (shareUri == null) {
                                    error = "无法生成打开链接"
                                } else {
                                    val intent = Intent(Intent.ACTION_VIEW)
                                        .setDataAndType(shareUri, shownItem?.mimeType ?: "*/*")
                                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        // 不把 PanelFM 自己列进「外部应用」（新增 ACTION_VIEW filter 后会自环）
                                        .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, selfExclusion(context))
                                    // 旧实现失败时静默（用户以为点了没反应）
                                    runCatching { context.startActivity(intent) }
                                        .onFailure { error = "没有可用的应用打开该文件类型" }
                                }
                            }
                        }
                    }
                }
            }
        }

        when {
            error != null -> ErrorState(error!!)
            // 首屏装载失败：给「重试」而不是一屏死文案（retryToken 触发上面的 LaunchedEffect）
            loadError != null -> ErrorState(
                loadError!!,
                actionLabel = "重试",
                onAction = { retryToken++ },
            )
            item == null -> LoadingState()
            item.isDirectory -> Text("这是一个文件夹：${uri.displayPath}", Modifier.padding(16.dp))
            else -> when (resolved) {
                PreviewMode.IMAGE -> ImagePreview(container, item) { pagedItem = it }
                PreviewMode.ARCHIVE -> Text("压缩包：请返回列表后点击它进入内部浏览", Modifier.padding(16.dp))
                PreviewMode.SYSTEM -> Text("已交给系统应用打开（若未弹出，请检查是否有可用应用）", Modifier.padding(16.dp))
                PreviewMode.OFFICE -> Text("文档预览（只读）", Modifier.padding(16.dp))
                // v2.0.17 起文本 / 未识别都走编辑器（上面已 return），这里只剩「没有内置查看器」的兜底
                else -> ErrorState("没有可用的内置查看器，可用「打开方式」换一个")
            }
        }
    }
}

/**
 * 图片预览（复刻 MT）：
 *  - **同目录图片组成播放列表：左右滑动切换上一张 / 下一张**（MT 同款）
 *  - **默认视图：小图按原始像素显示（不再拉满整屏），大图适合屏幕**
 *  - 双击切换默认视图 / 放大（大图 2.5× Fit，小图铺满），捏合可继续放大到 5×、小图可缩到 1/4
 *  - 画面超出视口后才暂停翻页并允许拖动查看
 *  - 大图流式采样解码（不整包进内存）
 */
@Composable
private fun ImagePreview(
    container: AppContainer,
    item: FileMetadata,
    /** 当前页变化回调：把「正在看的那张」回传给外层，供顶栏标题与菜单动作用（审计 🟡10）。 */
    onPageChanged: (FileMetadata) -> Unit,
) {
    // 当前图片立即开始解码；目录列表在后台补齐，慢网络不挡住第一张。
    var siblings by remember(item.uri) { mutableStateOf(ImagePreviewSnapshot(listOf(item))) }
    // pageCount 不能直接读取 siblings：快照通知可能先让 Pager 看到新数量，
    // 而 key/内容仍捕获上一轮的单图列表（Index: 1, Size: 1）。三者统一捕获本轮快照。
    val pages = siblings
    var initialImageReady by remember(item.uri) { mutableStateOf(false) }
    val pagerState = androidx.compose.foundation.pager.rememberPagerState(pageCount = { pages.size })
    var zoomed by remember(item.uri) { mutableStateOf(false) }

    LaunchedEffect(item.uri, initialImageReady) {
        if (!initialImageReady) return@LaunchedEffect
        val parent = item.uri.parent
        val list = if (parent == null) emptyList() else try {
            val vfs = container.resolveSession(parent)
            if (vfs == null) {
                emptyList()
            } else {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    vfs.list(parent).filter {
                        !it.isDirectory && MimeTypes.kindOf(it.extension) == MimeTypes.Kind.IMAGE
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }
        val effective = if (list.any { it.uri == item.uri }) list else listOf(item)
        siblings = ImagePreviewSnapshot(effective)
        // 同一帧把初始文件定位到新列表里的下标，避免先显示目录第一张再跳回。
        pagerState.requestScrollToPage(effective.indexOfFirst { it.uri == item.uri }.coerceAtLeast(0))
    }

    LaunchedEffect(pagerState.currentPage, pages) {
        pages.itemAt(pagerState.currentPage)?.let(onPageChanged)
    }

    Box(Modifier.fillMaxSize().clipToBounds().background(androidx.compose.ui.graphics.Color.Black)) {
        androidx.compose.foundation.pager.HorizontalPager(
            state = pagerState,
            // 放大状态下禁止翻页（让双指平移 / 拖动查看细节优先）
            userScrollEnabled = !zoomed,
            key = { pages.keyAt(it) },
            modifier = Modifier.fillMaxSize(),
        ) { page ->
            val pageItem = pages.itemAt(page) ?: return@HorizontalPager
            ImagePage(
                container = container,
                item = pageItem,
                active = page == pagerState.currentPage,
                onZoomed = { zoomed = it },
                onReady = { if (pageItem.uri == item.uri) initialImageReady = true },
            )
        }
        // 页码 + 文件名（MT 观感：底部小字）
        if (pages.size > 1) {
            Text(
                "${pagerState.currentPage + 1} / ${pages.size} · ${pages.itemAt(pagerState.currentPage)?.name.orEmpty()}",
                style = MaterialTheme.typography.labelSmall,
                color = androidx.compose.ui.graphics.Color.White.copy(alpha = 0.85f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 12.dp)
                    .background(androidx.compose.ui.graphics.Color(0x66000000), RoundedCornerShape(10.dp))
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            )
        }
    }
}

/**
 * 图片查看手势：捏合缩放 + 平移，且**画面没超出视口时把单指拖动让给外层 Pager**。
 *
 * 为什么不能直接用 `detectTransformGestures`：它一旦越过 touch slop 就会 consume 事件，
 * 于是「单指横滑切图」永远收不到事件 —— 缩放和翻页互相抢。
 * 这里只在 `zoom != 1`（双指）或「画面需要平移」时消费。
 */
private suspend fun PointerInputScope.detectZoomPan(
    isZoomed: () -> Boolean,
    onGesture: (pan: Offset, zoom: Float, centroid: Offset) -> Unit,
) = awaitEachGesture {
    awaitFirstDown(requireUnconsumed = false)
    do {
        val event = awaitPointerEvent()
        val zoom = event.calculateZoom()
        val pan = event.calculatePan()
        if (zoom != 1f || isZoomed()) {
            onGesture(pan, zoom, event.calculateCentroid(useCurrent = false))
            event.changes.forEach { if (it.positionChanged()) it.consume() }
        }
    } while (event.changes.any { it.pressed })
}

/**
 * 单张图片：**默认视图 = 小图原始像素 / 大图适合屏幕**，双击在「默认」与「放大」之间切换，
 * 捏合在 `默认 × [0.25, 5]`（小图上限为铺满）之间缩放，超出视口后可拖动查看。
 */
@Composable
private fun ImagePage(
    container: AppContainer,
    item: FileMetadata,
    active: Boolean,
    onZoomed: (Boolean) -> Unit,
    onReady: () -> Unit,
) {
    var bitmap by remember(item.uri) { mutableStateOf<android.graphics.Bitmap?>(null) }
    var error by remember(item.uri) { mutableStateOf<String?>(null) }
    var transform by remember(item.uri) { mutableStateOf(ImageTransform()) }
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    // 翻页只在「画面需要平移」时让位；小图默认尺寸和铺满时都应能单指滑走
    val pannable = bitmap?.let { bm ->
        imageIsPannable(bm.width, bm.height, viewport.width, viewport.height, transform)
    } == true
    LaunchedEffect(active, pannable, transform.scale) {
        if (active) onZoomed(pannable) else transform = ImageTransform()
    }
    LaunchedEffect(viewport, bitmap) {
        bitmap?.let { bm ->
            transform = imageTransform(bm.width, bm.height, viewport.width, viewport.height, transform)
        }
    }

    LaunchedEffect(item.uri) {
        try {
            bitmap = decodeSampled(container, item.uri)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: "解码失败"
        }
        onReady()
    }

    when {
        error != null -> ErrorState("图片预览失败：$error")
        bitmap == null -> LoadingState("解码中…")
        else -> {
            val bm = bitmap!!
            // ⚠️ 手势里必须读**当前**值：`pointerInput(bm)` 的 lambda 只在 bm 变化时重建，
            // 直接捕获 scale/offset 参数会永远停在首次组合时的 `1f` / `Zero`。
            // 旧实现就是这个问题：每个缩放事件都拿「1f × 本帧增量」→ 放大看不到、
            // 一松手就弹回 1x（用户观感就是「图片无法放大」）。
            val liveTransform by rememberUpdatedState(transform)
            // 默认视图的基准：小图 1:1 原始像素，大图 Fit（见 imageViewportMetrics）
            val metrics = imageViewportMetrics(bm.width, bm.height, viewport.width, viewport.height)
            Box(
                Modifier
                    .fillMaxSize()
                    .clipToBounds()
                    .background(if (bm.hasAlpha()) Color(0xFFB0B0B0) else Color.Black)
                    .onSizeChanged { viewport = it }
                    // 双击：默认视图 ↔ 放大（大图 2.5× Fit，小图铺满屏幕）
                    .pointerInput(bm) {
                        detectTapGestures(
                            onDoubleTap = { point ->
                                transform = imageDoubleTapTransform(
                                    bm.width, bm.height, size.width, size.height, liveTransform,
                                    focusX = point.x, focusY = point.y,
                                )
                            },
                        )
                    }
                    // 捏合缩放 + 平移：画面没超出视口时把**单指拖动**让给 HorizontalPager（翻页），
                    // 只在「双指（缩放）」或「画面需要平移」时消费事件 ——
                    // 否则缩放和翻页互相抢事件，两个都会失灵。
                    .pointerInput(bm) {
                        detectZoomPan(
                            isZoomed = {
                                imageIsPannable(
                                    bm.width, bm.height, size.width, size.height, liveTransform,
                                )
                            },
                            onGesture = { pan, zoom, centroid ->
                                transform = imageTransform(
                                    bm.width, bm.height, size.width, size.height, liveTransform,
                                    zoom = zoom, panX = pan.x, panY = pan.y,
                                    focusX = centroid.x, focusY = centroid.y,
                                )
                            },
                        )
                    },
                contentAlignment = Alignment.Center,
            ) {
                // 默认视图按 bitmap × base 直接排版（小图 1:1、大图 Fit），缩放只交给 graphicsLayer。
                // 不再「先 Fit 铺满、再乘 1/22 缩回去」—— 那会把小图放大二十多倍再缩采样，图标边缘发虚。
                val density = LocalDensity.current.density
                Image(
                    bitmap = bm.asImageBitmap(),
                    contentDescription = item.name,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .size(
                            width = (bm.width * metrics.base / density).dp,
                            height = (bm.height * metrics.base / density).dp,
                        )
                        .graphicsLayer {
                            scaleX = transform.scale
                            scaleY = transform.scale
                            translationX = transform.x
                            translationY = transform.y
                        },
                )
            }
        }
    }
}

/**
 * 图片解码：流式两遍读（边界 → 采样），不把整包读进 Java 堆 —— 超大图片 / 远程图片也不 OOM；
 * 最长边 ≤ [TARGET_MAX_EDGE] 采样。
 */
private suspend fun decodeSampled(container: AppContainer, uri: VfsUri): android.graphics.Bitmap {
    // SVG / SVGZ：BitmapFactory 不支持 SVG（历史上「登记为图片却打不开」），走 AndroidSVG（SvgDecode.kt）
    val ext = uri.name.substringAfterLast('.', "").lowercase()
    if (ext == "svg" || ext == "svgz") return decodeSvg(container, uri)
    return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        // openPreviewStream 是 suspend 的：先 resolveSession（会话被空闲回收 → 自动重连一次），
        // 再开流。两遍解码都在这条 IO 协程里，主线程不会被网络重连或读盘挡住。
        // 第一遍：读边界（BufferedInputStream 提供 mark/reset，BitmapFactory 需要）
        val (w, h) = openPreviewStream(container, uri).use { s ->
            val b = java.io.BufferedInputStream(s, 64 * 1024)
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeStream(b, null, opts)
            if (opts.outWidth <= 0 || opts.outHeight <= 0) {
                throw IllegalStateException("无法解码图片（不支持的格式或数据损坏）")
            }
            opts.outWidth to opts.outHeight
        }
        // 第二遍：按边界采样解码（流式读入，解码后位图最长边 ≤ 2048px）
        val sample = sampleToFit(w, h, TARGET_MAX_EDGE)
        openPreviewStream(container, uri).use { s ->
            val b = java.io.BufferedInputStream(s, 64 * 1024)
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeStream(b, null, opts) ?: throw IllegalStateException("无法解码图片")
        }
    }
}

internal fun sampleToFit(width: Int, height: Int, target: Int): Int {
    var sample = 1
    val longest = maxOf(width, height)
    while (longest / (sample * 2) >= target) sample *= 2
    return sample
}

/**
 * 「用其他应用打开」的接收副本 → 当前窗格。
 *
 * 只做最常见的「先存下来」：目标取当前焦点窗格的目录；压缩包 / 接收目录 / 只读 VFS
 * 直接给可行动提示，不建一个注定失败的任务。
 */
private fun saveIncomingToCurrentPane(container: AppContainer, item: FileMetadata) {
    val st = container.browser.state.value
    val dest = if (st.focused == PaneSide.LEFT) st.left.uri else st.right.uri
    if (dest.scheme == "archive") {
        container.browser.showStatus("当前窗格是压缩包，请先切到普通目录")
        return
    }
    if (dest.scheme == "local" && dest.authority == LocalVolumes.AUTHORITY_INCOMING) {
        container.browser.showStatus("当前窗格就是接收目录，请切到目标目录")
        return
    }
    val destVfs = container.locator.find(dest)
    if (destVfs != null && !destVfs.capabilities.writable) {
        container.browser.showStatus("当前窗格不可写入：${dest.displayPath}")
        return
    }
    // 直接入队，不走 enqueueChecked：
    // 空间不足 / 冲突的确认对话框挂在 BrowserDialogHost，预览页在它上面时不会被组合，
    // 用户会看到「已加入」却永远不开始。这里用 KEEP_BOTH 把冲突变成自动改名，
    // 空间不足则让任务正常失败并在任务页给出原因。
    // 走 enqueueDetailed 而不是裸 enqueue：引擎的「仅 Wi-Fi」门禁拒绝时不抛异常，
    // 裸调会走到 onSuccess 弹「已提交传输任务」，但任务列表里什么都没有。
    runCatching {
        container.browser.enqueueDetailed(
            container.browser.transferRequest(
                sources = listOf(item.uri),
                destDir = dest,
                op = TransferOp.COPY,
                conflict = ConflictPolicy.KEEP_BOTH,
            ),
        )
    }.onSuccess { enqueued ->
        // null = 被门禁拒绝，原因已由 enqueueGuarded 提示，不要再报一次「已提交」；
        // merged = 已有相同请求在跑，此时也已有「已合并到进行中的任务」提示。
        if (enqueued != null && !enqueued.merged) {
            container.browser.showStatus("已提交传输任务：保存到 ${dest.displayPath}")
        }
    }.onFailure {
        container.browser.showStatus("保存失败：${it.message ?: "无法创建传输任务"}")
    }
}

private const val TARGET_MAX_EDGE = 2048
