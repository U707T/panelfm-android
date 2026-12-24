package com.u707t.panelfm.ui.settings

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.u707t.panelfm.AppContainer
import com.u707t.panelfm.BuildConfig
import com.u707t.panelfm.core.common.Fmt
import com.u707t.panelfm.core.data.ThemeMode
import com.u707t.panelfm.core.model.VerifyMode
import com.u707t.panelfm.core.ui.DividerPx
import com.u707t.panelfm.core.ui.LocalPanelDarkTheme
import com.u707t.panelfm.core.ui.MtIcon
import com.u707t.panelfm.core.ui.MtScreenTopBar
import com.u707t.panelfm.core.ui.MtVectorIcon
import com.u707t.panelfm.core.ui.ThemePreset
import com.u707t.panelfm.core.ui.safeAreaPadding
import com.u707t.panelfm.ui.browser.BrowseMode
import com.u707t.panelfm.ui.browser.MessageDialog
import kotlinx.coroutines.launch

/**
 * 设置页（Clean 版）。
 *
 * 只做三件事：
 *  1. **分组**：外观 / 浏览 / 手势 / 文件 / 媒体 / 传输 / 回收站 / 网络 / 关于；
 *  2. **值右置**：每行 = 标签 + 当前值 + ›（或开关），多选进底部 sheet；
 *  3. **零说明段**：解释文字不进主列表；User-Agent 的编辑收进对话框，主列表只留标签和当前值。
 *
 * 所有开关仍然接原来那 22 个 `prefs.set*`，一个不少。
 */
