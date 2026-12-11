package com.u707t.panelfm.ui.preview

import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.createBitmap
import com.u707t.panelfm.AppContainer
import com.u707t.panelfm.materializeToCache
import com.u707t.panelfm.core.common.Fmt
import com.u707t.panelfm.core.common.CrashLog
import com.u707t.panelfm.core.common.nextPdfZoom
import com.u707t.panelfm.core.common.pdfViewportRenderSize
import com.u707t.panelfm.core.data.PrefsStore
import com.u707t.panelfm.core.data.ReaderPositionRetention
import com.u707t.panelfm.core.ui.ErrorState
import com.u707t.panelfm.core.ui.LoadingState
import com.u707t.panelfm.core.ui.MtIcon
import com.u707t.panelfm.core.ui.MtIconButton
import com.u707t.panelfm.core.ui.MtScreenTopBar
import com.u707t.panelfm.core.ui.safeAreaPadding
import com.u707t.panelfm.core.vfs.FileMetadata
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 内置 PDF 查看器（只读）。
 *
 * v2.7.0 补齐 MT 的三件事（旧实现只有「逐页滚动」）：
 *  - **缩放**：1 / 1.5 / 2 / 3 / 4 五档，换档**重新光栅化**（不是拉伸位图，
 *    见 [pdfViewportRenderSize]）；档位持久化到设置，下次打开沿用；
 *  - **跳页**：顶栏「页码」按钮 → 输入页码直接跳；底栏显示「第 N / M 页」并可前后翻；
 *  - **位置记忆**：离开时记下当前页 + 页内比例，下次打开回到原地（按文件 URI 记）。
 *
 * 还有**夜间反色**：白底 PDF 在暗环境里刺眼，反色只是渲染后做一次颜色反转，
 * 不碰原文件、不影响其它阅读器。
 *
 * 资源纪律不变：整篇共用一个 [PdfRenderer]，渲染与释放走**同一把锁**
 * （渲染器非线程安全，见 `PdfPager` 的 DisposableEffect 注释）。
 */
@Composable
fun PdfScreen(container: AppContainer, item: FileMetadata, onBack: () -> Unit) {
    var pdfFile by remember(item.uri) { mutableStateOf<File?>(null) }
    var error by remember(item.uri) { mutableStateOf<String?>(null) }
    var pageCount by remember(item.uri) { mutableIntStateOf(0) }
    var zoom by remember(item.uri) { mutableFloatStateOf(1f) }
    var nightMode by remember(item.uri) { mutableStateOf(false) }
    var restoredPosition by remember(item.uri) { mutableStateOf<PrefsStore.ReadingPosition?>(null) }
    var positionLoaded by remember(item.uri) { mutableStateOf(false) }
    var jumpRequest by remember(item.uri) { mutableStateOf<Int?>(null) }
    // 用户是否已经手动改过视图。设置读回来是异步的（DataStore first()），
    // 若在读回来之前用户就点了「夜间」/「放大」，那次写入不能被随后到达的旧值覆盖 ——
    // 否则观感是「点了夜间闪一下就回去了」，而且持久化里存的是用户的选择、界面显示的是旧值。
    var userAdjusted by remember(item.uri) { mutableStateOf(false) }

    // 1) 读回缩放 / 夜间 / 上次位置（三件都是持久化的，冷启动后仍生效）
    LaunchedEffect(item.uri) {
        runCatching {
            val view = container.prefs.pdfView()
            if (!userAdjusted) {
                zoom = view.zoom
                nightMode = view.nightMode
            }
            restoredPosition = container.prefs.readingPosition(item.uri.toString())
        }
        positionLoaded = true
    }

    // 2) 准备本地文件（本地直接引用；远程/压缩包先缓存）
    LaunchedEffect(item.uri) {
        runCatching {
            withContext(container.dispatchers.io) { materializePdf(container, item) }
        }.onSuccess { pdfFile = it }
            .onFailure { error = it.message ?: "无法读取 PDF" }
    }

    Column(Modifier.fillMaxSize().safeAreaPadding()) {
        MtScreenTopBar(
            title = item.name,
            subtitle = buildString {
                if (pageCount > 0) append("$pageCount 页 · ")
                append(Fmt.size(item.size))
                if (zoom > 1.01f) append(" · ${formatZoom(zoom)}")
            },
            onBack = onBack,
            actions = {
                if (pageCount > 0) {
                    MtIconButton(
                        icon = MtIcon.SEARCH,
                        contentDescription = "跳转到页码",
                        onClick = { jumpRequest = -1 },   // -1 = 打开对话框（真正的页码由对话框给出）
                    )
                    MtIconButton(
                        icon = MtIcon.EYE_OFF,
                        contentDescription = if (nightMode) "关闭夜间反色" else "夜间反色",
                        onClick = {
                            nightMode = !nightMode
                            userAdjusted = true
                            container.scope.launch {
                                container.prefs.setPdfView(PrefsStore.PdfView(zoom, nightMode))
                            }
                        },
                    )
                }
            },
        )

        when {
            error != null -> ErrorState("PDF 预览失败：$error")
            pdfFile == null -> LoadingState("正在打开 PDF…")
            else -> PdfPager(
                container = container,
                file = pdfFile!!,
                uriKey = item.uri.toString(),
                zoom = zoom,
                nightMode = nightMode,
                restored = restoredPosition,
                restorationReady = positionLoaded,
                jumpRequest = jumpRequest,
                onJumpConsumed = { jumpRequest = null },
                onPageCount = { pageCount = it },
                onZoomChange = { next ->
                    zoom = next
                    userAdjusted = true
                    container.scope.launch {
                        container.prefs.setPdfView(PrefsStore.PdfView(next, nightMode))
                    }
                },
            )
        }
    }
}

