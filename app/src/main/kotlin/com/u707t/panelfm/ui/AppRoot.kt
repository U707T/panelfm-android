package com.u707t.panelfm.ui

import androidx.core.net.toUri
import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.u707t.panelfm.core.common.Fmt
import com.u707t.panelfm.core.common.MimeTypes
import com.u707t.panelfm.core.ui.MtSpec
import androidx.compose.ui.platform.LocalContext
import com.u707t.panelfm.AppContainer
import com.u707t.panelfm.LocalNetwork
import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.open.IncomingState
import com.u707t.panelfm.ui.bookmarks.BookmarksScreen
import com.u707t.panelfm.ui.browser.DualPaneScreen
import com.u707t.panelfm.ui.browser.SavedRoute
import com.u707t.panelfm.ui.browser.openArchiveInPane
import com.u707t.panelfm.ui.browser.previewPushNeeded
import com.u707t.panelfm.ui.browser.revealIn
import com.u707t.panelfm.ui.browser.restoreRouteStack
import com.u707t.panelfm.ui.browser.saveRouteTokens
import com.u707t.panelfm.ui.connections.ConnectionEditScreen
import com.u707t.panelfm.ui.connections.LanScanScreen
import com.u707t.panelfm.ui.connections.connectionTypeForScanPort
import com.u707t.panelfm.ui.home.HomeScreen
import com.u707t.panelfm.ui.preview.PreviewScreen
import com.u707t.panelfm.ui.preview.PreviewResumeAttempt
import com.u707t.panelfm.ui.preview.previewCrashedSince
import com.u707t.panelfm.ui.preview.previewLeaseBlocksResume
import com.u707t.panelfm.ui.preview.resumeTextTooHeavy
import com.u707t.panelfm.ui.settings.SettingsScreen
import com.u707t.panelfm.ui.tasks.TasksScreen
import com.u707t.panelfm.ui.tools.TextDiffScreen
import com.u707t.panelfm.ui.tools.AppsScreen
import com.u707t.panelfm.ui.tools.NetToolboxScreen
import com.u707t.panelfm.ui.tools.RemoteScreen
import com.u707t.panelfm.ui.tools.TextToolboxScreen
import com.u707t.panelfm.ui.tools.TrashScreen

internal enum class StartupPermissionStep { STORAGE, LEGACY_STORAGE, LOCAL_NETWORK, NOTIFICATIONS, DONE }

internal fun firstStartupPermissionStep(
    sdk: Int,
    allFilesGranted: Boolean,
    legacyReadGranted: Boolean,
    legacyWriteGranted: Boolean,
    localNetworkGranted: Boolean,
    notificationsGranted: Boolean,
): StartupPermissionStep = startupPermissionSteps(
    sdk, allFilesGranted, legacyReadGranted, legacyWriteGranted, localNetworkGranted, notificationsGranted,
).firstOrNull() ?: StartupPermissionStep.DONE

internal fun startupPermissionSteps(
    sdk: Int,
    allFilesGranted: Boolean,
    legacyReadGranted: Boolean,
    legacyWriteGranted: Boolean,
    localNetworkGranted: Boolean,
    notificationsGranted: Boolean,
): List<StartupPermissionStep> = buildList {
    if (sdk >= 30 && !allFilesGranted) add(StartupPermissionStep.STORAGE)
    if (sdk in 26..29 && (!legacyReadGranted || !legacyWriteGranted)) add(StartupPermissionStep.LEGACY_STORAGE)
    if (sdk >= 37 && !localNetworkGranted) add(StartupPermissionStep.LOCAL_NETWORK)
    if (sdk >= 33 && !notificationsGranted) add(StartupPermissionStep.NOTIFICATIONS)
}

/** 简单屏幕栈（不引入 navigation-compose：单人项目减少依赖，行为完全可控）。 */
sealed interface Screen {
    data object Home : Screen

    /** 打开即是双列（MT 手册：进入 MT 管理器首先看到的是左右两个文件列表窗口） */
    data object Browser : Screen
    data object Tasks : Screen
    data object Settings : Screen
    data object Bookmarks : Screen
    data object LanScan : Screen
    /** 网络工具箱（Ping / DNS / HTTP / 端口，v2.1.0） */
    data object NetToolbox : Screen
    /** 字符串工具箱（编码 / 摘要 / 文本 / 进制，v2.0.12，借鉴 NP管理器「工具箱」） */
    data object TextToolbox : Screen
    data object Trash : Screen
    data object Apps : Screen
    data object Remote : Screen
    /** 断点续传管理（v2.7.0）：看得到 / 清得掉取消与失败留下的断点记录 */
    data object Resume : Screen
    data class ConnectionEdit(
        val connectionId: Long?,
        val prefillHost: String? = null,
        val prefillPort: Int? = null,
        val initialType: com.u707t.panelfm.core.model.ConnectionType? = null,
    ) : Screen
    data class Preview(val request: com.u707t.panelfm.ui.preview.PreviewRequest) : Screen
    data class TextDiff(val left: VfsUri, val right: VfsUri) : Screen
}