@Composable
fun SettingsScreen(container: AppContainer, onBack: () -> Unit, onOpenResume: (() -> Unit)? = null) {
    val settings by container.settings.collectAsState()
    val browserState by container.browser.state.collectAsState()
    val scope = rememberCoroutineScope()
    val dark = LocalPanelDarkTheme.current

    var sheet by remember { mutableStateOf<SettingsSheet?>(null) }
    var showAbout by remember { mutableStateOf(false) }
    var showCrashLog by remember { mutableStateOf(false) }
    // 「清空崩溃日志」是破坏性且不可撤销的动作：先二次确认，清完给一句回执
    var confirmClearCrash by remember { mutableStateOf(false) }
    var crashClearedCount by remember { mutableStateOf(-1) }
    var editUserAgent by remember { mutableStateOf(false) }

    // 写设置失败的可见出口（审计 🟡2）：`PrefsStore` 的 set* 现在返回 Boolean，失败会广播一条
    // `writeFailures`。旧行为是磁盘满时异常逃进 rememberCoroutineScope（进程退出），
    // 或开关静默弹回、用户以为已保存 —— 这里必须明确告诉用户「没写进磁盘」。
    var writeFailed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        container.prefs.writeFailures.collect { writeFailed = true }
    }

    Column(Modifier.fillMaxSize().safeAreaPadding()) {
        MtScreenTopBar(title = "设置", onBack = onBack)
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(top = 2.dp, bottom = 32.dp),
        ) {
            SettingsGroup("外观") {
                SettingsRow(
                    title = "主题",
                    value = settings.themeMode.label(),
                    onClick = { sheet = SettingsSheet.THEME_MODE },
                )
                SettingsRow(
                    title = "配色",
                    value = if (settings.dynamicColor) "动态取色"
                    else ThemePreset.byId(settings.themePreset).label,
                    onClick = { sheet = SettingsSheet.PALETTE },
                )
                SettingsRow(
                    title = "字体大小",
                    value = fontScaleLabel(settings.fontScaleLevel),
                    onClick = { sheet = SettingsSheet.FONT_SCALE },
                )
                SettingsSwitchRow(
                    title = "动态取色",
                    checked = settings.dynamicColor,
                    onCheckedChange = { on -> scope.launch { container.prefs.setDynamicColor(on) } },
                    divider = false,
                )
            }

            SettingsGroup("浏览") {
                SettingsRow(
                    title = "默认视图",
                    value = browserState.browseMode.label,
                    onClick = { sheet = SettingsSheet.BROWSE_MODE },
                )
                SettingsSwitchRow(
                    title = "显示隐藏文件",
                    subtitle = "立即生效（两个窗格同时刷新）",
                    checked = settings.showHidden,
                    onCheckedChange = { on -> scope.launch { container.prefs.setShowHidden(on) } },
                )
                SettingsSwitchRow(
                    title = "时间显示到秒",
                    subtitle = "立即生效",
                    checked = settings.showSeconds,
                    onCheckedChange = { on -> scope.launch { container.prefs.setShowSeconds(on) } },
                )
                SettingsRow(
                    title = "列表副标题",
                    value = listSubtitleLabel(settings.listDisplayMode),
                    onClick = { sheet = SettingsSheet.LIST_SUBTITLE },
                )
                // v2.7.0：标签页持久化（放在「浏览」里，而不是另起一个同名分组）
                SettingsSwitchRow(
                    title = "恢复上次的标签页",
                    subtitle = "下次启动生效",
                    checked = settings.restoreTabs,
                    onCheckedChange = { on -> scope.launch { container.prefs.setRestoreTabs(on) } },
                    divider = false,
                )
            }

            SettingsGroup("手势") {
                SettingsSwitchRow(
                    title = "点击连选",
                    checked = settings.tapRangeSelect,
                    onCheckedChange = { on -> scope.launch { container.prefs.setTapRangeSelect(on) } },
                )
                SettingsSwitchRow(
                    title = "底栏上滑书签",
                    checked = settings.bookmarkSwipe,
                    onCheckedChange = { on -> scope.launch { container.prefs.setBookmarkSwipe(on) } },
                    divider = false,
                )
            }

            SettingsGroup("文件") {
                SettingsSwitchRow(
                    title = "启动时进入首页",
                    subtitle = "下次启动生效",
                    checked = settings.startAtHome,
                    onCheckedChange = { on -> scope.launch { container.prefs.setStartAtHome(on) } },
                )
                SettingsSwitchRow(
                    title = "保留修改时间",
                    subtitle = "对之后发起的传输生效",
                    checked = settings.preserveModifiedTime,
                    onCheckedChange = { on -> scope.launch { container.prefs.setPreserveModifiedTime(on) } },
                )
                SettingsSwitchRow(
                    title = "保存时生成 .bak",
                    subtitle = "立即生效",
                    checked = settings.backupOnSave,
                    onCheckedChange = { on -> scope.launch { container.prefs.setBackupOnSave(on) } },
                )
                SettingsSwitchRow(
                    title = "外部打开时定位原文件",
                    // 说明放在副标题：用户需要知道「关掉会变成复制一份副本」
                    subtitle = "立即生效：能查到真实路径就直接定位，查不到仍会复制到「接收文件」",
                    checked = settings.locateIncomingOriginal,
                    onCheckedChange = { on ->
                        scope.launch { container.prefs.setLocateIncomingOriginal(on) }
                    },
                )
                SettingsSwitchRow(
                    title = "退出前二次确认",
                    subtitle = "立即生效",
                    checked = settings.confirmExit,
                    onCheckedChange = { on -> scope.launch { container.prefs.setConfirmExit(on) } },
                    divider = false,
                )
            }

            SettingsGroup("媒体") {
                SettingsSwitchRow(
                    title = "移动数据下加载缩略图",
                    subtitle = "立即生效",
                    checked = settings.thumbnailsOnMobile,
                    onCheckedChange = { on -> scope.launch { container.prefs.setThumbsOnMobile(on) } },
                )
                SettingsRow(
                    title = "缩略图上限",
                    subtitle = "立即生效",
                    value = if (settings.thumbnailMaxBytes <= 0L) "不限"
                    else Fmt.size(settings.thumbnailMaxBytes),
                    onClick = { sheet = SettingsSheet.THUMB_SIZE },
                )
                SettingsSwitchRow(
                    title = "自动后台播放",
                    // 文案写事实：没有 MediaSession 通知栏控制（真正的 MediaSessionService 方案未上），
                    // 进程被系统回收时播放会直接中断 —— 别让用户以为后台能一直响
                    subtitle = "仅在本应用退到后台时继续播放；没有通知栏控制，系统回收进程时会中断",
                    checked = settings.backgroundPlay,
                    onCheckedChange = { on -> scope.launch { container.prefs.setBackgroundPlay(on) } },
                    divider = false,
                )
            }

            SettingsGroup("传输") {
                SettingsSwitchRow(
                    title = "信任自签证书",
                    // 文案必须与真实行为一致：新建连接按这个值取初值并落库；
                    // 已有连接各自带着自己的 trustSelfSigned 值，不受这里影响
                    subtitle = "新建连接默认生效，已有连接按各自开关",
                    checked = settings.trustSelfSigned,
                    onCheckedChange = { on -> scope.launch { container.prefs.setTrustSelfSigned(on) } },
                )
                SettingsRow(
                    title = "传输校验",
                    subtitle = "对之后发起的传输生效；实际执行结果见任务详情 / 历史记录",
                    value = settings.verifyMode.label(),
                    onClick = { sheet = SettingsSheet.VERIFY },
                )
                SettingsRow(
                    title = "并发任务",
                    subtitle = "立即生效（排队中的任务也会按新并发数调度）",
                    value = settings.maxConcurrentTasks.toString(),
                    onClick = { sheet = SettingsSheet.CONCURRENCY },
                )
                // v2.7.0：限速（0 = 不限速）
                SettingsRow(
                    title = "限速",
                    subtitle = "对之后发起的传输生效（已在传输的任务保持原限速）",
                    value = com.u707t.panelfm.core.common.RateLimitPresets.label(settings.rateLimitBytesPerSec),
                    onClick = { sheet = SettingsSheet.RATE_LIMIT },
                )
                SettingsSwitchRow(
                    title = "仅 Wi-Fi 下传输",
                    subtitle = "移动数据下不发起传输，避免偷跑流量",
                    checked = settings.transferWifiOnly,
                    onCheckedChange = { on -> scope.launch { container.prefs.setTransferWifiOnly(on) } },
                )
                // Wave B · A5：VPN 的显式选择。只在「仅 Wi-Fi」开启时才有意义，
                // 默认开 = 与既有「VPN 视为网络可用」的行为一致。
                if (settings.transferWifiOnly) {
                    SettingsSwitchRow(
                        title = "VPN 下也允许传输",
                        subtitle = "关闭后：VPN 走移动数据（或无法判断底层网络）时拒绝传输",
                        checked = settings.transferAllowVpn,
                        onCheckedChange = {
                            on -> scope.launch { container.prefs.setTransferAllowVpn(on) }
                        },
                    )
                }
                SettingsSwitchRow(
                    title = "完成后通知",
                    subtitle = "立即生效：传完 / 失败时在通知栏留一条结果",
                    checked = settings.notifyOnTransferDone,
                    onCheckedChange = { on -> scope.launch { container.prefs.setNotifyOnTransferDone(on) } },
                )
                // v2.7.0：断点续传可见化 —— 直接给入口，不用去任务页里找
                SettingsRow(
                    title = "断点续传",
                    value = "查看",
                    onClick = { onOpenResume?.invoke() },
                    divider = false,
                )
            }

            SettingsGroup("回收站") {
                SettingsRow(
                    title = "保留天数",
                    subtitle = "下次启动时清理（启动 5 秒后在后台执行）",
                    value = if (settings.trashRetentionDays == 0) "不清理"
                    else "${settings.trashRetentionDays} 天",
                    onClick = { sheet = SettingsSheet.TRASH_DAYS },
                )
                SettingsRow(
                    title = "容量上限",
                    subtitle = "下次启动时清理（启动 5 秒后在后台执行）",
                    value = if (settings.trashMaxBytes <= 0L) "不限" else Fmt.size(settings.trashMaxBytes),
                    onClick = { sheet = SettingsSheet.TRASH_SIZE },
                    divider = false,
                )
            }

            SettingsGroup("网络") {
                SettingsRow(
                    title = "全局 User-Agent",
                    value = settings.userAgent,
                    onClick = { editUserAgent = true },
                    divider = false,
                )
            }

            SettingsGroup("关于") {
                SettingsRow(
                    title = "版本",
                    value = BuildConfig.VERSION_NAME,
                    onClick = { showAbout = true },
                )
                // 崩溃日志：release 没有 logcat，用户报「闪退」时这是唯一能拿到堆栈的入口。
                // 没有日志时显示「无」，不占额外空间，也不打扰。
                val crashCount = remember(showCrashLog, showAbout) { com.u707t.panelfm.core.common.CrashLog.list().size }
                SettingsRow(
                    title = "崩溃日志",
                    value = if (crashCount == 0) "无" else "$crashCount 条",
                    onClick = { showCrashLog = true },
                    divider = false,
                )
            }
        }
    }

    when (sheet) {
        SettingsSheet.THEME_MODE -> ChoiceSheet(
            title = "主题",
            options = listOf(
                ChoiceOption(ThemeMode.SYSTEM, "跟随系统"),
                ChoiceOption(ThemeMode.LIGHT, "浅色"),
                ChoiceOption(ThemeMode.DARK, "深色"),
            ),
            selected = settings.themeMode,
            onSelect = { mode ->
                scope.launch { container.prefs.setTheme(mode) }
                sheet = null
            },
            onDismiss = { sheet = null },
        )

        SettingsSheet.PALETTE -> PaletteSheet(
            selectedId = settings.themePreset,
            dynamic = settings.dynamicColor,
            dark = dark,
            onSelect = { preset ->
                scope.launch {
                    container.prefs.setDynamicColor(false)
                    container.prefs.setThemePreset(preset.id)
                }
                sheet = null
            },
            onDismiss = { sheet = null },
        )

        SettingsSheet.FONT_SCALE -> ChoiceSheet(
            title = "字体大小",
            options = listOf(
                ChoiceOption(0, "紧凑"),
                ChoiceOption(1, "适中"),
                ChoiceOption(2, "标准"),
            ),
            selected = settings.fontScaleLevel,
            onSelect = { level ->
                scope.launch { container.prefs.setFontScaleLevel(level) }
                sheet = null
            },
            onDismiss = { sheet = null },
        )

        SettingsSheet.BROWSE_MODE -> ChoiceSheet(
            title = "默认视图",
            options = BrowseMode.entries.map { ChoiceOption(it, it.label) },
            selected = browserState.browseMode,
            onSelect = { mode ->
                container.browser.setBrowseMode(mode)
                sheet = null
            },
            onDismiss = { sheet = null },
        )

        SettingsSheet.LIST_SUBTITLE -> ChoiceSheet(
            title = "列表副标题",
            options = listOf(
                ChoiceOption(0, "时间"),
                ChoiceOption(1, "权限"),
            ),
            selected = settings.listDisplayMode,
            onSelect = { mode ->
                scope.launch { container.prefs.setListDisplayMode(mode) }
                sheet = null
            },
            onDismiss = { sheet = null },
        )

        SettingsSheet.THUMB_SIZE -> ChoiceSheet(
            title = "缩略图上限",
            options = listOf(
                ChoiceOption(1L shl 20, "1 MB"),
                ChoiceOption(3L shl 20, "3 MB"),
                ChoiceOption(10L shl 20, "10 MB"),
                ChoiceOption(0L, "不限"),
            ),
            selected = settings.thumbnailMaxBytes,
            onSelect = { bytes ->
                scope.launch { container.prefs.setThumbnailMaxBytes(bytes) }
                sheet = null
            },
            onDismiss = { sheet = null },
        )

        SettingsSheet.VERIFY -> ChoiceSheet(
            title = "传输校验",
            options = listOf(
                ChoiceOption(VerifyMode.NONE, "不校验"),
                ChoiceOption(VerifyMode.SIZE, "仅大小"),
                ChoiceOption(VerifyMode.HASH, "SHA-256"),
            ),
            selected = settings.verifyMode,
            onSelect = { mode ->
                scope.launch { container.prefs.setVerifyMode(mode) }
                sheet = null
            },
            onDismiss = { sheet = null },
        )

        SettingsSheet.CONCURRENCY -> ChoiceSheet(
            title = "并发任务",
            options = (1..4).map { ChoiceOption(it, it.toString()) },
            selected = settings.maxConcurrentTasks,
            onSelect = { n ->
                scope.launch {
                    // 第 3 项：写盘失败时不能把引擎也改掉（下次启动又弹回旧值，
                    // 用户会以为设置生效了）。只按成功值更新；失败由 writeFailures 弹「设置未保存」。
                    if (container.prefs.setMaxConcurrent(n)) container.engine.updateConcurrency(n)
                }
                sheet = null
            },
            onDismiss = { sheet = null },
        )

        SettingsSheet.TRASH_DAYS -> ChoiceSheet(
            title = "回收站保留",
            options = listOf(
                ChoiceOption(0, "不清理"),
                ChoiceOption(7, "7 天"),
                ChoiceOption(30, "30 天"),
                ChoiceOption(90, "90 天"),
            ),
            selected = settings.trashRetentionDays,
            onSelect = { days ->
                scope.launch { container.prefs.setTrashRetentionDays(days) }
                sheet = null
            },
            onDismiss = { sheet = null },
        )

        SettingsSheet.TRASH_SIZE -> ChoiceSheet(
            title = "回收站容量",
            options = listOf(
                ChoiceOption(0L, "不限"),
                ChoiceOption(512L shl 20, "512 MB"),
                ChoiceOption(1024L shl 20, "1 GB"),
                ChoiceOption(4096L shl 20, "4 GB"),
            ),
            selected = settings.trashMaxBytes,
            onSelect = { bytes ->
                scope.launch { container.prefs.setTrashMaxBytes(bytes) }
                sheet = null
            },
            onDismiss = { sheet = null },
        )

        // v2.7.0：限速档位（只给几档，避免填成 1 B/s 把自己锁死）
        SettingsSheet.RATE_LIMIT -> ChoiceSheet(
            title = "传输限速",
            options = com.u707t.panelfm.core.common.RateLimitPresets.all.map {
                ChoiceOption(it, com.u707t.panelfm.core.common.RateLimitPresets.label(it))
            },
            selected = settings.rateLimitBytesPerSec,
            onSelect = { bytes ->
                scope.launch {
                    // 运行中的任务不受影响（它们已经拿到 request 里的旧值），
                    // 新入队的任务立刻生效 —— 引擎侧在 enqueue 时补。
                    // 第 3 项：同上，写盘失败不改引擎（否则本次「生效」、重启就回旧值）。
                    if (container.prefs.setRateLimitBytesPerSec(bytes)) {
                        container.engine.rateLimitBytesPerSec = bytes
                    }
                }
                sheet = null
            },
            onDismiss = { sheet = null },
        )

        null -> Unit
    }

    if (writeFailed) {
        MessageDialog(
            title = "设置未保存",
            message = "设置未保存：存储不可写（可能磁盘已满或数据目录不可用）。\n" +
                "这次改动没有写进磁盘，开关会停在原来的状态。释放空间后重试即可。",
            onDismiss = { writeFailed = false },
        )
    }

    if (showCrashLog) {
        // 只读展示最新一条 + 「复制 / 清空」：用户把内容贴回来我们才有得查。
        val files = remember(showCrashLog) { com.u707t.panelfm.core.common.CrashLog.list() }
        val text = remember(showCrashLog) {
            val latest = files.firstOrNull()
            if (latest == null) "暂无崩溃记录" else com.u707t.panelfm.core.common.CrashLog.read(latest)
        }
        MessageDialog(
            title = if (files.isEmpty()) "崩溃日志" else "崩溃日志（最新 ${files.size} 条中的 1 条）",
            message = text,
            extraAction = if (files.isEmpty()) null else (
                "清空全部" to {
                    // 不再一键清空：日志是 release 下唯一的闪退取证手段，误触就找不回来了
                    confirmClearCrash = true
                }
            ),
            onDismiss = { showCrashLog = false },
        )
    }

    // 「清空全部」的二次确认（清完给回执，不再静默关窗）
    if (confirmClearCrash) {
        AlertDialog(
            onDismissRequest = { confirmClearCrash = false },
            title = { Text("清空崩溃日志？") },
            text = {
                Text(
                    "将删除全部崩溃日志，无法恢复。\n" +
                        "崩溃日志是排查闪退的唯一线索——需要留档请先返回上一框点「复制」。",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val cleared = com.u707t.panelfm.core.common.CrashLog.list().size
                    com.u707t.panelfm.core.common.CrashLog.clear()
                    confirmClearCrash = false
                    showCrashLog = false
                    crashClearedCount = cleared
                }) { Text("清空") }
            },
            dismissButton = { TextButton(onClick = { confirmClearCrash = false }) { Text("取消") } },
        )
    }

    if (crashClearedCount >= 0) {
        MessageDialog(
            title = "已清空崩溃日志",
            message = if (crashClearedCount == 0) {
                "没有可清空的记录。"
            } else {
                "已清空 $crashClearedCount 条崩溃日志。之后再出现闪退会重新记录。"
            },
            onDismiss = { crashClearedCount = -1 },
        )
    }

    if (showAbout) {
        AlertDialog(
            onDismissRequest = { showAbout = false },
            title = { Text("关于 PanelFM") },
            text = {
                Text(
                    "版本 ${BuildConfig.VERSION_NAME}\n" +
                        "本地 / SFTP / FTP · FTPS / WebDAV / SMB / S3 / 压缩包\n" +
                        "预览：图片 · 音视频 · PDF · Office · EPUB · SQLite · APK · 文本",
                )
            },
            confirmButton = {
                TextButton(onClick = { showAbout = false }) { Text("关闭") }
            },
        )
    }

    if (editUserAgent) {
        var text by remember(settings.userAgent) { mutableStateOf(settings.userAgent) }
        val uaFocus = remember { FocusRequester() }
        val keyboard = LocalSoftwareKeyboardController.current
        LaunchedEffect(Unit) {
            kotlinx.coroutines.delay(60)
            runCatching { uaFocus.requestFocus() }
            keyboard?.show()
        }
        AlertDialog(
            onDismissRequest = { editUserAgent = false },
            title = { Text("User-Agent") },
            text = {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    singleLine = true,
                    placeholder = { Text("留空恢复默认") },
                    modifier = Modifier.fillMaxWidth().focusRequester(uaFocus),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val ua = text.trim().ifBlank { "PanelFM/${BuildConfig.VERSION_NAME} (Android)" }
                    scope.launch { container.prefs.setUserAgent(ua) }
                    editUserAgent = false
                }) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { editUserAgent = false }) { Text("取消") }
            },
        )
    }
}