@Composable
private fun PdfPager(
    container: AppContainer,
    file: File,
    uriKey: String,
    zoom: Float,
    nightMode: Boolean,
    restored: PrefsStore.ReadingPosition?,
    restorationReady: Boolean,
    jumpRequest: Int?,
    onJumpConsumed: () -> Unit,
    onPageCount: (Int) -> Unit,
    onZoomChange: (Float) -> Unit,
) {
    var renderer by remember(file) { mutableStateOf<PdfRenderer?>(null) }
    val owned = remember(file) { arrayOfNulls<AutoCloseable>(2) }
    var pages by remember(file) { mutableIntStateOf(0) }
    var error by remember(file) { mutableStateOf<String?>(null) }
    val lock = remember(file) { Mutex() }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var currentPage by remember(file) { mutableIntStateOf(0) }
    var jumpDialog by remember { mutableStateOf(false) }

    // 页面离开组合 / 换文件时释放原生资源（与旧实现同口径：后台取锁再关，不在主线程等渲染）。
    DisposableEffect(file) {
        val disposeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        onDispose {
            disposeScope.launch {
                lock.withLock {
                    runCatching { owned[0]?.close() }; owned[0] = null
                    runCatching { owned[1]?.close() }; owned[1] = null
                }
            }
        }
    }

    LaunchedEffect(file) {
        try {
            val opened = withContext(Dispatchers.IO) {
                lock.withLock {
                    val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                    var pdf: PdfRenderer? = null
                    try {
                        val active = PdfRenderer(fd)
                        pdf = active
                        val count = active.pageCount
                        currentCoroutineContext().ensureActive()
                        owned[0] = active
                        owned[1] = fd
                        active to count
                    } catch (e: Exception) {
                        runCatching { pdf?.close() }
                        runCatching { fd.close() }
                        throw e
                    }
                }
            }
            renderer = opened.first
            pages = opened.second
            onPageCount(pages)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: "PDF 解析失败"
        }
    }

    // 位置恢复：等**页数与记忆位置都到齐**后跳一次。
    //
    // ⚠️ 这两个值是两条独立的异步来源（页数来自 PdfRenderer 打开，位置来自 DataStore），
    // 到达顺序不确定。旧写法 `if (pages <= 0 || restoredOnce) return; restoredOnce = true`
    // 会在页数先到时就把标志置位，随后到达的位置被静默丢弃 —— 表现为「位置记忆时灵时不灵」。
    // 现在用 `restoreApplied` 记录「是否已经跳成功」，只在真的拿到非空位置并跳过后才置位。
    var restoreApplied by remember(file) { mutableStateOf(false) }
    LaunchedEffect(pages, restored, restorationReady) {
        if (restoreApplied || pages <= 0 || !restorationReady) return@LaunchedEffect
        val target = restored?.index
        if (target != null && target in 0 until pages && !listState.isScrollInProgress &&
            listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0
        ) {
            restoreApplied = true
            listState.scrollToItem(target)
            currentPage = target
            // 恢复期间不要被「记录当前页」的观察者当成用户滚动而覆盖掉记忆
            kotlinx.coroutines.delay(50)
        } else {
            // 记忆页超出范围（文件被替换 / 页数变了）：不再重试
            restoreApplied = true
        }
    }

    // 记录当前页 + 落盘（节流：滚动停下 600ms 后写一次，不是每帧写库）。
    LaunchedEffect(listState, pages, restoreApplied) {
        if (pages <= 0) return@LaunchedEffect
        // 位置还没恢复完就先不记录：否则初始的 (0,0) 会把记忆覆盖成第 1 页。
        if (!restoreApplied) return@LaunchedEffect
        snapshotFlow { listState.firstVisibleItemIndex }
            .collectLatest { index ->
                currentPage = index.coerceIn(0, pages - 1)
                kotlinx.coroutines.delay(600)
                val fraction = if (pages > 1) currentPage.toFloat() / (pages - 1) else 0f
                container.prefs.saveReadingPosition(
                    uri = uriKey,
                    index = currentPage,
                    fraction = fraction,
                    // 「读完」= 停在最后一页（按页判定，不看比例：2 页文档第 1 页的 fraction
                    // 也是 0，过去会被当成读完而永远不记忆 —— 审计 P1-1）
                    finished = ReaderPositionRetention.pdfFinished(currentPage, pages),
                )
            }
    }

    // 跳页请求：顶栏按钮写 -1（= 打开对话框），对话框确认后写真实页码（1-based）。
    LaunchedEffect(jumpRequest, pages) {
        val request = jumpRequest ?: return@LaunchedEffect
        if (request < 0) {
            if (pages > 0) jumpDialog = true
            return@LaunchedEffect
        }
        if (pages <= 0) return@LaunchedEffect
        onJumpConsumed()
        val index = (request - 1).coerceIn(0, pages - 1)
        listState.scrollToItem(index)
        currentPage = index
    }

    if (jumpDialog && pages > 0) {
        PdfJumpDialog(
            pageCount = pages,
            onJump = { page ->
                jumpDialog = false
                onJumpConsumed()
                scope.launch {
                    val index = (page - 1).coerceIn(0, pages - 1)
                    listState.scrollToItem(index)
                    currentPage = index
                }
            },
            onDismiss = {
                jumpDialog = false
                onJumpConsumed()
            },
        )
    }

    when {
        error != null -> ErrorState("PDF 解析失败：$error")
        pages == 0 -> LoadingState("正在解析 PDF…")
        else -> Column(Modifier.fillMaxSize()) {
            // 放大后页面比屏幕宽：外层横向滚动承载「看右半边」的需求，
            // 纵向仍由 LazyColumn 翻页。zoom = 1 时横向滚动不会有可滚内容，无副作用。
            val hScroll = rememberScrollState()
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val viewportWidth = with(LocalDensity.current) { maxWidth.roundToPx().coerceAtLeast(1) }
                val pageWidth = maxWidth * zoom.coerceIn(1f, 4f)
                Box(Modifier.fillMaxSize().horizontalScroll(hScroll)) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .width(pageWidth)
                            .fillMaxHeight()
                            .background(if (nightMode) Color(0xFF101010) else Color(0xFF303030)),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(pages) { index ->
                            PdfPage(
                                renderer = renderer,
                                lock = lock,
                                index = index,
                                total = pages,
                                zoom = zoom,
                                viewportWidth = viewportWidth,
                                nightMode = nightMode,
                            )
                        }
                    }
                }
            }
            PdfBottomBar(
                currentPage = currentPage,
                total = pages,
                zoom = zoom,
                onPrev = {
                    scope.launch {
                        val target = (currentPage - 1).coerceAtLeast(0)
                        listState.scrollToItem(target); currentPage = target
                    }
                },
                onNext = {
                    scope.launch {
                        val target = (currentPage + 1).coerceAtMost(pages - 1)
                        listState.scrollToItem(target); currentPage = target
                    }
                },
                onZoomOut = { onZoomChange(nextPdfZoom(zoom, PrefsStore.PDF_ZOOM_STEPS, zoomIn = false)) },
                onZoomIn = { onZoomChange(nextPdfZoom(zoom, PrefsStore.PDF_ZOOM_STEPS, zoomIn = true)) },
            )
        }
    }
}

