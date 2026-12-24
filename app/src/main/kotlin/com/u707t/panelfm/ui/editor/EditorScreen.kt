package com.u707t.panelfm.ui.editor

import android.graphics.Typeface
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.u707t.panelfm.AppContainer
import com.u707t.panelfm.core.common.CodeFormatter
import com.u707t.panelfm.core.common.CrashLog
import com.u707t.panelfm.core.common.Fmt
import com.u707t.panelfm.core.common.LineOps
import com.u707t.panelfm.core.common.sweepStaleFiles
import com.u707t.panelfm.core.data.PrefsStore
import com.u707t.panelfm.core.model.ConflictPolicy
import com.u707t.panelfm.core.model.TransferOp
import com.u707t.panelfm.core.ui.ErrorState
import com.u707t.panelfm.core.ui.LoadingState
import com.u707t.panelfm.core.ui.LocalPanelDarkTheme
import com.u707t.panelfm.core.ui.safeAreaPadding
import com.u707t.panelfm.core.vfs.FileMetadata
import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.core.vfs.VirtualFileSystem
import com.u707t.panelfm.core.vfs.local.LocalVolumes
import com.u707t.panelfm.ui.browser.PaneSide
import com.u707t.panelfm.ui.browser.enqueueDetailed
import com.u707t.panelfm.ui.browser.refreshAll
import com.u707t.panelfm.ui.browser.transferRequest
import io.github.rosemoe.sora.event.ContentChangeEvent
import io.github.rosemoe.sora.event.PublishSearchResultEvent
import io.github.rosemoe.sora.widget.CodeEditor
import io.github.rosemoe.sora.widget.component.Magnifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 文本编辑器（页面壳）。
 *
 * **v1.6.0 起换用 sora-editor 引擎**（LGPL-2.1，见 `third_party/`）；
 * **v2.0.15 起菜单 / 功能对齐 NP管理器编辑器**（`edit_menu.xml`、`layout_edit_search.xml`、
 * `activity_edit.xml`、`fe_layout_*.xml`），见 `docs/EDITOR-ENGINE.md`：
 *  - 渲染 / 输入 / 大文本滚动由 sora 的虚拟化编辑器负责；
 *  - 语法高亮 = TextMate 语法（22 种），配色可跟随应用或固定浅 / 深主题；
 *  - 查找 / 替换 = `EditorSearcher`，状态与交互收在 [EditorFindController]；
 *  - **v2.0.16 起没有只读分段浏览**：文本文件一律整篇进编辑器（NP / MT 同款），
 *    大文件靠「超过 2 MB 自动开流畅模式 / 超过 16 MB 先确认 / 超过 64 MB 拒绝」兜底
 *    （判定见 `EditorFileIo.editorOpenPlan`）；
 *  - 菜单内容由 [editorMenuSections] 纯模型产出，顶栏见 `EditorChrome.kt`，
 *    对话框见 `EditorDialogs.kt`，符号输入栏见 `EditorSymbolBar.kt`。
 *
 * 本文件只做页面装配：状态 / 读取装载 / 动作分发 / 编辑器视图 / 对话框编排。
 */