// ----------------------------------------------------------------------------- 组件

private enum class SettingsSheet {
    THEME_MODE, PALETTE, FONT_SCALE, BROWSE_MODE, LIST_SUBTITLE,
    THUMB_SIZE, VERIFY, CONCURRENCY, TRASH_DAYS, TRASH_SIZE,
    /** v2.7.0：传输限速档位 */
    RATE_LIMIT,
}

private data class ChoiceOption<T>(val value: T, val label: String)

@Composable
private fun SettingsGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Text(
            title,
            style = MaterialTheme.typography.labelMedium.copy(fontSize = 11.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 22.dp, bottom = 2.dp),
        )
        content()
    }
}

@Composable
private fun SettingsRow(
    title: String,
    value: String? = null,
    onClick: (() -> Unit)? = null,
    divider: Boolean = true,
    /** 可选说明行（v2.8.0 Wave B · B5「设置生效时机」标注）。 */
    subtitle: String? = null,
) {
    Column {
        Row(
            Modifier
                .fillMaxWidth()
                .then(
                    if (onClick != null) {
                        Modifier.clickable(role = Role.Button, onClick = onClick)
                    } else Modifier
                )
                .heightIn(min = 48.dp)
                .padding(vertical = if (subtitle == null) 0.dp else 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    title,
                    style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp),
                )
                if (subtitle != null) {
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp, lineHeight = 14.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (value != null) {
                Text(
                    value,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 160.dp).padding(start = 12.dp),
                )
            }
            if (onClick != null) {
                MtVectorIcon(
                    icon = MtIcon.CHEVRON_R,
                    size = 16.dp,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                    modifier = Modifier.padding(start = 6.dp),
                )
            }
        }
        if (divider) DividerPx(color = MaterialTheme.colorScheme.outlineVariant)
    }
}