/** 底栏：页码 + 前后翻 + 缩放档（MT 的 PDF 底栏同款信息密度）。 */
@Composable
private fun PdfBottomBar(
    currentPage: Int,
    total: Int,
    zoom: Float,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onZoomOut: () -> Unit,
    onZoomIn: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
            .padding(horizontal = 8.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        MtIconButton(MtIcon.CHEVRON_L, "上一页", buttonSize = 40.dp, enabled = currentPage > 0, onClick = onPrev)
        Text(
            "第 ${currentPage + 1} / $total 页",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onZoomOut, enabled = zoom > PrefsStore.PDF_ZOOM_MIN + 0.01f) { Text("缩小") }
        Text(
            formatZoom(zoom),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        TextButton(onClick = onZoomIn, enabled = zoom < PrefsStore.PDF_ZOOM_MAX - 0.01f) { Text("放大") }
        MtIconButton(MtIcon.CHEVRON_R, "下一页", buttonSize = 40.dp, enabled = currentPage < total - 1, onClick = onNext)
    }
}

/** 单页渲染：进入组合时渲染，离开即释放位图。 */
@Composable
private fun PdfPage(
    renderer: PdfRenderer?,
    lock: Mutex,
    index: Int,
    total: Int,
    zoom: Float,
    viewportWidth: Int,
    nightMode: Boolean,
) {
    // 重绘期间保留上一帧及纸张比例，缩放/旋转时不闪回矮小加载行。
    var bitmap by remember(renderer, index) { mutableStateOf<Bitmap?>(null) }
    var failed by remember(renderer, index) { mutableStateOf(false) }

    LaunchedEffect(renderer, index, zoom, viewportWidth, nightMode) {
        val r = renderer ?: return@LaunchedEffect
        failed = false
        var pending: Bitmap? = null
        // 供失败日志用：预算前想要的像素 / 实际尝试分配的像素（0 = 还没算到那一步）
        var desiredW = 0
        var desiredH = 0
        var pixelW = 0
        var pixelH = 0
        try {
            val rendered = withContext(Dispatchers.IO) {
                lock.withLock {
                    currentCoroutineContext().ensureActive()
                    r.openPage(index).use { page ->
                        // 以实际视口宽度和缩放档确定像素数，再压进单页内存预算。
                        // 旧上限是 4M 像素（一页 ARGB_8888 = 16 MiB），滚动时 LazyColumn 会同时
                        // 保有多页、放大档峰值几十 MB —— 直接分发 OOM。这里的预算见
                        // `pdfPageSizeWithinBudget`（3M 像素 ≈ 12 MiB 一页）。
                        val desired = pdfViewportRenderSize(page.width, page.height, viewportWidth, zoom)
                        val (w, h) = pdfPageSizeWithinBudget(desired.first, desired.second)
                        desiredW = desired.first
                        desiredH = desired.second
                        pixelW = w
                        pixelH = h
                        val bmp = createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        pending = bmp
                        bmp.eraseColor(AndroidColor.WHITE)
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        if (nightMode) invertInPlace(bmp)
                        bmp
                    }
                }
            }
            bitmap = rendered
            pending = null
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            // `createBitmap` / `eraseColor` / `invertInPlace` 分配失败抛的是 `OutOfMemoryError`
            // （`Error`）。旧代码只 catch `Exception`，它会从 `LaunchedEffect` 冒到主线程默认
            // 处理器 → 进程闪退，而且 `CrashLog` 里没有任何上下文（审计 🟡）。
            failed = true
            // 上一帧先放掉：滚动时同时驻留多页位图，失败之后继续留着旧帧等于继续吃内存。
            bitmap = null
            runCatching {
                CrashLog.record(
                    "pdf",
                    t,
                    thread = Thread.currentThread().name,
                    extra = pdfRenderFailureExtra(
                        pageIndex = index,
                        pageCount = total,
                        zoom = zoom,
                        desiredWidth = desiredW,
                        desiredHeight = desiredH,
                        width = pixelW,
                        height = pixelH,
                        error = t,
                    ),
                )
            }
        } finally {
            pending?.recycle()
        }
    }

    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        when {
            failed -> Box(
                Modifier.fillMaxWidth().aspectRatio(1f / 1.4142f).padding(24.dp),
                contentAlignment = Alignment.Center,
            ) { Text("第 ${index + 1} 页渲染失败", color = Color.White) }

            bitmap == null -> Box(
                Modifier.fillMaxWidth().aspectRatio(1f / 1.4142f).padding(24.dp),
                contentAlignment = Alignment.Center,
            ) { Text("正在渲染第 ${index + 1} 页…", color = Color.White.copy(alpha = 0.7f)) }

            else -> {
                // 缩放必须体现在**布局宽度**上，不能只改位图分辨率：
                // 旧写法 `fillMaxWidth()` + `ContentScale.Fit` 会把任何分辨率的位图
                // 一律缩到屏宽 —— 放大档渲染得更清晰了，但视觉上「一点没变」。
                // 现在按 zoom 加宽，超出屏宽的部分由外层横向滚动承载。
                Image(
                    bitmap = bitmap!!.asImageBitmap(),
                    contentDescription = "PDF 第 ${index + 1} 页",
                    contentScale = ContentScale.FillWidth,
                    modifier = Modifier.fillMaxWidth().aspectRatio(bitmap!!.width.toFloat() / bitmap!!.height),
                )
            }
        }
        Text(
            "第 ${index + 1} / $total 页",
            style = MaterialTheme.typography.labelSmall,
            color = Color.White.copy(alpha = 0.7f),
            modifier = Modifier.padding(vertical = 2.dp),
        )
    }
}