/**
 * 路由栈 → 可持久化 token（`rememberSaveable` 的 `stateSaver`）。
 *
 * 为什么需要它（审计 🟡）：栈原来是 `remember { mutableStateOf(...) }`，改字号 / 语言 / 密度、
 * 分屏或低内存回收都会重建 Activity → 栈清零，用户正看的预览 / 编辑器 / 设置页全丢。
 *
 * 编解码与降级规则全在纯函数 [saveRouteTokens] / [restoreRouteStack]（ui/browser/RouteStackCodec.kt，
 * 有单测）；这里只做唯一知道各页构造参数的 `Screen ↔ SavedRoute` 映射。
 *
 * 产物是 `ArrayList<String>` —— Bundle 能直接装（不能用自定义 Parcelable）。
 */
internal val ScreenStackSaver: Saver<List<Screen>, ArrayList<String>> =
    Saver(
        save = { screens -> ArrayList(saveRouteTokens(screens.map { it.toSavedRoute() })) },
        restore = { tokens ->
            // restoreRouteStack 保证非空（坏/空存档一律回 [Browser]），这里不需要再兜一次
            restoreRouteStack(tokens).map { it.toScreen() }
        },
    )

/** 屏幕 → 可保存路由；null = 这一页不可保存（例如新建连接表单，栈在此截断）。 */
private fun Screen.toSavedRoute(): SavedRoute? = when (this) {
    Screen.Browser -> SavedRoute.Browser
    Screen.Home -> SavedRoute.Home
    Screen.Tasks -> SavedRoute.Tasks
    Screen.Settings -> SavedRoute.Settings
    Screen.Bookmarks -> SavedRoute.Bookmarks
    Screen.LanScan -> SavedRoute.LanScan
    Screen.NetToolbox -> SavedRoute.NetToolbox
    Screen.TextToolbox -> SavedRoute.TextToolbox
    Screen.Trash -> SavedRoute.Trash
    Screen.Apps -> SavedRoute.Apps
    Screen.Remote -> SavedRoute.Remote
    Screen.Resume -> SavedRoute.Resume
    // 只存 id：prefillHost / prefillPort / initialType 是「扫描带过来的一次性草稿」，恢复时置空
    is Screen.ConnectionEdit -> connectionId
        ?.let { SavedRoute.ConnectionEdit(it) }
    is Screen.Preview -> SavedRoute.Preview(
        uri = request.uri.toString(),
        mode = request.mode.name,
    )
    is Screen.TextDiff -> SavedRoute.TextDiff(
        left = left.toString(),
        right = right.toString(),
    )
}

/** 可保存路由 → 屏幕。URI 一定已被 [restoreRouteStack] 校验过；认不出的模式退回 AUTO。 */
private fun SavedRoute.toScreen(): Screen = when (this) {
    SavedRoute.Browser -> Screen.Browser
    SavedRoute.Home -> Screen.Home
    SavedRoute.Tasks -> Screen.Tasks
    SavedRoute.Settings -> Screen.Settings
    SavedRoute.Bookmarks -> Screen.Bookmarks
    SavedRoute.LanScan -> Screen.LanScan
    SavedRoute.NetToolbox -> Screen.NetToolbox
    SavedRoute.TextToolbox -> Screen.TextToolbox
    SavedRoute.Trash -> Screen.Trash
    SavedRoute.Apps -> Screen.Apps
    SavedRoute.Remote -> Screen.Remote
    SavedRoute.Resume -> Screen.Resume
    is SavedRoute.ConnectionEdit ->
        Screen.ConnectionEdit(connectionId)
    is SavedRoute.Preview -> Screen.Preview(
        com.u707t.panelfm.ui.preview.PreviewRequest(
            VfsUri.parseStored(uri),
            runCatching { com.u707t.panelfm.ui.preview.PreviewMode.valueOf(mode) }
                .getOrDefault(com.u707t.panelfm.ui.preview.PreviewMode.AUTO),
        ),
    )
    is SavedRoute.TextDiff ->
        Screen.TextDiff(VfsUri.parseStored(left), VfsUri.parseStored(right))
}