@Composable
private fun SettingsSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    divider: Boolean = true,
    /** 可选说明行（放不下时优先省略的是说明，不是标题）。 */
    subtitle: String? = null,
) {
    Column {
        Row(
            Modifier
                .fillMaxWidth()
                // 整行是一个 Switch 语义节点；Switch 自己不接点击，避免 TalkBack 出现两个开关
                .toggleable(value = checked, role = Role.Switch, onValueChange = onCheckedChange)
                .heightIn(min = 48.dp)
                .padding(vertical = if (subtitle == null) 0.dp else 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    title,
                    style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp),
                )
                if (subtitle != null) {
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp, lineHeight = 14.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Switch(checked = checked, onCheckedChange = null)
        }
        if (divider) DividerPx(color = MaterialTheme.colorScheme.outlineVariant)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun <T> ChoiceSheet(
    title: String,
    options: List<ChoiceOption<T>>,
    selected: T,
    onSelect: (T) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val sheetScope = rememberCoroutineScope()
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 8.dp),
        ) {
            SheetTitle(title)
            options.forEach { option ->
                val isSelected = option.value == selected
                Row(
                    Modifier
                        .fillMaxWidth()
                        .selectable(
                            selected = isSelected,
                            role = Role.RadioButton,
                            onClick = {
                                // 先播完收起动画，再让父层把 sheet 置空；否则会「啪」地消失
                                sheetScope.launch {
                                    sheetState.hide()
                                    onSelect(option.value)
                                }
                            },
                        )
                        .heightIn(min = 52.dp)
                        .padding(horizontal = 20.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        option.label,
                        style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp),
                        modifier = Modifier.weight(1f),
                    )
                    if (isSelected) {
                        MtVectorIcon(
                            icon = MtIcon.CHECK,
                            size = 18.dp,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PaletteSheet(
    selectedId: String,
    dynamic: Boolean,
    dark: Boolean,
    onSelect: (ThemePreset) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val sheetScope = rememberCoroutineScope()
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 8.dp),
        ) {
            SheetTitle("配色")
            ThemePreset.entries.forEach { preset ->
                val isSelected = !dynamic && preset.id == selectedId
                val scheme = preset.scheme(dark)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .selectable(
                            selected = isSelected,
                            role = Role.RadioButton,
                            onClick = {
                                sheetScope.launch {
                                    sheetState.hide()
                                    onSelect(preset)
                                }
                            },
                        )
                        .heightIn(min = 56.dp)
                        .padding(horizontal = 20.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Swatch(scheme.surface, scheme.outlineVariant)
                        Swatch(scheme.primary, scheme.primary)
                        // 顶栏色卡：Linear 浅色是白顶栏，边框必须用 outlineVariant，否则白底上看不见
                        Swatch(preset.topBar(dark), scheme.outlineVariant)
                    }
                    Text(
                        preset.label,
                        style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp),
                        modifier = Modifier.weight(1f).padding(start = 14.dp),
                    )
                    if (isSelected) {
                        MtVectorIcon(
                            icon = MtIcon.CHECK,
                            size = 18.dp,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SheetTitle(title: String) {
    Text(
        title,
        style = MaterialTheme.typography.titleMedium.copy(fontSize = 15.sp),
        modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 2.dp, bottom = 10.dp),
    )
}

@Composable
private fun Swatch(color: Color, borderColor: Color) {
    Canvas(Modifier.size(16.dp)) {
        drawCircle(color, radius = size.minDimension / 2f)
        drawCircle(
            color = borderColor,
            radius = size.minDimension / 2f - 0.5f,
            style = Stroke(width = 1f),
        )
    }
}

// ----------------------------------------------------------------------------- 文案

private fun ThemeMode.label(): String = when (this) {
    ThemeMode.SYSTEM -> "跟随系统"
    ThemeMode.LIGHT -> "浅色"
    ThemeMode.DARK -> "深色"
}

private fun fontScaleLabel(level: Int): String = when (level) {
    0 -> "紧凑"
    2 -> "标准"
    else -> "适中"
}

private fun listSubtitleLabel(mode: Int): String =
    if (mode == 1) "权限" else "时间"

private fun VerifyMode.label(): String = when (this) {
    VerifyMode.NONE -> "不校验"
    VerifyMode.SIZE -> "仅大小"
    VerifyMode.HASH -> "SHA-256"
}