/**
 * 夜间反色：逐像素 `0xFFFFFF - rgb`，alpha 保持。
 *
 * 为什么不用 Compose 的 `ColorFilter`：那只是绘制期滤镜，**位图本身仍是白的** ——
 * 缩略图 / 截图 / 无障碍读屏拿到的还是原色；而且 PDF 位图是 ARGB_8888，
 * 一次 in-place 遍历比每帧走一遍 GPU 滤镜更省。代价是换夜间模式要重渲染当前页（已按 key 处理）。
 */
private fun invertInPlace(bitmap: Bitmap) {
    val w = bitmap.width
    val h = bitmap.height
    if (w <= 0 || h <= 0) return
    val pixels = IntArray(w)
    for (y in 0 until h) {
        bitmap.getPixels(pixels, 0, w, 0, y, w, 1)
        for (x in pixels.indices) {
            val p = pixels[x]
            val a = p ushr 24 and 0xFF
            val r = 0xFF - (p shr 16 and 0xFF)
            val g = 0xFF - (p shr 8 and 0xFF)
            val b = 0xFF - (p and 0xFF)
            pixels[x] = (a shl 24) or (r shl 16) or (g shl 8) or b
        }
        bitmap.setPixels(pixels, 0, w, 0, y, w, 1)
    }
}