@Composable
fun AppRoot(container: AppContainer, suppressAutoResume: Boolean = false) {
    val context = LocalContext.current
    // 栈要活过 Activity 重建（改字号 / 语言 / 密度、分屏、低内存回收）。
    // 用 rememberSaveable + 自定义 Saver：只存「可序列化最小栈」，不可保存的页在恢复时截断。
    var stack by rememberSaveable(stateSaver = ScreenStackSaver) {
        mutableStateOf(listOf<Screen>(Screen.Browser))
    }
    val resumeAttempt = remember {
        PreviewResumeAttempt(stack).also { attempt ->
            // 恢复出来的栈（不只根页）= 这是 Activity 重建，不是冷启动：用户已经回到原来那一页，
            // 不要再把「上次预览」叠上来（否则会变成两层预览）。
            // 冷启动（栈只有 Browser）时保持原行为，不动。
            if (stack.size > 1) attempt.invalidate()
        }
    }
    val push: (Screen) -> Unit = { stack = stack + it }
    val pop: () -> Unit = { if (stack.size > 1) stack = stack.dropLast(1) }

    // 预览 / 编辑「接收文件」里的副本时给它一个缓存租约（审计 🔵3）。
    //
    // 为什么需要：`consume()` 在进入预览前就把状态打回 Idle，那份副本随即变成普通缓存文件，
    // 下一次容量清理（512 MB 上限）就可能把正在看的东西删掉 —— 视频播一半黑屏、翻页报
    // 「文件不存在」、编辑保存失败。接收器侧的租约已经实现并有清理用例，这里只做接线：
    // 栈顶是预览页时登记，离开（切页 / 返回 / 进程重建）时归还；非「接收文件」卷静默忽略。
    val previewingUri = (stack.lastOrNull() as? Screen.Preview)?.request?.uri
    DisposableEffect(previewingUri) {
        previewingUri?.let { container.incoming.leaseCopy(it) }
        onDispose { previewingUri?.let { container.incoming.releaseCopy(it) } }
    }

    // 「点传输结果通知」：消费一次性请求并跳到任务页（v2.7.0）。
    // v2.7.6（审计 🟡8）：改为订阅 StateFlow —— 旧实现用普通布尔 + LaunchedEffect(Unit)，
    // 热启动（进程还活着时点通知）不会触发重组，点了没反应。冷启动 / 热启动现在同一入口。
    val pendingOpenTasks by container.pendingOpenTasks.collectAsState()
    LaunchedEffect(pendingOpenTasks) {
        if (pendingOpenTasks) {
            // 第 4 项：通知点进来时屏上可能是编辑器 —— 先走编辑器的「离开确认」，
            // 保存 / 明确丢弃之后才换页，不再直接压栈销毁未保存的正文。
            // 复核第 3 项：消费挪进「确实换页」的回调里 —— 编辑器忙时早退（leaveEditor 的
            // `documentOperations.inProgress`）或用户在确认框里点取消时，请求保持未消费，
            // 下次进入这个入口仍能到达，而不是点一次通知就被静默吃掉。
            container.editorLeaveGuard.leaveThen {
                if (container.consumeOpenTasks()) stack = stack + Screen.Tasks
            }
        }
    }

    // 写设置失败的统一出口（审计 🟡2 / P2-2）：`PrefsStore.writeFailures` 没有 replay，
    // 只在设置页收集会漏掉主题快捷按钮 / 文件夹排序 / 编辑器开关这些入口 —— 磁盘满时它们
    // 仍然静默弹回。挂在 AppRoot（所有页面都在它下面）保证「无论从哪儿写失败都看得见」，
    // 设置页的「设置未保存」弹窗仍然保留（那里还要说明怎么处理）。
    LaunchedEffect(Unit) {
        container.prefs.writeFailures.collect {
            container.browser.showStatus("设置未保存：存储不可写")
        }
    }

    /**
     * 「定位此文件」：打开所在目录并高亮它（只是指路，**不进多选**）。
     *
     * 复用浏览器已有的定位链路（`revealIn` → `revealUri` → 列表加载完成后高亮并滚动），
     * 不在 AppRoot 里另写一套导航。根目录或拿不到父目录时只给提示，不硬跳。
     */
    val locateInBrowser: (VfsUri, String) -> Unit = { uri, name ->
        val parent = uri.parent
        if (parent == null) {
            container.browser.showStatus("「$name」位于根目录，无法定位")
        } else {
            container.browser.revealIn(
                container.browser.state.value.focused,
                parent,
                uri,
                connectionId = null,
                label = null,
            )
            container.browser.showStatus("已定位到「$name」")
        }
    }

    BackHandler(enabled = stack.size > 1) { pop() }

    // 退出：栈底时由这里兜底。
    //  - 「退出前双次确认」开启 → 连按两次才退出；
    //  - 关闭（默认）→ 直接退到桌面（moveTaskToBack 而不是 finish：与 MT 一致，
    //    回来时还在原来的目录，不会丢现场）。
    var exitArmed by remember { mutableStateOf(false) }
    val settingsForExit by container.settings.collectAsState()
    BackHandler(enabled = stack.size <= 1) {
        val activity = context as? android.app.Activity
        if (!settingsForExit.confirmExit || exitArmed) {
            runCatching { activity?.moveTaskToBack(true) }
        } else {
            exitArmed = true
            android.widget.Toast.makeText(context, "再按一次退出程序", android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    LaunchedEffect(exitArmed) {
        if (exitArmed) {
            kotlinx.coroutines.delay(2000)
            exitArmed = false
        }
    }

    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose { runCatching { container.browser.persistPaths() } }
    }

    // 预览请求（点击文件）由控制器发起
    val previewRequest by container.browser.previewRequest.collectAsState()
    LaunchedEffect(previewRequest) {
        previewRequest?.let {
            container.browser.dismissPreviewRequest()
            // Activity 重建后栈可能已经恢复在同一个预览上：不要再叠一层（见 previewPushNeeded）
            val top = stack.lastOrNull() as? Screen.Preview
            if (previewPushNeeded(
                    topUri = top?.request?.uri?.toString(),
                    topMode = top?.request?.mode?.name,
                    requestUri = it.uri.toString(),
                    requestMode = it.mode.name,
                )
            ) {
                push(Screen.Preview(it))
            }
        }
    }
    val diffRequest by container.browser.diffRequest.collectAsState()
    LaunchedEffect(diffRequest) {
        diffRequest?.let { (l, r) ->
            container.browser.dismissDiffRequest()
            push(Screen.TextDiff(l, r))
        }
    }

    // 外部「用其他应用打开」：复制完成后直接进预览；复制中由下面的模态对话框显示进度。
    // key 只取「终态」：Copying 每 200ms 变一次，不能让它反复重启这个 effect。
    val incoming by container.incoming.state.collectAsState()
    val incomingTerminal = when (incoming) {
        is IncomingState.Ready -> incoming
        is IncomingState.Error -> incoming
        is IncomingState.Located -> incoming
        is IncomingState.Batch -> incoming
        else -> null
    }
    var pendingIncoming by remember { mutableStateOf<IncomingState.Ready?>(null) }
    var approvedIncoming by remember { mutableStateOf<IncomingState.Ready?>(null) }
    // 定位请求也可能在预览页里到达：同样要问一句，避免把用户正在编辑的窗格切走。
    var pendingLocate by remember { mutableStateOf<IncomingState.Located?>(null) }
    var approvedLocate by remember { mutableStateOf<IncomingState.Located?>(null) }
    // 分享面板一次收到多个文件时，先让用户挑一个再进预览/定位。
    var batchPicker by remember { mutableStateOf<IncomingState.Batch?>(null) }
    LaunchedEffect(incomingTerminal, approvedIncoming, approvedLocate) {
        val approved = approvedIncoming
        val approvedLoc = approvedLocate
        approvedIncoming = null
        approvedLocate = null
        // consume() 会立即回到 Idle；批量选择/压缩包挂载尚未导航时也不能恢复旧预览。
        if (incomingTerminal != null || approved != null || approvedLoc != null) resumeAttempt.invalidate()
        when (val s = approved ?: approvedLoc ?: incomingTerminal) {
            // 反查到原文件：直接定位，不复制、不开预览。
            // 与 Ready 同样要先保护「当前预览里可能有未保存修改」——定位会切走窗格，
            // 但不离开预览页，所以只需在预览页时让用户确认。
            is IncomingState.Located -> {
                // 复核第 2 项：屏上已有编辑器时跳过「预览页确认」—— 由 EditorScreen 的
                // 「保存 / 放弃 / 取消」统一确认一次（它才是真正知道有无未保存修改的那层），
                // 否则确认完预览页又弹一次编辑器确认框（同一件事问两遍）。
                if (approvedLoc == null && stack.lastOrNull() is Screen.Preview &&
                    !container.editorLeaveGuard.isArmed
                ) {
                    pendingLocate = s
                    return@LaunchedEffect
                }
                pendingLocate = null
                // 第 4 项：清栈会销毁编辑器，先过离开确认（有未保存修改时弹「保存 / 放弃 / 取消」）
                // 复核第 3 项：消费放进「真的导航」里 —— 编辑器忙早退或用户点「取消」时
                // 这份请求保持未消费，不再点一次就被静默吃掉。
                container.editorLeaveGuard.leaveThen {
                    container.incoming.consume()
                    stack = listOf(Screen.Browser)
                    locateInBrowser(s.uri, s.name)
                }
            }
            is IncomingState.Batch -> {
                if (s.items.size == 1 && s.failed.isEmpty()) {
                    val only = s.items.first()
                    // 与 Located 同口径：预览页里可能有未保存修改，不能直接 stack = listOf(Browser)。
                    // 复核第 2 项：有编辑器时同样只让编辑器确认一次。
                    if (approved == null && stack.lastOrNull() is Screen.Preview &&
                        !container.editorLeaveGuard.isArmed
                    ) {
                        pendingLocate = IncomingState.Located(only.uri, only.name, only.mime, only.size)
                        return@LaunchedEffect
                    }
                    container.editorLeaveGuard.leaveThen {
                        container.incoming.consume()
                        stack = listOf(Screen.Browser)
                        locateInBrowser(only.uri, only.name)
                        if (!only.isCopy) {
                            container.browser.showStatus("已定位到「${only.name}」（原文件）")
                        }
                    }
                } else {
                    // 复核第 3 项：多文件由 picker 决定，消费挪到 picker 的各个出口
                    // （点选 / 关闭 / 点外部关闭），编辑器确认被取消时清单还在。
                    batchPicker = s
                }
            }
            is IncomingState.Ready -> {
                // 复核第 2 项：屏上已有编辑器时不再先弹一次「打开新收到的文件？」——
                // 统一由 EditorScreen 的「保存 / 放弃 / 取消」确认一次，避免连弹两个框。
                if (approved == null && stack.lastOrNull() is Screen.Preview &&
                    !container.editorLeaveGuard.isArmed
                ) {
                    pendingIncoming = s
                    return@LaunchedEffect
                }
                pendingIncoming = null
                // 第 4 项：下面这些分支都会把编辑器（连同未保存正文）销毁 / 覆盖，统一先过离开确认。
                // 复核第 3 项：消费放在确认通过之后 —— 编辑器忙早退或用户点「取消」时请求保留。
                container.editorLeaveGuard.leaveThen {
                    container.incoming.consume()
                    container.browser.showStatus("已接收「${s.name}」到缓存（编辑只改副本）")
                    val ext = s.name.substringAfterLast('.', "").lowercase()
                    val kind = com.u707t.panelfm.core.common.MimeTypes.kindOf(ext)
                    when {
                        // EPUB 本质是 zip，但用户「打开」它通常是想读，不是看包结构。
                        ext == "epub" -> push(
                            Screen.Preview(
                                com.u707t.panelfm.ui.preview.PreviewRequest(
                                    s.uri,
                                    com.u707t.panelfm.ui.preview.PreviewMode.EPUB,
                                ),
                            ),
                        )
                        // 压缩包不在 PreviewScreen 里看（那里只能提示「返回列表」）：
                        // 回到双窗格，复用 MT 的「进入压缩包」链路。
                        kind == com.u707t.panelfm.core.common.MimeTypes.Kind.ARCHIVE -> {
                            stack = listOf(Screen.Browser)
                            runCatching {
                                container.browser.openArchiveInPane(
                                    container.browser.state.value.focused,
                                    com.u707t.panelfm.core.vfs.FileMetadata(
                                        uri = s.uri,
                                        name = s.name,
                                        isDirectory = false,
                                        size = s.size,
                                        mimeType = s.mime,
                                    ),
                                )
                            }.onFailure {
                                container.browser.showStatus("打开压缩包失败：${it.message ?: "未知错误"}")
                            }
                        }
                        else -> push(
                            Screen.Preview(
                                com.u707t.panelfm.ui.preview.PreviewRequest(
                                    s.uri,
                                    com.u707t.panelfm.ui.preview.PreviewMode.AUTO,
                                ),
                            ),
                        )
                    }
                }
            }
            is IncomingState.Error -> {
                container.incoming.consume()
                container.browser.showStatus(s.message)
            }
            else -> Unit
        }
    }

    pendingIncoming?.let { received ->
        AlertDialog(
            onDismissRequest = {
                pendingIncoming = null
                container.incoming.consume()
                container.browser.showStatus("新文件已保留在「接收文件」，当前文件未切换")
            },
            title = { Text("打开新收到的文件？") },
            text = { Text("当前文件可能还有未保存修改。切换到「${received.name}」会离开当前预览；请先保存需要保留的修改。也可留在当前文件，稍后从「接收文件」打开新文件。") },
            confirmButton = {
                TextButton(onClick = { approvedIncoming = received; pendingIncoming = null }) { Text("仍然切换") }
            },
            dismissButton = {
                TextButton(onClick = {
                    pendingIncoming = null
                    container.incoming.consume()
                    container.browser.showStatus("新文件已保留在「接收文件」，当前文件未切换")
                }) { Text("留在当前文件") }
            },
        )
    }

    // 预览页收到「定位到原文件」：先确认，避免把正在编辑的窗格直接切走。
    pendingLocate?.let { located ->
        AlertDialog(
            onDismissRequest = {
                pendingLocate = null
                container.incoming.consume()
                container.browser.showStatus("已保留当前文件；「${located.name}」的原位置未切换")
            },
            title = { Text("定位到收到的文件？") },
            text = { Text("「${located.name}」在设备上的真实位置已找到。定位会切换文件窗格到它所在目录；当前预览里的未保存修改请先保存。") },
            confirmButton = {
                TextButton(onClick = { approvedLocate = located; pendingLocate = null }) { Text("定位") }
            },
            dismissButton = {
                TextButton(onClick = {
                    pendingLocate = null
                    container.incoming.consume()
                    container.browser.showStatus("已保留当前文件；「${located.name}」的原位置未切换")
                }) { Text("留在当前文件") }
            },
        )
    }

    // 分享面板多文件：列出每一项，点哪项就定位/打开哪项。
    batchPicker?.let { batch ->
        AlertDialog(
            onDismissRequest = {
                batchPicker = null
                // 复核第 3 项：picker 是这批接收请求的终点，关闭时才消费（点选路径在导航回调里消费）
                container.incoming.consume()
                container.browser.showStatus("已收到 ${batch.items.size} 个文件")
            },
            title = { Text("收到 ${batch.items.size} 个文件") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    batch.items.forEach { item ->
                        Text(
                            text = "${item.name}${if (item.isCopy) "（副本）" else "（原文件）"}",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    batchPicker = null
                                    // 第 4 项：多文件分享点选会清栈（销毁编辑器），先过离开确认
                                    container.editorLeaveGuard.leaveThen {
                                        // 复核第 3 项：真的导航时才消费；编辑器确认被取消则清单保留
                                        container.incoming.consume()
                                        stack = listOf(Screen.Browser)
                                        locateInBrowser(item.uri, item.name)
                                    }
                                }
                                .padding(vertical = 10.dp),
                        )
                    }
                    if (batch.failed.isNotEmpty()) {
                        Text(
                            text = "未能接收：\n" + batch.failed.joinToString("\n"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    batchPicker = null
                    container.incoming.consume()
                }) { Text("关闭") }
            },
        )
    }

    // ---------------- 启动授权状态机：存储 → 局域网 → 通知；“稍后”只跳过本次当前步骤。
    var skippedPermissionSteps by remember { mutableStateOf(emptySet<StartupPermissionStep>()) }
    var permissionRefresh by remember { mutableStateOf(0) }
    val permissionSdk = remember(permissionRefresh) { Build.VERSION.SDK_INT }
    // 注意：这里不能写成 `permissionSdk < 30 || Environment.isExternalStorageManager()` ——
    // lint 的 NewApi 只认 `Build.VERSION.SDK_INT >= 30` 的显式守卫（局部变量不算），
    // 那样写会让 CI 的 lint 门禁直接红。抽成带版本判断的 helper，语义不变：
    // Android 11 以下是旧的两项存储权限，不需要「所有文件访问」。
    val allFilesGranted = hasAllFilesAccess()
    val legacyReadGranted = permissionSdk >= 30 || context.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) ==
        android.content.pm.PackageManager.PERMISSION_GRANTED
    val legacyWriteGranted = permissionSdk >= 30 || context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
        android.content.pm.PackageManager.PERMISSION_GRANTED
    val localNetworkGranted = LocalNetwork.isGranted(context)
    val notificationsGranted = permissionSdk < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
        android.content.pm.PackageManager.PERMISSION_GRANTED
    val permissionStep = startupPermissionSteps(
        permissionSdk,
        allFilesGranted,
        legacyReadGranted,
        legacyWriteGranted,
        localNetworkGranted,
        notificationsGranted,
    ).firstOrNull { it !in skippedPermissionSteps } ?: StartupPermissionStep.DONE

    fun skipPermission(step: StartupPermissionStep) {
        skippedPermissionSteps = skippedPermissionSteps + step
        permissionRefresh++
    }

    val storageLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        permissionRefresh++
        if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
            skipPermission(StartupPermissionStep.STORAGE)
        }
    }
    val legacyStorageLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        permissionRefresh++
        if (grants[Manifest.permission.READ_EXTERNAL_STORAGE] != true ||
            (Build.VERSION.SDK_INT <= 29 && grants[Manifest.permission.WRITE_EXTERNAL_STORAGE] != true)
        ) skipPermission(StartupPermissionStep.LEGACY_STORAGE)
    }
    val localNetLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permissionRefresh++
        if (!granted) skipPermission(StartupPermissionStep.LOCAL_NETWORK)
    }
    val notificationLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permissionRefresh++
        if (!granted) skipPermission(StartupPermissionStep.NOTIFICATIONS)
    }

    /**
     * 恢复「上次打开着的文件」。
     *
     * 场景：看视频时被系统杀掉 / 直接退出 App —— 重新打开应当回到那个文件。
     * 判定：记录还在（用户没主动从预览返回）+ 24 小时内 + 此后未崩溃 + 文件仍可访问。
     */
    var resumeChecked by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (resumeChecked) return@LaunchedEffect
        resumeChecked = true
        // 本次是「用其他应用打开」：让 incoming 流程接管，不要再恢复上次预览。
        // 用 Activity 传入的稳定标志，而不是只看 incoming 状态 —— 小文件可能在首帧前
        // 就已经 Ready 并被消费成 Idle，只看状态会漏判、叠出两个 Preview 页面。
        if (suppressAutoResume || container.incoming.state.value !is IncomingState.Idle) {
            return@LaunchedEffect
        }
        fun canResume() = resumeAttempt.isCurrent(
            stack,
            hasExplicitRequest = container.incoming.state.value !is IncomingState.Idle ||
                container.pendingOpenTasks.value || container.browser.state.value.let {
                    it.left.hasNavigated || it.right.hasNavigated
                },
        )
        if (!canResume()) return@LaunchedEffect
        val last = runCatching { container.prefs.lastOpenedPreview() }.getOrNull() ?: return@LaunchedEffect
        if (System.currentTimeMillis() - last.at > 24L * 3600 * 1000) return@LaunchedEffect
        // 上次打开停在「加载中」没走完（ANR / OOM / 卡死被系统杀掉不会留下崩溃日志）：
        // 这次不要自动恢复同一个文件，否则就是「一启动就卡死 → 再启动」的循环。
        val lease = runCatching { container.prefs.previewOpenLease() }.getOrNull()
        if (previewLeaseBlocksResume(lease)) {
            runCatching { container.prefs.clearLastOpenedPreview(last.uri, expectedAt = last.at) }
            // 清的是读到的那条租约：此次启动还没有新的打开动作，不会误删别的记录
            runCatching { container.prefs.clearPreviewOpenLease(lease) }
            if (canResume()) {
                container.browser.showStatus("上次打开的文件未完成加载，已跳过自动恢复")
            }
            return@LaunchedEffect
        }
        val crashed = kotlinx.coroutines.withContext(container.dispatchers.io) {
            previewCrashedSince(last.at, com.u707t.panelfm.core.common.CrashLog.list())
        }
        if (!canResume()) return@LaunchedEffect
        if (crashed) {
            // 兼容旧版本已留下的 uncaught 日志；不依赖升级之后才会写入的新标记。
            // 只清这次读取的预览记录，保留崩溃日志和正常被系统回收后的恢复行为。
            runCatching { container.prefs.clearLastOpenedPreview(last.uri, expectedAt = last.at) }
            return@LaunchedEffect
        }
        val target = runCatching { VfsUri.parseStored(last.uri) }.getOrNull() ?: return@LaunchedEffect
        val info = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                val vfs = container.resolveSession(target) ?: return@runCatching null
                vfs.stat(target)
            }.getOrNull()
        }
        if (info == null || info.isDirectory || !canResume()) return@LaunchedEffect
        // 大文本不自动恢复：启动首屏整篇装进编辑器 = 把上次的卡顿/内存峰值重演一遍。
        // 只认「编辑文本」或 AUTO 下的文本类型；用户显式选了别的查看器时按原样恢复。
        val kind = MimeTypes.kindOf(info.extension)
        val autoText = kind == MimeTypes.Kind.TEXT || kind == MimeTypes.Kind.CODE ||
            kind == MimeTypes.Kind.OTHER
        val textLike = last.mode == "EDITOR" || (last.mode == "AUTO" && autoText)
        if (resumeTextTooHeavy(textLike, info.size)) {
            runCatching { container.prefs.clearLastOpenedPreview(last.uri, expectedAt = last.at) }
            container.browser.showStatus("上次打开的文本较大（${Fmt.size(info.size)}），已跳过自动恢复")
            return@LaunchedEffect
        }
        val mode = runCatching { com.u707t.panelfm.ui.preview.PreviewMode.valueOf(last.mode) }
            .getOrDefault(com.u707t.panelfm.ui.preview.PreviewMode.AUTO)
        push(Screen.Preview(com.u707t.panelfm.ui.preview.PreviewRequest(target, mode)))
    }

    when (permissionStep) {
        StartupPermissionStep.STORAGE, StartupPermissionStep.LEGACY_STORAGE -> AlertDialog(
            onDismissRequest = { skipPermission(permissionStep) },
            title = { Text(if (permissionSdk >= 30) "需要「所有文件访问」权限" else "需要存储读写权限") },
            text = { Text("授权后可浏览和管理共享存储。未授权时只能使用应用私有目录；可稍后从系统应用权限设置授予。") },
            confirmButton = {
                TextButton(onClick = {
                    runCatching {
                        if (permissionSdk >= 30) {
                            storageLauncher.launch(
                                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                                    .setData("package:${context.packageName}".toUri()),
                            )
                        } else {
                            legacyStorageLauncher.launch(arrayOf(
                                Manifest.permission.READ_EXTERNAL_STORAGE,
                                Manifest.permission.WRITE_EXTERNAL_STORAGE,
                            ))
                        }
                    }.onFailure { skipPermission(permissionStep) }
                }) { Text("去授权") }
            },
            dismissButton = { TextButton(onClick = { skipPermission(permissionStep) }) { Text("稍后") } },
        )
        StartupPermissionStep.LOCAL_NETWORK -> AlertDialog(
            onDismissRequest = { skipPermission(permissionStep) },
            title = { Text("需要「局域网访问」权限") },
            text = { Text("连接 NAS / SMB / SFTP 等局域网设备需要该权限。") },
            confirmButton = {
                TextButton(onClick = {
                    runCatching { localNetLauncher.launch(LocalNetwork.PERMISSION) }
                        .onFailure { skipPermission(permissionStep) }
                }) { Text("去授权") }
            },
            dismissButton = { TextButton(onClick = { skipPermission(permissionStep) }) { Text("稍后") } },
        )
        StartupPermissionStep.NOTIFICATIONS -> AlertDialog(
            onDismissRequest = { skipPermission(permissionStep) },
            title = { Text("允许发送通知？") },
            text = { Text("用于显示后台传输进度与完成提醒。未允许通知也可在应用内查看任务。") },
            confirmButton = {
                TextButton(onClick = {
                    runCatching { notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
                        .onFailure { skipPermission(permissionStep) }
                }) { Text("允许") }
            },
            dismissButton = { TextButton(onClick = { skipPermission(permissionStep) }) { Text("稍后") } },
        )
        StartupPermissionStep.DONE -> Unit
    }

    // 外部文件复制进度：模态显示，避免用户连点 / 不知道大文件为什么没反应。
    (incoming as? IncomingState.Copying)?.let { copying ->
        AlertDialog(
            onDismissRequest = { container.incoming.cancel() },
            title = { Text("正在接收文件") },
            text = {
                Column {
                    Text(
                        copying.name,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (copying.total > 0) {
                        LinearProgressIndicator(
                            progress = { (copying.copied.toFloat() / copying.total).coerceIn(0f, 1f) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 12.dp),
                        )
                        Text(
                            "${Fmt.size(copying.copied)} / ${Fmt.size(copying.total)}",
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 12.dp),
                        )
                        Text(
                            "已接收 ${Fmt.size(copying.copied)}",
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                    Text(
                        "文件会先复制到应用缓存；编辑只改副本，不回写来源。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 10.dp),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { container.incoming.cancel() }) { Text("取消") }
            },
        )
    }

    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        // 注意：安全区内缩由各屏幕自己处理（core.ui.safeAreaPadding）——
        // 播放器需要真正的整屏（黑色铺满），若在这里统一内缩会把播放器包进「白框」。
        when (val current = stack.last()) {
            Screen.Browser -> DualPaneScreen(
                container = container,
                onOpenHome = { push(Screen.Home) },
                onOpenTasks = { push(Screen.Tasks) },
                onOpenSettings = { push(Screen.Settings) },
                onOpenBookmarks = { push(Screen.Bookmarks) },
                onOpenLanScan = { push(Screen.LanScan) },
                onOpenNetToolbox = { push(Screen.NetToolbox) },
                onOpenTextToolbox = { push(Screen.TextToolbox) },
                onOpenTrash = { push(Screen.Trash) },
                onOpenApps = { push(Screen.Apps) },
                onOpenRemote = { push(Screen.Remote) },
                onAddConnection = { type -> push(Screen.ConnectionEdit(null, initialType = type)) },
                onEditConnection = { id -> push(Screen.ConnectionEdit(id)) },
                onOpenPreview = { uri ->
                    push(Screen.Preview(com.u707t.panelfm.ui.preview.PreviewRequest(uri)))
                },
                onOpenEditor = { uri ->
                    push(
                        Screen.Preview(
                            com.u707t.panelfm.ui.preview.PreviewRequest(
                                uri,
                                com.u707t.panelfm.ui.preview.PreviewMode.EDITOR,
                            )
                        )
                    )
                },
                onOpenDiff = { l, r -> push(Screen.TextDiff(l, r)) },
            )

            Screen.Home -> HomeScreen(
                container = container,
                onOpenBrowser = pop,
                onOpenTasks = { push(Screen.Tasks) },
                onOpenSettings = { push(Screen.Settings) },
                onOpenBookmarks = { push(Screen.Bookmarks) },
                onScanLan = { push(Screen.LanScan) },
                onOpenNetToolbox = { push(Screen.NetToolbox) },
                onOpenTextToolbox = { push(Screen.TextToolbox) },
                onAddConnection = { push(Screen.ConnectionEdit(null)) },
                onEditConnection = { id -> push(Screen.ConnectionEdit(id)) },
                onOpenTrash = { push(Screen.Trash) },
                onOpenApps = { push(Screen.Apps) },
                onOpenRemote = { push(Screen.Remote) },
                onOpenEditor = { push(Screen.Browser) },
            )

            Screen.Tasks -> TasksScreen(
                container = container,
                onBack = pop,
                // v2.7.0：任务页 →「断点续传」（同一个「传输」语义下，不必回设置里找）
                onOpenResume = { push(Screen.Resume) },
            )
            Screen.Resume -> com.u707t.panelfm.ui.tasks.ResumeScreen(container = container, onBack = pop)
            Screen.Settings -> SettingsScreen(
                container = container,
                onBack = pop,
                onOpenResume = { push(Screen.Resume) },
            )
            Screen.Bookmarks -> BookmarksScreen(
                container = container,
                onBack = pop,
                onOpen = { stack = listOf(Screen.Browser) },
            )
            Screen.Trash -> TrashScreen(container = container, onBack = pop)
            Screen.Apps -> AppsScreen(
                container = container,
                onBack = pop,
                // 「提取安装包 → 定位」必须落到浏览器（本页也可能从主页/侧栏进来）
                onLocate = { stack = listOf(Screen.Browser) },
            )
            Screen.Remote -> RemoteScreen(container = container, onBack = pop)
            Screen.NetToolbox -> NetToolboxScreen(container = container, onBack = pop)
            Screen.TextToolbox -> TextToolboxScreen(container = container, onBack = pop)
            Screen.LanScan -> LanScanScreen(
                container = container,
                onBack = pop,
                onPick = { host, port ->
                    // 按扫描端口预选协议：扫 445/21 不再默认打开 SFTP 表单（用户进入后可改）
                    stack = stack.dropLast(1) +
                        Screen.ConnectionEdit(null, host, port, initialType = connectionTypeForScanPort(port))
                },
            )
            is Screen.ConnectionEdit -> ConnectionEditScreen(
                container = container,
                connectionId = current.connectionId,
                onBack = pop,
                prefillHost = current.prefillHost,
                prefillPort = current.prefillPort,
                initialType = current.initialType,
            )
            is Screen.Preview -> PreviewScreen(
                container = container,
                request = current.request,
                onBack = pop,
            )
            is Screen.TextDiff -> TextDiffScreen(
                container = container,
                left = current.left,
                right = current.right,
                onBack = pop,
            )
        }

        // ---------------- 全局状态提示（所有页面共用）
        //
        // 为什么搬到这里：旧实现把 Snackbar 放在 BrowserDialogHost 里 —— 那个宿主只在
        // 「双列浏览页」组合时才存在。于是在回收站还原 / 删除、文本对比、编辑器保存、
        // 局域网扫描、设置页里 showStatus(...) 的结果**用户完全看不到**（消息进了队列，
        // 下一次回浏览页才弹出来，早已对不上刚才的操作）。而且浏览页一旦被移出组合，
        // 队列里的消息没有任何人消费，会一直堆着。
        StatusHost(container)
    }
}

/**
 * 全局状态提示宿主（审计 U9 队列语义保留）：一条条显示、错误类停更久、可手动「知道了」。
 *
 * 位置：栈最外层，覆盖所有页面；底距 = 底栏高度 + 手势安全区，不再写死 66dp
 * （全面屏手势条会压住 Snackbar 的下半截）。
 *
 * 计时用 [com.u707t.panelfm.ui.browser.StatusMessage.id] 而不是文案：两条一模一样的消息（例如连点两次复制）
 * 文案没变，按文案当 key 时第二条不会重新计时 → 永远停在屏幕上。
 */
@Composable
private fun BoxScope.StatusHost(container: AppContainer) {
    val controller = container.browser
    val queue by controller.statusQueue.collectAsState()
    val message = queue.firstOrNull() ?: return
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        Snackbar(
            modifier = Modifier
                .padding(bottom = MtSpec.BottomBarHeight)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))
                .padding(horizontal = 12.dp),
            action = {
                TextButton(onClick = { controller.consumeStatus(message.id) }) { Text("知道了") }
            },
        ) { Text(message.text) }
        LaunchedEffect(message.id) {
            kotlinx.coroutines.delay(controller.statusDurationMs(message.text))
            controller.consumeStatus(message.id)
        }
    }
}

/**
 * 「所有文件访问」权限是否已授予（Android 11+ 才有这个概念）。
 *
 * 用显式的 Build.VERSION.SDK_INT 守卫而不是调用方传进来的 SDK 值：lint 的 NewApi
 * 只认这种写法，换成局部变量会让 CI 的 lint 门禁把整次构建判红（见本文调用处的注释）。
 */
private fun hasAllFilesAccess(): Boolean =
    if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager() else true