@Composable
fun EditorScreen(
    container: AppContainer,
    uri: VfsUri,
    onBack: () -> Unit,
    /**
     * 「这次装载已走完」（成功 / 拒绝 / 失败 / 大文件确认后装载结束）时回调一次。
     *
     * 预览页的加载租约靠它提前撤回：租约若只按固定时长撤，远程 / 压缩包 / 大文本的装载
     * 超过那个时长后就没有保护了（见 `PreviewResumePolicy.previewLeaseHoldMs`）；反过来由
     * 装载结束驱动，才能真正对上「装载是否走完」。
     */
    onLoadSettled: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val dark = LocalPanelDarkTheme.current
    val settings = container.settings.collectAsState().value
    // 生命周期要早于「离开确认」用到（判断「现在有没有可以弹对话框的帧」），
    // 所以提前到状态声明之前；下面的 ON_STOP 落草稿观察者复用同一个 owner。
    val lifecycleOwner = LocalLifecycleOwner.current

    // 编辑器配色（在组合里取好再传进 AndroidView.update —— update 不是 @Composable，读不了 MaterialTheme）
    val editorBackground = MaterialTheme.colorScheme.background.toArgb()
    val editorGutterText = MaterialTheme.colorScheme.onSurfaceVariant.toArgb()
    val editorCurrentLine = MaterialTheme.colorScheme.surfaceVariant.toArgb()

    // ---- 编辑器偏好（NP「设置」子菜单；落在 PrefsStore，跨文件 / 跨会话保留）
    val fontSize = settings.editorFontSize
    val showWhitespace = settings.editorShowWhitespace
    val monospace = settings.editorMonospace
    val symbolBar = settings.editorSymbolBar
    val indentGuide = settings.editorIndentGuide
    val magnifier = settings.editorMagnifier
    val editorTheme = settings.editorTheme

    var meta by remember { mutableStateOf<FileMetadata?>(null) }
    var charset by remember { mutableStateOf("UTF-8") }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var status by remember { mutableStateOf<String?>(null) }
    var dirty by remember { mutableStateOf(false) }
    /**
     * 挂载点是否只读（`VfsCapabilities.writable == false`）。
     *
     * 压缩包内条目就是这种：编辑得动，但**写不回去**。旧实现完全不看这个位 —— 保存按钮永远亮着，
     * 用户改完按保存必然失败。现在打开时按能力位进只读态：保存入口关掉 + 常驻提示 + 「复制原件到窗格」。
     */
    var readOnly by remember { mutableStateOf(false) }
    /** 点「重试」自增：重新跑一次首开装载（与 `PreviewScreen` 同一范式）。 */
    var retryToken by remember { mutableIntStateOf(0) }
    /** 发现「比源文件新的草稿」时非空：弹恢复确认。 */
    var pendingDraft by remember { mutableStateOf<EditorDraftOffer?>(null) }
    val documentOperations = remember { EditorDocumentOperations() }
    var diskOperationBusy by remember { mutableStateOf(false) }
    /** 整篇重写操作（格式化 / 行操作…）在后台计算中：期间不接受第二个同类操作 */
    var textOpBusy by remember { mutableStateOf(false) }
    var originalMode by remember { mutableStateOf<Int?>(null) }
    var scopeName by remember { mutableStateOf<String?>(null) }
    var charCount by remember { mutableIntStateOf(0) }
    var lineTotal by remember { mutableIntStateOf(1) }
    var languagesReady by remember { mutableStateOf(false) }
    var languageDialog by remember { mutableStateOf(false) }
    var manualLanguage by remember { mutableStateOf(false) }
    var autoScope by remember { mutableStateOf<String?>(null) }
    var currentExt by remember { mutableStateOf("") }
    var wordwrap by remember { mutableStateOf(false) }
    var canUndo by remember { mutableStateOf(false) }
    var canRedo by remember { mutableStateOf(false) }
    /** 「流畅模式」自动档的结论（文件大于阈值 → 开）；用户显式设置优先（见 [fluent]）。 */
    var autoFluent by remember { mutableStateOf(false) }
    /**
     * 压缩包内（archive://）文本更保守的体积口径（见 `EditorTextOps` 的 ARCHIVE_* 常量）：
     * 解压副本与包本地副本会和编辑器文档同时驻留，同样的字符数在包内内存峰值更高
     * （2026-12-08 压缩包内格式化闪退修复）。
     */
    val inArchive = uri.scheme == "archive"
    val readLimitBytes = editorReadLimitBytes(OPEN_LIMIT_BYTES, inArchive)

    /**
     * 编辑器边界兜底记录：release 看不到 logcat，落一份**带上下文**的日志
     * （当前操作 / 字符数 / 是否压缩包内 / 文件大小），用户可在「设置 → 关于 → 崩溃日志」贴回来。
     */
    fun recordEditorFailure(op: String, t: Throwable, chars: Int) {
        runCatching {
            CrashLog.record(
                "editor",
                t,
                thread = Thread.currentThread().name,
                extra = editorFailureExtra(op, chars, inArchive, meta?.size ?: -1L),
            )
        }
    }

    // 对话框 / 确认框
    var confirmDiscard by remember { mutableStateOf(false) }
    /**
     * 离开确认的「放行动作」：外部导航（通知 / 分享选中 / 定位原文件）弹确认时把导航存在这里，
     * 用户选「保存并离开」/「放弃修改」之后才真正执行（null = 回归返回键语义，直接 `onBack()`）。
     */
    var pendingLeave by remember { mutableStateOf<(() -> Unit)?>(null) }
    var gotoLineDialog by remember { mutableStateOf(false) }
    var gotoLineText by remember { mutableStateOf("") }
    var charsetReloadDialog by remember { mutableStateOf(false) }
    var charsetSaveDialog by remember { mutableStateOf(false) }
    var themeDialog by remember { mutableStateOf(false) }
    var fontSizeDialog by remember { mutableStateOf(false) }
    var confirmReload by remember { mutableStateOf(false) }
    var confirmLargeOpen by remember { mutableStateOf(false) }
    var pendingOpenSize by remember { mutableStateOf(0L) }
    var pendingSaveCharset by remember { mutableStateOf<String?>(null) }
    var pendingSaveDone by remember { mutableStateOf<() -> Unit>({}) }
    var pendingReloadCharset by remember { mutableStateOf<String?>(null) }
    /**
     * 保存前的外部改动提示（四态里的 CHANGED / MISSING）。非空 = 等用户确认覆盖；
     * UNKNOWN 不进这里（只提示、不拦）。
     */
    var pendingSaveGuard by remember { mutableStateOf<SaveGuard?>(null) }

    // 编辑器实例 + 「待灌入文本」。用普通容器（非 Compose state）避免在组合期写状态。
    val editorHolder = remember { arrayOfNulls<CodeEditor>(1) }
    val applyText = remember { arrayOfNulls<Pair<Int, String>>(1) }
    var textVersion by remember { mutableIntStateOf(0) }
    val appliedVersion = remember { intArrayOf(-1) }
    val appliedLanguage = remember { arrayOf<Any?>(NoLanguage) }
    val appliedSchemeKey = remember { arrayOfNulls<String>(1) }
    val appliedWordwrap = remember { arrayOfNulls<Boolean>(1) }
    val appliedWhitespace = remember { arrayOfNulls<Boolean>(1) }
    val appliedMonospace = remember { arrayOfNulls<Boolean>(1) }
    val appliedIndentGuide = remember { arrayOfNulls<Boolean>(1) }
    val appliedMagnifier = remember { arrayOfNulls<Boolean>(1) }
    val appliedFluent = remember { arrayOfNulls<Boolean>(1) }
    val appliedFontSize = remember { intArrayOf(-1) }

    // ---- 未保存草稿（Activity 重建 / 进程回收的兜底，见 `EditorSessionPolicy` 的说明）
    // 放在 `editorHolder` 之后：这里要读编辑器正文，局部函数不能引用后面才声明的局部量。
    /** 本页对应的草稿文件（`cache/editor-draft/<uri 短哈希>.txt`）。 */
    fun draftFile(): File =
        File(editorDraftDir(container.appDirs.cacheDir), editorDraftFileName(uri.toString()))

    /**
     * 退到后台时把正文落成草稿。
     *
     * 三条纪律：
     *  - 只在「有改动 + 没有整篇操作在跑 + 不超限」时做（[draftShouldWrite]）；
     *  - **超限连整篇快照都不做**：这一步在主线程上，给 8 MB 文档 toString 就可能被判 ANR，
     *    而超限的文档本来也不该落草稿；
     *  - 失败只记日志，绝不打断用户（后台化时弹任何东西都是干扰）。
     */
    fun writeDraft() {
        val ed = editorHolder[0] ?: return
        val chars = ed.text.length
        val limit = wholeTextOpLimitChars(inArchive)
        if (!draftShouldWrite(dirty, textOpBusy, chars, limit)) {
            if (dirty && !textOpBusy && chars > limit) {
                recordEditorFailure("draft", IllegalStateException("草稿跳过：$chars 字符超过上限 $limit"), chars)
            }
            return
        }
        // 快照必须在主线程取（sora 文档模型不是线程安全的），写盘交给 AppContainer 的应用级作用域：
        // `rememberCoroutineScope()` 会随组合销毁被取消，ON_STOP 之后紧接着离场（返回 / 被系统销毁）时
        // 那次写盘就白做了。这里是「兜底」，不能依赖组合还活着。
        val snapshot = runEditorSafe { ed.text.toString() }
        val text = snapshot.getOrNull() ?: return
        val target = draftFile()
        // 日志里要带文件大小，而 `meta` 是 Compose 状态：在主线程读好再带进 IO 闭包
        val fileSize = meta?.size ?: -1L
        container.scope.launch(Dispatchers.IO) {
            val saved = runCatching {
                target.parentFile?.mkdirs()
                target.writeText(text, Charsets.UTF_8)
            }.isSuccess
            if (!saved) {
                runCatching {
                    CrashLog.record(
                        "editor",
                        IllegalStateException("草稿写入失败"),
                        thread = Thread.currentThread().name,
                        extra = editorFailureExtra("draft", text.length, inArchive, fileSize),
                    )
                }
            }
        }
    }

    /**
     * 保存成功 / 用户丢弃后清掉草稿（失败无所谓：下次打开按 mtime 判是过期草稿，会被清理）。
     *
     * **必须走应用级作用域**（审计复核 R3）：旧实现用 `rememberCoroutineScope().launch`，
     * 而「放弃修改」在同一个 lambda 里紧接着 `onBack()` —— 组合销毁时那次 launch 被取消，
     * delete 根本没执行，下次打开又把用户刚丢掉的内容问一遍「要恢复吗」。
     */
    fun discardDraft() {
        val target = draftFile()
        container.scope.launch(Dispatchers.IO) { runCatching { target.delete() } }
    }

    /**
     * 装载完成后检查草稿：比源文件新才问「恢复 / 丢弃 / 取消」。
     *
     * 判定在 [draftRestoreDecision] 里（纯函数）：源文件不比草稿旧 → 草稿已过时，顺手删掉；
     * 源文件 mtime 拿不到（远端常见）→ 照样问，宁可多问一句也不静默丢内容。
     */
    suspend fun offerDraft(sourceModified: Long) {
        val target = draftFile()
        val loaded = withContext(Dispatchers.IO) {
            runCatching {
                if (!target.isFile) {
                    null
                } else {
                    Triple(target.lastModified(), target.readText(Charsets.UTF_8), target.length())
                }
            }.getOrNull()
        } ?: return
        val (modified, text, _) = loaded
        when (draftRestoreDecision(modified, text.length, sourceModified, wholeTextOpLimitChars(inArchive))) {
            DraftRestore.NOTHING -> Unit
            DraftRestore.STALE -> withContext(Dispatchers.IO) { runCatching { target.delete() } }
            DraftRestore.PROMPT ->
                pendingDraft = EditorDraftOffer(target, text, modified, text.length)
        }
    }

    // 查找 / 替换：状态与 sora searcher 的交互全部收在控制器里
    val find = remember {
        EditorFindController(
            onStatus = { status = it },
            onHistory = { key, value -> scope.launch { container.prefs.addInputHistory(key, value) } },
        )
    }
    var findFocus by remember { mutableStateOf(EditorSearchFocus.FIND) }

    val highlightActive = charCount <= HL_MAX_CHARS
    val commentPrefix = commentPrefixOf(scopeName, currentExt)
    val validateKind = EditorValidate.kindOf(scopeName)
    val formatName = when (scopeName) {
        "source.json" -> "json"
        "text.xml" -> "xml"
        else -> null
    }
    val canFormat = formatName != null && CodeFormatter.supports(formatName)

    /**
     * 是否处于流畅模式：用户显式选过（`settings.editorFluentMode`）就听用户的，
     * 否则用「按文件大小自动」的结论（[autoFluent]）。流畅模式关掉语法高亮，是大文件最贵的一环。
     */
    val fluent = settings.editorFluentMode ?: autoFluent
    val effectiveScope = if (fluent || !highlightActive) null else scopeName

    /**
     * 让编辑器整体换一份文本（初次装载 / 重新加载）。
     *
     * `setText` 会重建整篇文档（行索引 + 撤销栈）：大文本 / 压缩包解压条目在这里
     * OOM 是 `Error`，`catch (Exception)` 接不住 —— 必须收成可见错误，而不是闪退。
     *
     * @return null = 已交给编辑器（或等待 update 落地）；否则是可直接展示的失败原因。
     */
    fun pushText(text: String): String? {
        // 整篇替换也推进修订号：后台的格式化 / 保存在此之后不能再把旧内容写回来
        documentOperations.changed()
        textVersion += 1
        applyText[0] = textVersion to text
        charCount = text.length
        lineTotal = text.count { it == '\n' } + 1
        // setText 会清空撤销栈：可用态在这里同步（不能在 AndroidView.update 里写状态）
        canUndo = false
        canRedo = false
        // 重载与版本检查在同一个 UI turn 应用。首次没有 View，仍由 update 落地。
        val editor = editorHolder[0] ?: return null
        val applied = runEditorSafe {
            editor.setText(text)
            editor.setSelection(0, 0, true)
        }
        appliedVersion[0] = textVersion
        applyText[0] = null
        val failure = applied.exceptionOrNull() ?: return null
        // 灌入失败：编辑器仍是旧内容，计数按旧文档回收，避免底栏显示与实际不一致。
        charCount = editor.text.length
        lineTotal = editor.lineCount
        recordEditorFailure("pushText", failure, text.length)
        return editorFailureText("装载文本", failure, text.length, inArchive)
    }

    /** 撤销 / 重做按钮的可用态（编辑器事件与各动作后都要同步）。 */
    fun syncUndoState(ed: CodeEditor?) {
        canUndo = ed?.canUndo() == true
        canRedo = ed?.canRedo() == true
    }

    /** 自动开流畅模式时的状态栏说明（用户不知道发生了什么会很困惑）。 */
    fun autoFluentNotice(): String =
        "文件较大（> ${Fmt.size(AUTO_FLUENT_BYTES)}），已自动开启流畅模式（⋮ → 视图可关）"

    /**
     * 读取整篇并灌入编辑器（首次打开 / 确认后打开 / 重新加载共用）。
     *
     * 整条链路（解压条目 → 整篇字节 → 解码字符串 → setText 建文档）都可能抛
     * `OutOfMemoryError`；它是 `Error`，从 `LaunchedEffect` / 协程冒出去就是闪退。
     * 这里收成结果由调用方展示：压缩包内文件超限直接建议「先解压」。
     *
     * @param blocked 读取完成、真正灌入之前的检查（重载用它判断「期间有没有新修改」）；
     *                在「正在装载」那一帧（48 ms）之后、`pushText` 之前复核，
     *                返回非 null 表示放弃本次灌入并展示该提示。
     * @param restoreCursor 重载时为 true：先记光标（行 / 列），装载完成后夹取恢复。
     *                首次装载保持编辑器默认的 (0,0)（用户还没在这里编辑过，回原位没意义）。
     * @return null = 成功；否则是可展示的失败原因。
     */
    suspend fun openWhole(
        vfs: VirtualFileSystem,
        charsetOverride: String?,
        restoreCursor: Boolean = false,
        blocked: () -> String? = { null },
    ): String? {
        // 重载前先记光标：`pushText` 会 setText（行号全部重建），不记就只能回文件开头
        val caret = if (restoreCursor) {
            editorHolder[0]?.let { it.cursor.leftLine to it.cursor.leftColumn }
        } else {
            null
        }
        val decoded = try {
            readWholeText(vfs, uri, charsetOverride, max = readLimitBytes)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            recordEditorFailure("openWhole", t, 0)
            return editorFailureText("打开文件", t, 0, inArchive)
        } ?: return openTooLargeText(inArchive, readLimitBytes)
        // 大文本的 setText 会占住主线程数秒：先把「正在装载」这一帧画出来，
        // 否则用户看到的是一块空白/冻结的界面，以为应用卡死了。
        val notice = decoded.text.length > LOADING_NOTICE_CHARS
        if (notice) {
            status = "正在装载 ${decoded.text.length} 字符…"
            delay(48)
        }
        // 复核必须放在 delay **之后**：48 ms 里编辑器已经可以接收输入，旧写法在 delay 前复核，
        // 这段时间里的输入会被随后的 setText 覆盖、`dirty` 还被清零，且没有任何提示（审计 🔵）。
        val blockedReason = blocked()
        if (blockedReason != null) {
            if (notice && status?.startsWith("正在装载") == true) status = null
            return blockedReason
        }
        val failure = pushText(decoded.text)
        if (failure != null) return failure
        // 光标恢复与 runWholeTextOp 同口径：行、列都夹取到新文档范围内
        if (caret != null) {
            editorHolder[0]?.let { ed ->
                val line = caret.first.coerceIn(0, (ed.lineCount - 1).coerceAtLeast(0))
                val column = caret.second.coerceIn(0, ed.text.getColumnCount(line))
                runCatching { ed.setSelection(line, column, true) }
            }
        }
        charset = decoded.charset
        dirty = false
        // 装载提示只服务于这一次 setText；调用方随后会写自己的状态（已重新加载 / 流畅模式…）
        if (notice && status?.startsWith("正在装载") == true) status = null
        return null
    }

    /** 「语法」选择：null = 自动识别；空串 = 纯文本；其余 = scope。按扩展名记忆。 */
    fun chooseLanguage(target: String?) {
        languageDialog = false
        if (target == null) {
            manualLanguage = false
            scopeName = autoScope
            scope.launch { container.prefs.setEditorLangOverride(currentExt, null) }
        } else {
            manualLanguage = true
            scopeName = target.ifEmpty { null }
            scope.launch { container.prefs.setEditorLangOverride(currentExt, target) }
        }
        // 用户没显式设过「自动换行」时，换语言就跟着语言默认走（Markdown / 纯文本默认开）
        if (settings.editorWordwrap == null) wordwrap = defaultWordwrap(scopeName)
    }

    /**
     * 离开编辑器：未保存时弹「保存 / 放弃 / 取消」，避免手势返回静默丢修改。
     *
     * 第 4 项修复：[action] 是「离开之后要做的导航」。以前只有返回键 / 菜单「退出」走这里，
     * 而点「传输结果」通知、分享多文件选中、定位原文件这些入口在 `AppRoot` 里**直接改路由栈**，
     * 编辑器连同只在内存里的正文被一起销毁（草稿又只在 `ON_STOP` 才写）。
     * 现在它们统一经 `AppContainer.editorLeaveGuard` 调到这里，保存 / 明确丢弃之后才放行。
     */
    fun leaveEditor(action: (() -> Unit)? = null) {
        if (documentOperations.inProgress) {
            status = "文件操作尚未结束，请稍候"
            return
        }
        val leave: () -> Unit = action ?: onBack
        if (!dirty) {
            leave()
            return
        }
        // 没有可以弹对话框的帧（已在后台 / 页面还没起来）：先按现在的正文落一份草稿再走，
        // 用户回来还能从草稿恢复 —— 绝不能直接销毁内存里那份唯一的内容。
        if (!lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            writeDraft()
            leave()
            return
        }
        pendingLeave = leave
        confirmDiscard = true
    }

    /** 返回键 / 菜单「退出」：就是普通离场（没有额外导航动作）。 */
    fun attemptLeave() = leaveEditor()

    /** 离开确认通过后真正执行：有外部导航就执行它，否则回上一页。 */
    fun leaveAfterConfirm() {
        val action = pendingLeave
        pendingLeave = null
        if (action != null) action() else onBack()
    }

    /**
     * 整篇重写类操作（格式化 / 行操作 / 大小写 / 换行符转换）的统一入口。
     *
     * 为什么改成「后台算 + 主线程只替换一次」：这些操作以前整个在主线程跑
     * （`ed.text.toString()` + 全量 `replace`）。几 MB 的 JSON 上一次格式化 / 行操作
     * 就能把主线程占满数秒，系统判 ANR，用户看到的就是「点一下就卡住」。
     *
     * 细节：
     *  - 文本快照必须在**主线程**取（sora 的文档模型不是线程安全的），之后只在后台算；
     *  - LineOps / 格式化都以 `\n` 为行分隔，而文档可能是 CRLF —— 计算前归一成 LF，
     *    写回前再还原，避免「做一次行操作，整个文件的换行符被改掉」；
     *  - 计算期间用户继续输入时（修订号变化）丢弃结果，不覆盖新内容；
     *  - 超过整篇操作上限直接拒绝（压缩包内是 [ARCHIVE_WHOLE_TEXT_OP_LIMIT_CHARS]，
     *    普通文档是 [WHOLE_TEXT_OP_LIMIT_CHARS]）：最后那一次替换搬不到后台。
     *
     * [keepEol] = false 只给换行符转换用：它自己就是在改换行符，再被归一 + 还原一次会互相抵消
     * （纯 CRLF 选 LF 被改回 CRLF、孤立 CR 出现 `\r\r\n`，见 `EditorTextOps` 的 eol 段落）。
     */
    fun runWholeTextOp(
        action: String,
        done: String = "已$action",
        unchanged: String = "「$action」没有可操作的内容",
        failure: String = "「$action」失败",
        keepEol: Boolean = true,
        onApplied: () -> Unit = {},
        op: (text: String, cursorLine: Int) -> String?,
    ) {
        val ed = editorHolder[0] ?: return
        if (textOpBusy) {
            status = "正在处理上一个操作，请稍候"
            return
        }
        val chars = ed.text.length
        val refusal = wholeTextOpRefusal(chars, action, inArchive)
        if (refusal != null) {
            status = refusal
            return
        }
        // 主线程这一段也在分配（光标行 + 整篇快照）：OOM 是 Error，同样要收成提示，不能闪退。
        val snapshot = runEditorSafe { ed.cursor.leftLine to ed.text.toString() }
        val snapshotFailure = snapshot.exceptionOrNull()
        if (snapshotFailure != null) {
            recordEditorFailure(action, snapshotFailure, chars)
            status = editorFailureText(action, snapshotFailure, chars, inArchive)
            return
        }
        val (cursorLine, before) = snapshot.getOrThrow()
        val revision = documentOperations.revision()
        textOpBusy = true
        status = "正在$action…"
        scope.launch {
            try {
                // 后台阶段：CRLF 归一 / 计算 / 还原都在 wholeTextOutcome 里，OOM 也收成结果
                // （旧实现只把 op 包在 catch 里，归一与还原的两次整篇分配在 catch 之外 → 闪退）。
                // keepEol = false 时不归一也不还原：换行符转换要的就是原样进出（见 applyEol）。
                val outcome = withContext(Dispatchers.Default) {
                    wholeTextOutcome(before, keepEol) { source -> op(source, cursorLine) }
                }
                val computed = when (outcome) {
                    is WholeTextOutcome.Computed -> outcome.text
                    is WholeTextOutcome.OutOfMemory -> {
                        recordEditorFailure(action, outcome.error, before.length)
                        status = editorFailureText(action, outcome.error, before.length, inArchive)
                        return@launch
                    }
                    is WholeTextOutcome.Failed -> {
                        status = outcome.error?.let { editorFailureText(action, it, before.length, inArchive) }
                            ?: failure
                        return@launch
                    }
                }
                if (computed == before) {
                    status = unchanged
                    return@launch
                }
                if (!documentOperations.isCurrent(revision)) {
                    status = "文本已修改，「$action」已取消"
                    return@launch
                }
                val target = editorHolder[0] ?: return@launch
                // 主线程替换也要兜住：sora 重建整篇文档 / 撤销栈时的 OOM 同样会闪退。
                val applied = runEditorSafe {
                    val lastLine = target.lineCount - 1
                    target.text.replace(0, 0, lastLine, target.text.getColumnCount(lastLine), computed)
                    target.setSelection(cursorLine.coerceIn(0, (target.lineCount - 1).coerceAtLeast(0)), 0, true)
                    syncUndoState(target)
                }
                val applyFailure = applied.exceptionOrNull()
                if (applyFailure != null) {
                    recordEditorFailure(action, applyFailure, computed.length)
                    status = editorFailureText(action, applyFailure, computed.length, inArchive)
                } else {
                    // 只有真正写进正文才执行「副作用」（如剪切行的写剪贴板）：
                    // 被拒绝 / 忙碌 / 无结果时不能动剪贴板，否则用户粘贴出来的是上一次的内容。
                    runCatching { onApplied() }
                    status = done
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                // 兜底：上面的每一段都已收口，这里防的是「还没预料到的分配/库异常」——
                // 协程未捕获异常在 rememberCoroutineScope 里没有 handler，会直接闪退。
                recordEditorFailure(action, t, before.length)
                status = editorFailureText(action, t, before.length, inArchive)
            } finally {
                textOpBusy = false
            }
        }
    }

    /**
     * 换行符转换（LF / CRLF）。
     *
     * CR 单独出现（老 Mac 文件）也按一次换行处理：sora 的行模型以 LF 为准，把 `\r` 留在文本里
     * 会让行号 / 跳转全错。换算走 `EditorTextOps.convertEol` 的单遍重建，**并且必须 keepEol = false**：
     * 通用通道的「CRLF 归一 → 计算 → 还原」会把转换结果改回原样（纯 CRLF 选 LF 谎报「已经是 LF」、
     * 混合 / 孤立 CR 被还原成错误结果），那正是本次修复的缺陷本身。
     */
    fun applyEol(crlf: Boolean) {
        val ed = editorHolder[0] ?: return
        val chars = ed.text.length
        val refusal = wholeTextOpRefusal(chars, "转换换行符", inArchive)
        if (refusal != null) {
            status = refusal
            return
        }
        // 先用一份快照判断「当前是什么换行符 / 还需不需要转换」；这份整篇分配同样可能 OOM。
        // 只把结论（一个 Boolean + 一个风格名 + 长度）带出闭包，整篇副本随即释放。
        val probe = runEditorSafe {
            val before = ed.text.toString()
            Triple(eolNeedsConversion(before, crlf), eolStyleName(before), before.length)
        }
        val probeFailure = probe.exceptionOrNull()
        if (probeFailure != null) {
            recordEditorFailure("eol", probeFailure, chars)
            status = editorFailureText("转换换行符", probeFailure, chars, inArchive)
            return
        }
        val (needsConversion, from, _) = probe.getOrThrow()
        val target = eolLabel(crlf)
        // 「已经是」按换算结果判定：旧实现按「有没有出现过 CRLF」猜，纯 CRLF 选 LF 会被误判成已达成。
        if (!needsConversion) {
            status = "换行符已经是 $target"
            return
        }
        runWholeTextOp(
            action = "转换换行符",
            done = "换行符：$from → $target",
            unchanged = "换行符已经是 $target",
            keepEol = false,
        ) { text, _ -> convertEol(text, crlf) }
    }

    /** 光标移到某行行首 / 行尾（NP `jump2header` / `jump2end`）；行号越界自动夹取。 */
    fun moveCaret(ed: CodeEditor, line: Int, toLineEnd: Boolean) {
        val target = line.coerceIn(0, (ed.lineCount - 1).coerceAtLeast(0))
        val column = if (toLineEnd) ed.text.getColumnCount(target) else 0
        ed.setSelection(target, column, true)
    }

    /** 保存、保存预检和重载不能同时占用同一文档；输入仍可继续。 */
    fun launchDocumentOperation(block: suspend (Long) -> Unit) {
        val revision = documentOperations.begin() ?: run {
            status = "文件操作尚未结束，请稍候"
            return
        }
        diskOperationBusy = true
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                block(revision)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                // 保存 / 重载链路的兜底：Error（OOM）不会走 saveText 的 catch (e: Exception)，
                // 漏出协程就是主线程未捕获异常 = 闪退。这里收成状态栏提示。
                val chars = editorHolder[0]?.text?.length ?: 0
                recordEditorFailure("documentOp", t, chars)
                status = editorFailureText("文件操作", t, chars, inArchive)
            } finally {
                documentOperations.end()
                diskOperationBusy = false
            }
        }
    }

    /** 只允许已写入的版本清除修改标志或执行「保存并离开」。 */
    fun requestSave(useCharset: String? = null, overwrite: Boolean = false, onSaved: () -> Unit = {}) {
        val ed = editorHolder[0] ?: return
        // 只读挂载（压缩包内条目）：保存必然失败，先在入口说清原因与出路，不进错误路径
        if (readOnly) {
            status = readOnlyNotice(inArchive)
            return
        }
        if (pendingSaveGuard != null) {
            // 旧写法直接 return：从「有未保存修改」对话框点「保存并返回」时，覆盖确认框还开着，
            // 用户点下去没有任何反应（看起来像卡住/失灵）。这里至少给一句反馈。
            status = "请先处理上面的提示"
            return
        }
        // 整篇快照同样是一次大分配：OOM 从点击回调冒出去就是闪退，这里先收成提示。
        val snapshot = runEditorSafe { ed.text.toString() }
        val snapshotFailure = snapshot.exceptionOrNull()
        if (snapshotFailure != null) {
            recordEditorFailure("save", snapshotFailure, ed.text.length)
            status = editorFailureText("保存", snapshotFailure, ed.text.length, inArchive)
            return
        }
        val text = snapshot.getOrThrow()
        launchDocumentOperation { revision ->
            var preSaveNotice: String? = null
            if (!overwrite) {
                // 四态判定（见 EditorSessionPolicy）：变了要拦、文件没了单独说、取不到只提示不拦
                val before = meta
                if (before != null) {
                    val guard = saveGuardFor(externalChangeSince(before, probeStat(container, uri)), before.name)
                    currentCoroutineContext().ensureActive()
                    if (guard.askConfirm) {
                        pendingSaveCharset = useCharset
                        pendingSaveDone = onSaved
                        pendingSaveGuard = guard
                        return@launchDocumentOperation
                    }
                    preSaveNotice = guard.notice
                }
            }
            val saveCharset = useCharset ?: charset
            val outcome = saveText(container, uri, text, saveCharset, originalMode)
            currentCoroutineContext().ensureActive()
            val result = saveStatusText(outcome, saveCharset)
            status = preSaveNotice?.let { "$result（$it）" } ?: result
            if (outcome.ok) {
                charset = outcome.charset
                // stat 挂起时也可能收到新输入，必须在刷新基准后再判定版本。
                // 取不到（断连 / 刚被删）就**清掉基准**：下次不比较（宁可少拦）；
                // 旧实现写的是 `savedMeta ?: meta`，会拿着已经过期的基准继续比，等于永远误报。
                // 取舍（复核 R5，有意为之）：基准为 null 之后，本页**不再做外部改动检查**——
                // 也就是「保存过一次之后发生在别处的改动」不会再拦。代价是一次静默覆盖的可能，
                // 换来的是「断网 / 权限不稳时每次保存都弹一次假警报」。重新加载 / 重进本页会重建基准。
                meta = statQuietly(container, uri)
                currentCoroutineContext().ensureActive()
                container.browser.refreshAll()
                if (documentOperations.isCurrent(revision)) {
                    dirty = false
                    // 正文已经落盘，草稿没有存在意义了
                    discardDraft()
                    onSaved()
                } else {
                    status = "$result；之后的修改尚未保存"
                }
            }
        }
    }

    /** 重读结果只允许替换发起请求时的版本（包括已确认丢弃的那个版本）。 */
    fun reload(charsetOverride: String?) {
        val override = charsetOverride?.takeIf { it.isNotEmpty() }
        launchDocumentOperation { revision ->
            try {
                val vfs = container.resolveSession(uri) ?: throw IllegalStateException("会话不可用")
                val info = withContext(Dispatchers.IO) { vfs.stat(uri) }
                currentCoroutineContext().ensureActive()
                // 压缩包内用更保守的上限；普通文件沿用 2/16/64 MB 三档
                val refusal = editorOpenRefusal(info.size, inArchive, OPEN_LIMIT_BYTES)
                if (refusal != null) {
                    status = refusal
                    return@launchDocumentOperation
                }
                val plan = editorOpenPlan(info.size)
                if (plan.decision == EditorOpenDecision.REFUSE) {
                    status = "文件已超过 ${Fmt.size(OPEN_LIMIT_BYTES)}，已取消重新加载"
                    return@launchDocumentOperation
                }
                // 读取 / 解码 / setText 的 OOM 都在 openWhole 里收成文案；这里只负责展示
                // 重载保留光标位置（首次装载不传这个参数，仍回文件开头）
                val failure = openWhole(vfs, override, restoreCursor = true, blocked = {
                    if (!documentOperations.isCurrent(revision)) {
                        "重新加载期间有新修改，已保留当前内容"
                    } else {
                        null
                    }
                })
                currentCoroutineContext().ensureActive()
                if (failure != null) {
                    status = failure
                    return@launchDocumentOperation
                }
                meta = info
                originalMode = info.permissions
                autoFluent = plan.autoFluent
                dirty = false
                status = "已重新加载（$charset）"
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                recordEditorFailure("reload", t, 0)
                status = editorFailureText("重新加载", t, 0, inArchive)
            }
        }
    }

    /** 重新加载入口：有未保存修改时先确认（修改会被丢弃）。 */
    fun requestReload(charsetOverride: String?) {
        if (editorHolder[0] == null || pendingSaveGuard != null) return
        if (documentOperations.inProgress) {
            status = "文件操作尚未结束，请稍候"
            return
        }
        if (dirty) {
            pendingReloadCharset = charsetOverride
            confirmReload = true
            return
        }
        reload(charsetOverride)
    }

    /** 「复制行」：只写剪贴板，不改正文。 */
    fun copyCurrentLine() {
        val line = lineTextOf(editorHolder[0])
        if (line == null) {
            status = "没有可复制的行"
            return
        }
        val copied = runCatching { clipboard.setText(AnnotatedString(line)) }.isSuccess
        status = if (copied) "已复制该行" else "复制到剪贴板失败"
    }

    /**
     * 「剪切行」：被剪内容写入剪贴板，再从正文删除（与 MT 的 Cut line 对齐）。
     *
     * 写剪贴板走 `onApplied`：整篇操作被拒绝（超限 / 忙碌 / 没有可剪的行）时**不能**动剪贴板 ——
     * 旧实现在调用 `runWholeTextOp` 之后无条件 `setText`，于是「剪切行」失败后用户粘贴出来的是
     * 这一行的副本，正文其实没删（审计 🔵）。
     */
    fun cutCurrentLine() {
        val ed = editorHolder[0] ?: return
        val payload = lineTextOf(ed)
        runWholeTextOp(
            action = "剪切行",
            onApplied = {
                if (!payload.isNullOrEmpty()) runCatching { clipboard.setText(AnnotatedString(payload)) }
            },
        ) { t, i -> LineOps.cutLine(t, i).first }
    }

    /**
     * 只读挂载下的出路：「复制原件到窗格」—— 把**磁盘上的原文件**复制到焦点窗格所在目录。
     *
     * 为什么不说「保存」（复核 R2）：这个动作复制的是磁盘上的原文件，用户改过的正文一个字都不会
     * 进副本 —— 叫「保存到当前窗格」就是在骗人（它会显示「已保存」，而修改照样丢失）。
     *
     * 为什么不做「先把正文写到临时文件再入队」那条路（更彻底但更不稳）：
     *  - 传输源必须是 `VfsUri`，而应用私有 cache 目录**没有暴露成卷**（`LocalVolumes` 只挂了
     *    filesDir / incoming，且 `incoming` 是缓存卷、写入被显式拒绝，见 `INCOMING_WRITE_DENIED`）；
     *    要落一个能被传输引擎当源的临时文件，就得新建卷或往 filesDir 里塞用户可见的目录 ——
     *    那是 `LocalVolumes` 明确不想做的事，还会多出一套临时文件的清理与失败回滚。
     *  - 因此这里只做「复制原件」并把话说清；要保留修改，请在编辑器里把正文复制走。
     *
     * 与 `PreviewScreen.saveIncomingToCurrentPane` 同一口径（压缩包 / 接收目录 / 只读目标直接给
     * 可行动提示；冲突用 KEEP_BOTH 变自动改名，因为空间不足 / 冲突的确认框挂在浏览器 Page 下，
     * 编辑器在它上面时不会被组合）。
     */
    fun copySourceToPane() {
        val st = container.browser.state.value
        val dest = if (st.focused == PaneSide.LEFT) st.left.uri else st.right.uri
        if (dest.scheme == "archive") {
            status = "当前窗格是压缩包，请先切到普通目录"
            return
        }
        if (dest.scheme == "local" && dest.authority == LocalVolumes.AUTHORITY_INCOMING) {
            status = "当前窗格就是接收目录，请切到目标目录"
            return
        }
        val destVfs = container.locator.find(dest)
        if (destVfs != null && !destVfs.capabilities.writable) {
            status = "当前窗格不可写入：${dest.displayPath}"
            return
        }
        runCatching {
            container.browser.enqueueDetailed(
                container.browser.transferRequest(
                    sources = listOf(uri),
                    destDir = dest,
                    op = TransferOp.COPY,
                    conflict = ConflictPolicy.KEEP_BOTH,
                ),
            )
        }.onSuccess { enqueued ->
            if (enqueued != null && !enqueued.merged) {
                // 明说副本里没有本次编辑：否则用户会以为「已提交 = 保存好了」
                status = "已提交传输任务：复制原件到 ${dest.displayPath}（副本不含本次编辑）"
            }
        }.onFailure {
            status = "复制失败：${it.message ?: "无法创建传输任务"}"
        }
    }

    /** 符号输入栏：`⇥` 走编辑器的缩进（与键盘 Tab 一致），其余按文本插入。 */
    fun insertSymbol(value: String) {
        val ed = editorHolder[0] ?: return
        if (value == "\t") ed.indentOrCommitTab() else ed.insertText(value, 1)
    }

    /**
     * 菜单里的设置开关：**等 [PrefsStore][com.u707t.panelfm.core.data.PrefsStore] 的写入结果**
     * 再决定状态栏文案。
     *
     * 旧实现先报「已开启 / 已关闭」再去异步写：`set*` 返回 false（磁盘满 / 数据目录不可写）时，
     * 状态栏与磁盘上的实际值正好相反。失败文案与设置页（`SettingsScreen`）保持同一句口径。
     *
     * 两种开关的状态来源不同，失败后的处理也不同：
     *  - 「显示空白符号 / 等宽字体 / 符号输入栏 / 缩进参考线 / 放大镜 / 流畅模式」的值直接来自
     *    `settings` 流 —— 写失败时流没变，开关本来就停在原样，只要文案不说谎；
     *  - 「自动换行」有本地状态（[wordwrap]，会话内立即生效），写失败必须**显式翻回去**，
     *    否则文案说「未保存」而本次会话的换行显示已经变了（见 WORDWRAP 分支）。
     *
     * @param saved `prefs.setX(...)` 的返回值：false = 没写进磁盘
     * @param applied 写入成功时展示的文案（带上**目标**状态，而不是读还没刷新的旧值）
     */
    fun settingStatus(saved: Boolean, applied: String): String =
        if (saved) applied else "设置未保存：存储不可写"

    /** 菜单动作分发（内容见 [editorMenuSections]）。 */
    fun onMenuAction(action: EditorMenuAction) {
        val ed = editorHolder[0]
        when (action) {
            EditorMenuAction.SAVE -> requestSave()
            EditorMenuAction.RELOAD -> requestReload(null)
            EditorMenuAction.EXIT -> attemptLeave()
            EditorMenuAction.UNDO -> {
                ed?.undo()
                syncUndoState(ed)
            }
            EditorMenuAction.REDO -> {
                ed?.redo()
                syncUndoState(ed)
            }
            EditorMenuAction.COPY_LINE -> copyCurrentLine()
            EditorMenuAction.CUT_LINE -> cutCurrentLine()
            EditorMenuAction.DELETE_LINE ->
                ed?.let { runWholeTextOp("删除行") { t, i -> LineOps.deleteLine(t, i) } }
            EditorMenuAction.CLEAR_LINE ->
                ed?.let { runWholeTextOp("清空行") { t, i -> LineOps.clearLine(t, i) } }
            EditorMenuAction.DUPLICATE_LINE ->
                ed?.let { runWholeTextOp("重复行") { t, i -> LineOps.duplicateLine(t, i) } }
            EditorMenuAction.TO_UPPER ->
                ed?.let { runWholeTextOp("转为大写") { t, _ -> LineOps.toUpperCase(t) } }
            EditorMenuAction.TO_LOWER ->
                ed?.let { runWholeTextOp("转为小写") { t, _ -> LineOps.toLowerCase(t) } }
            EditorMenuAction.INDENT ->
                ed?.let { runWholeTextOp("增加缩进") { t, _ -> LineOps.indent(t) } }
            EditorMenuAction.UNINDENT ->
                ed?.let { runWholeTextOp("减小缩进") { t, _ -> LineOps.unindent(t) } }
            EditorMenuAction.TOGGLE_COMMENT -> {
                val prefix = commentPrefix
                when {
                    prefix == null -> status = "当前语言不支持切换注释"
                    ed != null -> runWholeTextOp("切换注释") { t, _ -> LineOps.toggleComment(t, prefix) }
                }
            }
            EditorMenuAction.FIND -> {
                find.showFind = true
                findFocus = EditorSearchFocus.FIND
            }
            EditorMenuAction.REPLACE -> {
                find.showFind = true
                findFocus = EditorSearchFocus.REPLACE
            }
            EditorMenuAction.GOTO_LINE -> {
                gotoLineText = ((ed?.cursor?.leftLine ?: 0) + 1).toString()
                gotoLineDialog = true
            }
            EditorMenuAction.GOTO_LINE_START -> ed?.let {
                moveCaret(it, it.cursor.leftLine, toLineEnd = false)
                status = "已跳到行首"
            }
            EditorMenuAction.GOTO_LINE_END -> ed?.let {
                moveCaret(it, it.cursor.leftLine, toLineEnd = true)
                status = "已跳到行尾"
            }
            EditorMenuAction.GOTO_FILE_START -> ed?.let {
                moveCaret(it, 0, toLineEnd = false)
                status = "已跳到文件开头"
            }
            EditorMenuAction.GOTO_FILE_END -> ed?.let {
                moveCaret(it, it.lineCount - 1, toLineEnd = true)
                status = "已跳到文件结尾"
            }
            EditorMenuAction.LANGUAGE -> languageDialog = true
            EditorMenuAction.THEME -> themeDialog = true
            EditorMenuAction.EOL_LF -> applyEol(crlf = false)
            EditorMenuAction.EOL_CRLF -> applyEol(crlf = true)
            EditorMenuAction.WORDWRAP -> {
                val next = !wordwrap
                // 先翻本地状态让界面立即响应，写失败再翻回来（见下面的 saved 分支）
                wordwrap = next
                scope.launch {
                    val saved = container.prefs.setEditorWordwrap(next)
                    // 写失败要把本地值翻回去：`settings` 流没变，不翻的话「未保存」的提示与屏幕上
                    // 已经生效的换行显示互相矛盾（下一次进编辑器又会变回来，等于状态自己抖）。
                    if (!saved) wordwrap = !next
                    status = settingStatus(saved, "自动换行：${if (next) "开" else "关"}")
                }
            }
            EditorMenuAction.FLUENT_MODE -> {
                val next = !fluent
                scope.launch {
                    status = settingStatus(
                        container.prefs.setEditorFluentMode(next),
                        if (next) "已开启流畅模式（关闭语法高亮，大文本更流畅）" else "已关闭流畅模式",
                    )
                }
            }
            EditorMenuAction.FLUENT_AUTO -> scope.launch {
                status = settingStatus(
                    container.prefs.setEditorFluentMode(null),
                    "流畅模式：按文件大小自动（> ${Fmt.size(AUTO_FLUENT_BYTES)} 自动开启）",
                )
            }
            EditorMenuAction.CHARSET_RELOAD -> charsetReloadDialog = true
            EditorMenuAction.CHARSET_SAVE -> charsetSaveDialog = true
            EditorMenuAction.FONT_SIZE -> fontSizeDialog = true
            EditorMenuAction.WHITESPACE -> scope.launch {
                val next = !showWhitespace
                status = settingStatus(
                    container.prefs.setEditorShowWhitespace(next),
                    "显示空白符号：${if (next) "开" else "关"}",
                )
            }
            EditorMenuAction.MONOSPACE -> scope.launch {
                val next = !monospace
                status = settingStatus(
                    container.prefs.setEditorMonospace(next),
                    "等宽字体：${if (next) "开" else "关"}",
                )
            }
            EditorMenuAction.SYMBOL_BAR -> scope.launch {
                val next = !symbolBar
                status = settingStatus(
                    container.prefs.setEditorSymbolBar(next),
                    "符号输入栏：${if (next) "开" else "关"}",
                )
            }
            EditorMenuAction.INDENT_GUIDE -> scope.launch {
                val next = !indentGuide
                status = settingStatus(
                    container.prefs.setEditorIndentGuide(next),
                    "缩进参考线：${if (next) "开" else "关"}",
                )
            }
            EditorMenuAction.MAGNIFIER -> scope.launch {
                val next = !magnifier
                status = settingStatus(
                    container.prefs.setEditorMagnifier(next),
                    "放大镜：${if (next) "开" else "关"}",
                )
            }
            EditorMenuAction.FORMAT -> {
                val language = formatName
                if (ed != null && language != null) {
                    val inputLimit = formatInputLimitChars(inArchive)
                    if (ed.text.length > inputLimit) {
                        // 先按格式化自己的输入预算拒绝：否则格式化的 null 会被文案说成
                        // 「不是有效的 JSON」，压缩包内还少一句「先解压」的出路。
                        status = tooLargeText("格式化代码", ed.text.length, inputLimit, inArchive)
                    } else {
                        // 大文件的格式化挪到后台算（旧实现整个在主线程跑，几 MB JSON 会卡住/ANR）
                        runWholeTextOp(
                            action = "格式化代码",
                            failure = "格式化失败：内容不是有效的 ${language.uppercase()}，" +
                                "或超过格式化体积上限（$inputLimit 字符）",
                        ) { text, _ ->
                            CodeFormatter.format(
                                text,
                                language,
                                maxInputChars = inputLimit,
                                maxOutputChars = formatOutputLimitChars(inArchive),
                            )
                        }
                    }
                }
            }
            EditorMenuAction.COMPRESS -> ed?.let {
                runWholeTextOp(
                    action = "压缩代码",
                    done = "已压缩代码（去行尾空白 / 首尾空行）",
                ) { t, _ -> LineOps.trimTrailingWhitespace(t) }
            }
            EditorMenuAction.VALIDATE -> {
                val kind = validateKind
                val editor = ed
                when {
                    kind == null -> status = "当前语言不支持校验（仅 JSON / XML）"
                    editor == null -> Unit
                    else -> {
                        // 先按字符数拒绝，再复制全文（给超大文档做 toString 本身就是一次大分配）
                        val chars = editor.text.length
                        val refusal = wholeTextOpRefusal(chars, "校验语法", inArchive)
                        if (refusal != null) {
                            status = refusal
                        } else {
                            val snapshot = runEditorSafe { editor.text.toString() }
                            val snapshotFailure = snapshot.exceptionOrNull()
                            if (snapshotFailure != null) {
                                recordEditorFailure("validate", snapshotFailure, chars)
                                status = editorFailureText("校验语法", snapshotFailure, chars, inArchive)
                            } else {
                                val text = snapshot.getOrThrow()
                                scope.launch {
                                    status = "正在校验 ${EditorValidate.labelOf(kind)}…"
                                    // 逐字符扫描 O(n)，大文档同样不能占主线程
                                    val checked = withContext(Dispatchers.Default) {
                                        runEditorSafe { EditorValidate.validate(text, kind) }
                                    }
                                    val failure = checked.exceptionOrNull()
                                    status = if (failure != null) {
                                        recordEditorFailure("validate", failure, chars)
                                        editorFailureText("校验语法", failure, chars, inArchive)
                                    } else {
                                        checked.getOrNull()?.let {
                                            "校验失败（${EditorValidate.labelOf(kind)}）：$it"
                                        } ?: "校验通过：${EditorValidate.labelOf(kind)} 语法正确"
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    BackHandler(enabled = true) { attemptLeave() }

    // ---- 首次进入：后台加载语法/主题注册表（失败则退化为纯文本，不影响编辑）
    LaunchedEffect(Unit) {
        runCatching {
            withContext(Dispatchers.IO) { EditorLanguages.ensureInitialized(context) }
        }
        languagesReady = true
    }

    // ---- 草稿目录按龄清理（启动 / 进编辑器时各一次）：保留窗口与物化缓存同一档。
    // 保留当前文件的草稿（[draftFile]），否则「打开文件 → 清理 → 提示恢复」的顺序会把自己的草稿删掉。
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            runCatching {
                sweepStaleFiles(
                    editorDraftDir(container.appDirs.cacheDir),
                    keep = draftFile(),
                    maxAgeMs = DRAFT_RETENTION_MS,
                )
            }
        }
    }

    // ---- 退到后台时落草稿：Activity 被重建 / 进程被回收后，`remember` 的路由栈与正文一起消失，
    // 草稿是编辑器侧唯一的兜底（上游根因是 AppRoot 的 remember 路由栈，不在本单元范围）。
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) writeDraft()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // ---- 外部导航门禁（第 4 项）：点「传输结果」通知 / 分享多文件选中 / 定位原文件这些入口
    // 以前在 AppRoot 里直接改路由栈，把编辑器连同未保存正文一起销毁。现在它们只声明
    // 「想跳到哪」，由这里先走 [leaveEditor] 的离开确认（保存 / 明确丢弃之后才放行）。
    DisposableEffect(Unit) {
        val gate: (() -> Unit) -> Unit = { action -> leaveEditor(action) }
        container.editorLeaveGuard.register(gate)
        onDispose { container.editorLeaveGuard.unregister(gate) }
    }

    // ---- 打开文件：一律整篇进编辑器（> 16 MB 先确认、> 64 MB 拒绝；> 2 MB 自动开流畅模式）
    // retryToken：错误页的「重试」自增它就重跑（与 PreviewScreen 同一范式）。
    LaunchedEffect(uri, retryToken) {
        try {
            val vfs = container.resolveSession(uri) ?: throw IllegalStateException("会话不可用")
            val info = withContext(Dispatchers.IO) { vfs.stat(uri) }
            meta = info
            originalMode = info.permissions
            // 只读挂载（压缩包内条目）：保存入口关掉 + 常驻提示，而不是等用户按保存才报错
            readOnly = !vfs.capabilities.writable
            val fileName = info.name.ifEmpty { uri.name }
            val auto = EditorLanguages.scopeOf(fileName)
            autoScope = auto
            currentExt = fileName.substringAfterLast('.', "").lowercase()
            // 「语法」手动选择按扩展名记忆（设置里持久化）；没有记录 = 自动识别
            val override = container.settings.value.editorLangOverrides[currentExt]
            manualLanguage = override != null
            scopeName = override ?: auto
            // 「自动换行」：用户显式设过就以用户为准，否则按语言默认
            wordwrap = settings.editorWordwrap ?: defaultWordwrap(override ?: auto)
            // 压缩包内更保守：先按包内上限拒绝（> 16 MB 建议先解压），普通文件仍走 2/16/64 MB 三档
            val openRefusal = editorOpenRefusal(info.size, inArchive, OPEN_LIMIT_BYTES)
            if (openRefusal != null) {
                error = openRefusal
                loading = false
            } else {
                val plan = editorOpenPlan(info.size)
                when (plan.decision) {
                    EditorOpenDecision.REFUSE -> {
                        error = "文件过大（${Fmt.size(info.size)}），编辑器最多打开 ${Fmt.size(OPEN_LIMIT_BYTES)} 的文本文件"
                        loading = false
                    }
                    EditorOpenDecision.CONFIRM -> {
                        // 保持 loading：用户确认后再读，取消就退出本页
                        pendingOpenSize = info.size
                        confirmLargeOpen = true
                    }
                    EditorOpenDecision.OPEN -> {
                        autoFluent = plan.autoFluent
                        // 读取 / 解码 / setText 的 OOM 由 openWhole 收成文案（Error 不能冒到进程级）
                        val failure = openWhole(vfs, null)
                        if (failure != null) {
                            error = failure
                        } else {
                            if (plan.autoFluent) {
                                // 放在装载之后：openWhole 会清掉自己的「正在装载」提示，避免覆盖它
                                status = autoFluentNotice()
                            }
                            // 有比源文件新的草稿就问「恢复 / 丢弃 / 取消」（见 draftRestoreDecision）
                            offerDraft(info.lastModified)
                        }
                        loading = false
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            recordEditorFailure("open", t, 0)
            error = editorFailureText("打开文件", t, 0, inArchive)
            loading = false
        }
    }

    // ---- 装载结束（成功 / 拒绝 / 失败 / 大文件确认后装载完毕）：通知外壳撤回加载租约。
    // `loading` 在「等用户确认大文件」期间保持 true，正好对应「装载还没走完」。
    LaunchedEffect(loading) {
        if (!loading) onLoadSettled()
    }

    val findHistory = settings.inputHistory[PrefsStore.RecordKeys.EDITOR_FIND].orEmpty()
    val replaceHistory = settings.inputHistory[PrefsStore.RecordKeys.EDITOR_REPLACE].orEmpty()

    val menuInput = EditorMenuInput(
        canFormat = canFormat,
        canValidate = validateKind != null,
        canToggleComment = commentPrefix != null,
        wordwrap = wordwrap,
        fluentMode = fluent,
        fluentManual = settings.editorFluentMode != null,
        showWhitespace = showWhitespace,
        monospace = monospace,
        symbolBar = symbolBar,
        indentGuide = indentGuide,
        magnifier = magnifier,
        fontSize = fontSize,
        languageLabel = EditorLanguages.labelOf(scopeName) ?: "纯文本",
        languageManual = manualLanguage,
        themeLabel = EditorLanguages.themeLabel(editorTheme),
    )

    Column(Modifier.fillMaxSize().safeAreaPadding()) {
        EditorTopBar(
            // 只读挂载在标题上就说清（顶栏没有常驻副标题的位置，详细信息在下面那条横幅里）
            title = (meta?.name ?: uri.name) +
                (if (dirty) " *" else "") +
                (if (readOnly) "（只读）" else ""),
            onBack = { attemptLeave() },
            canUndo = canUndo,
            canRedo = canRedo,
            // 只读挂载不给保存按钮：旧实现只看「脏不脏」，压缩包内条目必然保存失败
            canSave = editorSaveEnabled(dirty, diskOperationBusy, readOnly),
            menuInput = menuInput,
            onUndo = { editorHolder[0]?.let { it.undo(); syncUndoState(it) } },
            onRedo = { editorHolder[0]?.let { it.redo(); syncUndoState(it) } },
            onSave = { requestSave() },
            onToggleFind = {
                if (find.showFind) {
                    find.close(editorHolder[0])
                } else {
                    findFocus = EditorSearchFocus.FIND
                    find.showFind = true
                }
            },
            onMenuAction = { onMenuAction(it) },
        )

        // 只读挂载（压缩包内条目）的常驻提示 + 出路：不是等用户按保存才报错，
        // 而是打开就说清「写不回去」并给一条能走的路（复制到窗格）。
        if (readOnly) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    readOnlyNotice(inArchive),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { copySourceToPane() }) { Text("复制原件到窗格") }
            }
        }

        status?.let {
            Text(
                it,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
            )
        }

        when {
            loading -> LoadingState(modifier = Modifier.weight(1f).fillMaxWidth())
            // 首开失败给「重试」入口：旧实现只有一屏死文案，网络抖动 / 会话刚断就只能退出去重进
            error != null -> ErrorState(
                "打开失败：$error",
                actionLabel = "重试",
                onAction = {
                    error = null
                    loading = true
                    retryToken++
                },
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
            else -> {
                Column(Modifier.weight(1f).fillMaxWidth()) {
                    AndroidView(
                        factory = { ctx ->
                            CodeEditor(ctx).apply {
                                setTypefaceText(Typeface.MONOSPACE)
                                setLineNumberEnabled(true)
                                setWordwrap(false)
                                setTabWidth(4)
                                setTextSize(fontSize.toFloat())
                                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                                // 编辑即「已修改」；整体换文本（装载/重载）不算（撤销栈由 pushText 重置）
                                subscribeEvent(ContentChangeEvent::class.java) { event, _ ->
                                    if (event.action != ContentChangeEvent.ACTION_SET_NEW_TEXT) {
                                        documentOperations.changed()
                                        dirty = true
                                        charCount = text.length
                                        lineTotal = this.lineCount
                                        syncUndoState(this)
                                    }
                                }
                                // 搜索结果就绪（主线程派发；再延后一帧，保证 lastResults 已生效）
                                subscribeEvent(PublishSearchResultEvent::class.java) { _, _ ->
                                    postInLifecycle { find.onResultsPublished(this) }
                                }
                                editorHolder[0] = this
                            }
                        },
                        update = { ed ->
                            if (languagesReady) {
                                if (appliedLanguage[0] == NoLanguage || appliedLanguage[0] != effectiveScope) {
                                    appliedLanguage[0] = effectiveScope
                                    EditorLanguages.applyLanguage(ed, effectiveScope)
                                }
                                val schemeKey = "$dark|$editorTheme"
                                if (appliedSchemeKey[0] != schemeKey) {
                                    appliedSchemeKey[0] = schemeKey
                                    ed.colorScheme = EditorLanguages.createColorScheme(
                                        dark = dark,
                                        background = editorBackground,
                                        gutterText = editorGutterText,
                                        currentLine = editorCurrentLine,
                                        theme = editorTheme,
                                    )
                                }
                            }
                            if (appliedFontSize[0] != fontSize) {
                                appliedFontSize[0] = fontSize
                                ed.setTextSize(fontSize.toFloat())
                            }
                            if (appliedWordwrap[0] != wordwrap) {
                                appliedWordwrap[0] = wordwrap
                                ed.setWordwrap(wordwrap)
                            }
                            // 显示空白符号（NP `blank_symbol`）：空格 / Tab / 空行都画出来
                            if (appliedWhitespace[0] != showWhitespace) {
                                appliedWhitespace[0] = showWhitespace
                                ed.setNonPrintablePaintingFlags(if (showWhitespace) WHITESPACE_FLAGS else 0)
                            }
                            if (appliedMonospace[0] != monospace) {
                                appliedMonospace[0] = monospace
                                ed.setTypefaceText(if (monospace) Typeface.MONOSPACE else Typeface.DEFAULT)
                            }
                            // 缩进参考线（NP `reference_line`）：当前代码块的竖线 + 块高亮
                            if (appliedIndentGuide[0] != indentGuide) {
                                appliedIndentGuide[0] = indentGuide
                                ed.setHighlightCurrentBlock(indentGuide)
                                ed.props.drawSideBlockLine = indentGuide
                            }
                            if (appliedMagnifier[0] != magnifier) {
                                appliedMagnifier[0] = magnifier
                                runCatching { ed.getComponent(Magnifier::class.java).isEnabled = magnifier }
                            }
                            // 流畅模式：当前行 / 括号高亮一并关掉
                            if (appliedFluent[0] != fluent) {
                                appliedFluent[0] = fluent
                                ed.setHighlightCurrentLine(!fluent)
                                ed.setHighlightBracketPair(!fluent)
                            }
                            val versionToApply = textVersion // 只让版本号进入 Compose 快照
                            applyText[0]?.let { (version, text) ->
                                if (version == versionToApply && appliedVersion[0] != version) {
                                    appliedVersion[0] = version
                                    // setText 在布局阶段重建整篇文档：OOM 是 Error，不兜住就是闪退。
                                    val applied = runEditorSafe {
                                        ed.setText(text)
                                        ed.setSelection(0, 0, true)
                                    }
                                    // 撤销 / 重做按钮态由 ContentChangeEvent 回调同步（这里不写 Compose 状态）
                                    applyText[0] = null
                                    applied.exceptionOrNull()?.let { failure ->
                                        recordEditorFailure("setText", failure, text.length)
                                        val message = editorFailureText("装载文本", failure, text.length, inArchive)
                                        // update 在布局阶段，不能直接写 Compose 状态：延后到下一个主线程消息
                                        ed.post { error = message }
                                    }
                                }
                            }
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                    Text(
                        buildString {
                            append("$lineTotal 行 · $charCount 字符 · $charset")
                            append(" · " + (EditorLanguages.labelOf(scopeName) ?: "纯文本"))
                            if (fluent) append(" · 流畅模式")
                            meta?.size?.let { append(" · ${Fmt.size(it)}") }
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
            }
        }

        if (find.showFind) {
            EditorSearchBar(
                findText = find.findText,
                onFindTextChange = { find.findText = it },
                replaceText = find.replaceText,
                onReplaceTextChange = { find.replaceText = it },
                findHistory = findHistory,
                replaceHistory = replaceHistory,
                options = EditorSearchOptionsState(find.useRegex, find.matchCase, find.wholeWord),
                optionsMenuExpanded = find.optionsMenuExpanded,
                onOptionsMenuExpandedChange = { find.optionsMenuExpanded = it },
                onToggleRegex = { find.useRegex = it; find.invalidateQuery() },
                onToggleMatchCase = { find.matchCase = it; find.invalidateQuery() },
                onToggleWholeWord = { find.wholeWord = it; find.invalidateQuery() },
                onPrevious = { editorHolder[0]?.let { find.jump(it, backward = true) } },
                onNext = { editorHolder[0]?.let { find.jump(it, backward = false) } },
                onReplace = { editorHolder[0]?.let { find.replaceCurrent(it) } },
                onReplaceAll = { editorHolder[0]?.let { find.replaceAll(it, inArchive) } },
                focusTarget = findFocus,
            )
        }

        // ---- 符号输入栏（NP `symbol_input`；底部一条，可横滑）
        if (symbolBar) {
            EditorSymbolBar(
                textColor = MaterialTheme.colorScheme.onSurface,
                background = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                onSymbol = { insertSymbol(it) },
            )
        }
    }

    if (languageDialog) {
        EditorLanguageDialog(
            selectedScope = scopeName,
            autoScope = autoScope,
            manual = manualLanguage,
            onPick = { chooseLanguage(it) },
            onDismiss = { languageDialog = false },
        )
    }

    if (themeDialog) {
        EditorOptionDialog(
            title = "配色风格",
            subtitle = "「跟随应用」的底色与行号栏对齐应用配色；固定主题使用主题自带配色。",
            options = EditorLanguages.THEME_OPTIONS,
            selected = editorTheme,
            onPick = { value ->
                themeDialog = false
                scope.launch { container.prefs.setEditorTheme(value) }
                status = "配色风格：${EditorLanguages.themeLabel(value)}"
            },
            onDismiss = { themeDialog = false },
        )
    }

    if (fontSizeDialog) {
        EditorOptionDialog(
            title = "字体大小",
            subtitle = "当前 $fontSize",
            options = FONT_SIZES.map { it.toString() to if (it == DEFAULT_FONT_SIZE) "$it（默认）" else "$it" },
            selected = fontSize.toString(),
            onPick = { value ->
                fontSizeDialog = false
                value.toIntOrNull()?.let { size -> scope.launch { container.prefs.setEditorFontSize(size) } }
            },
            onDismiss = { fontSizeDialog = false },
        )
    }

    if (charsetReloadDialog) {
        EditorOptionDialog(
            title = "指定编码重新加载",
            subtitle = "当前识别为 $charset；选错编码会显示为乱码，可再换一个。",
            options = EditorCharsets.reloadOptions(),
            selected = charset,
            onPick = { value ->
                charsetReloadDialog = false
                requestReload(value)
            },
            onDismiss = { charsetReloadDialog = false },
        )
    }

    if (charsetSaveDialog) {
        EditorOptionDialog(
            title = "指定保存的编码",
            subtitle = "写回时按所选编码编码；无法表示的字符会转存 UTF-8 并在状态栏注明。",
            options = EditorCharsets.saveOptions(),
            selected = charset,
            onPick = { value ->
                charsetSaveDialog = false
                requestSave(useCharset = value)
            },
            onDismiss = { charsetSaveDialog = false },
        )
    }

    if (gotoLineDialog) {
        EditorGotoLineDialog(
            text = gotoLineText,
            onTextChange = { gotoLineText = it },
            lineTotal = lineTotal,
            editor = editorHolder[0],
            onStatus = { status = it },
            onDismiss = { gotoLineDialog = false },
        )
    }

    if (confirmDiscard) {
        EditorDiscardDialog(
            fileName = meta?.name ?: uri.name,
            // 只读挂载（压缩包内条目）没有「保存」这条路：按钮直接不出现，别挖一个必失败的路
            canSave = !readOnly,
            // 第 4 项：保存 / 放弃之后执行的是「离开确认记下的那个导航」（可能是通知带来的换页），
            // 不再一律 onBack() —— 否则外部入口的导航意图会被悄悄改成「回上一页」。
            onSaveAndLeave = { confirmDiscard = false; requestSave { leaveAfterConfirm() } },
            // 明确「放弃修改」= 这些内容不要了：连草稿一起删，否则下次打开又会问「要不要恢复」
            onDiscard = { confirmDiscard = false; discardDraft(); leaveAfterConfirm() },
            onDismiss = { confirmDiscard = false; pendingLeave = null },
        )
    }

    if (confirmReload) {
        EditorConfirmDialog(
            title = "重新加载",
            message = "「${meta?.name ?: uri.name}」有未保存的修改，重新加载会丢弃这些修改。",
            confirmLabel = "丢弃并重新加载",
            onConfirm = {
                confirmReload = false
                // 同上：丢弃的修改不该以草稿形式再冒出来
                discardDraft()
                reload(pendingReloadCharset)
            },
            onDismiss = { confirmReload = false },
        )
    }

    if (confirmLargeOpen) {
        EditorConfirmDialog(
            title = "文件较大",
            message = "「${meta?.name ?: uri.name}」${Fmt.size(pendingOpenSize)}，" +
                "打开可能需要几秒并占用较多内存；打开后会自动开启流畅模式（关语法高亮）。",
            confirmLabel = "打开",
            onConfirm = {
                confirmLargeOpen = false
                autoFluent = true
                scope.launch {
                    try {
                        val vfs = container.resolveSession(uri) ?: throw IllegalStateException("会话不可用")
                        // 确认之后文件也可能变大 / 远端 size 不准：openWhole 用实际上限兜底并把 OOM 收成文案
                        val failure = openWhole(vfs, null)
                        if (failure != null) {
                            error = failure
                        } else {
                            status = autoFluentNotice()
                            // 确认后才装载的大文件同样要问草稿（offerDraft 内部只读一次文件）
                            offerDraft(meta?.lastModified ?: -1L)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        recordEditorFailure("openConfirmed", t, 0)
                        error = editorFailureText("打开文件", t, 0, inArchive)
                    } finally {
                        loading = false
                    }
                }
            },
            onDismiss = {
                confirmLargeOpen = false
                onBack()
            },
        )
    }

    // 发现未保存草稿（比源文件新）：恢复 / 丢弃 / 取消
    pendingDraft?.let { offer ->
        EditorDraftDialog(
            fileName = meta?.name ?: uri.name,
            savedAt = draftTimestampText(offer.savedAt),
            chars = offer.chars,
            onRestore = {
                pendingDraft = null
                // 恢复只把草稿灌回正文并标记为「已修改」，磁盘上的文件不动；草稿留着（仍是未保存状态）
                val failure = pushText(offer.text)
                if (failure != null) {
                    status = failure
                } else {
                    dirty = true
                    status = "已恢复草稿（${draftTimestampText(offer.savedAt)}，${offer.chars} 字符）；记得保存"
                }
            },
            onDiscard = {
                pendingDraft = null
                scope.launch {
                    withContext(Dispatchers.IO) { runCatching { offer.file.delete() } }
                    status = "已丢弃草稿"
                }
            },
            // 取消 = 什么都不动：草稿仍在磁盘上，下次打开还会问
            onDismiss = {
                pendingDraft = null
                status = "草稿已保留，下次打开再询问"
            },
        )
    }

    // 保存前的外部改动（四态里的 CHANGED / MISSING）：标题与按钮按实际状态说话，
    // 「文件没了」不再被说成「被其他程序修改过」。
    pendingSaveGuard?.let { guard ->
        EditorConfirmDialog(
            title = guard.title,
            message = guard.prompt ?: "",
            confirmLabel = guard.confirmLabel,
            onConfirm = {
                pendingSaveGuard = null
                val done = pendingSaveDone
                pendingSaveDone = {}
                requestSave(useCharset = pendingSaveCharset, overwrite = true, onSaved = done)
            },
            onDismiss = {
                pendingSaveGuard = null
                pendingSaveDone = {}
                status = "已取消保存"
            },
        )
    }
}

/** 取编辑器当前行文本（剪贴板用）；无实例 / 越界返回 null。 */
private fun lineTextOf(ed: CodeEditor?): String? =
    ed?.let { runCatching { it.text.getLineString(it.cursor.leftLine) }.getOrNull() }

/**
 * 待确认的草稿：磁盘上的草稿文件 + 已经读进内存的正文。
 *
 * [savedAt] 是草稿文件最后修改时间（展示「保存于 …」），[chars] 是草稿字符数（对话框里给用户
 * 一个「这份草稿有多大」的判断依据）。
 */
private data class EditorDraftOffer(
    val file: File,
    val text: String,
    val savedAt: Long,
    val chars: Int,
)

/** 「尚未设置过语言」的哨兵（用来区分「没设置」与「设置成纯文本」）。 */
private val NoLanguage = Any()

/**
 * 「显示空白符号」的绘制标志：行首 / 行内 / 行尾空白 + 空行内的空白。
 * 不打开 `FLAG_DRAW_LINE_SEPARATOR`（换行符）与 `FLAG_DRAW_TAB_SAME_AS_SPACE`：
 * Tab 保留 sora 默认的箭头式画法（与 MT / NP 观感一致）。
 */
private const val WHITESPACE_FLAGS = CodeEditor.FLAG_DRAW_WHITESPACE_LEADING or
    CodeEditor.FLAG_DRAW_WHITESPACE_INNER or
    CodeEditor.FLAG_DRAW_WHITESPACE_TRAILING or
    CodeEditor.FLAG_DRAW_WHITESPACE_FOR_EMPTY_LINE