/** 缩放档的显示文案（1 倍不写小数）。 */
private fun formatZoom(zoom: Float): String =
    if (kotlin.math.abs(zoom - zoom.toInt()) < 0.01f) "${zoom.toInt()}x" else "${zoom}x"

/** 「跳到第 N 页」对话框：只接受 1..pageCount 的整数。 */
@Composable
private fun PdfJumpDialog(pageCount: Int, onJump: (Int) -> Unit, onDismiss: () -> Unit) {
    var input by remember { mutableStateOf("") }
    val parsed = input.trim().toIntOrNull()
    val valid = parsed != null && parsed in 1..pageCount
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("跳转到页码") },
        text = {
            Column {
                Text(
                    "共 $pageCount 页，输入 1–$pageCount",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                androidx.compose.material3.OutlinedTextField(
                    value = input,
                    onValueChange = { input = it.filter { c -> c.isDigit() }.take(6) },
                    singleLine = true,
                    label = { Text("页码") },
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { parsed?.let(onJump) }, enabled = valid) { Text("跳转") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

/** 远程 / 压缩包内的 PDF 先复制到应用缓存（PdfRenderer 只接受文件描述符） */
private suspend fun materializePdf(container: AppContainer, item: FileMetadata): File =
    materializeToCache(
        container = container,
        uri = item.uri,
        size = item.size,
        subdir = "pdf",
        prefix = "doc",
        extension = "pdf",
    )
