package com.u707t.panelfm.ui.home

import androidx.core.net.toUri
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.u707t.panelfm.core.ui.MtIcon
import com.u707t.panelfm.core.ui.MtIconButton
import com.u707t.panelfm.core.ui.MtSpec
import com.u707t.panelfm.core.ui.MtVectorIcon
import androidx.compose.ui.graphics.Color
import com.u707t.panelfm.core.ui.safeAreaPadding
import com.u707t.panelfm.AppContainer
import com.u707t.panelfm.LocalNetwork
import com.u707t.panelfm.core.common.Fmt
import com.u707t.panelfm.core.data.ThemeMode
import com.u707t.panelfm.core.data.next
import com.u707t.panelfm.core.model.ConnectionConfig
import com.u707t.panelfm.core.transfer.isActive
import com.u707t.panelfm.core.ui.IconTextButton
import com.u707t.panelfm.core.ui.MtFolderGlyph
import com.u707t.panelfm.core.ui.MtListRow
import com.u707t.panelfm.core.ui.SectionHeader
import com.u707t.panelfm.core.ui.UsageBar
import com.u707t.panelfm.core.vfs.SpaceInfo
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.core.vfs.local.LocalVolumes
import com.u707t.panelfm.ui.browser.MessageDialog
import com.u707t.panelfm.ui.connections.connectionLabel
import com.u707t.panelfm.ui.connections.deleteConnectionGuarded
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.u707t.panelfm.ui.browser.open
import com.u707t.panelfm.core.ui.ClaudeDropdownMenu
import com.u707t.panelfm.core.ui.ClaudeMenuItem

/**
 * 主页（对齐 MT 管理器）：
 * 标题栏（图标 + 名称 + 副标题 + 主题切换 + ⋮） / 本地（带占用条） / 网络 / 工具，分组可折叠。
 */
@Composable
fun HomeScreen(
    container: AppContainer,
    onOpenBrowser: () -> Unit,
    onOpenTasks: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenBookmarks: () -> Unit,
    onScanLan: () -> Unit,
    /** 网络工具箱（Ping / DNS / HTTP；端口已并入局域网扫描，v2.1.2） */
    onOpenNetToolbox: () -> Unit,
    /** 字符串工具箱（编码 / 摘要 / 文本 / 进制，v2.0.12） */
    onOpenTextToolbox: () -> Unit,
    onOpenTrash: () -> Unit,
    onOpenApps: () -> Unit,
    onOpenRemote: () -> Unit,
    onOpenEditor: () -> Unit,
    onAddConnection: () -> Unit,
    onEditConnection: (Long) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val connections by container.connections.collectAsState()
    val settings by container.settings.collectAsState()
    val browserState by container.browser.state.collectAsState()
    // 观察 taskEvents（任务状态变化也会刷新），仅用于统计「进行中」数量
    val tasks by container.engine.snapshots.collectAsState(initial = emptyList())

    var connecting by remember { mutableStateOf<Long?>(null) }
    var menuFor by remember { mutableStateOf<ConnectionConfig?>(null) }
    // MT 0x7f1106fa「再按一次断开连接」的 2 秒窗口
    var disconnectArmed by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(disconnectArmed) {
        if (disconnectArmed != null) {
            kotlinx.coroutines.delay(com.u707t.panelfm.core.ui.MtGesture.PressAgainMs)
            disconnectArmed = null
        }
    }
    var deleteTarget by remember { mutableStateOf<ConnectionConfig?>(null) }
    var showTopMenu by remember { mutableStateOf(false) }
    // 「关于」改弹对话框（旧实现把版本+功能描述塞进 4 秒 snackbar，读不完就消失）
    var showAbout by remember { mutableStateOf(false) }

    fun legacyStorageGranted(): Boolean {
        if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager()
        val read = androidx.core.content.ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        val write = Build.VERSION.SDK_INT > 29 ||
            androidx.core.content.ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        return read && write
    }
    var storageGranted by remember { mutableStateOf(legacyStorageGranted()) }
    val requestLegacyStorage = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { storageGranted = legacyStorageGranted() }
    val requestStorage = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        storageGranted = legacyStorageGranted()
    }
    var localNetGranted by remember { mutableStateOf(LocalNetwork.isGranted(context)) }
    val requestLocalNet = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        localNetGranted = it
    }
    LaunchedEffect(Unit) { storageGranted = legacyStorageGranted() }

    var expandLocal by remember { mutableStateOf(true) }
    var expandNet by remember { mutableStateOf(true) }
    var expandTools by remember { mutableStateOf(true) }
    var spaces by remember { mutableStateOf<Map<String, SpaceInfo>>(emptyMap()) }

    val volumes = remember { LocalVolumes.volumes(context) }

    LaunchedEffect(Unit) {
        container.reloadConnections()
    }
    LaunchedEffect(volumes) {
        val map = mutableMapOf<String, SpaceInfo>()
        volumes.forEach { volume ->
            runCatching { container.localVfs.space(LocalVolumes.uri(volume, "/")) }
                .getOrNull()?.let { map[volume.authority] = it }
        }
        spaces = map
    }

    fun openVolume(authority: String, label: String, path: String = "/") {
        container.browser.open(
            browserState.focused,
            VfsUri.of("local", authority, path),
            connectionId = null,
            label = label,
        )
        onOpenBrowser()
    }

    Scaffold(
        floatingActionButton = {
            FloatingActionButton(
                onClick = onAddConnection,
                containerColor = MtSpec.FabRed,
                contentColor = Color.White,
            ) {
                MtVectorIcon(icon = MtIcon.PLUS, size = MtSpec.FabIcon, tint = Color.White)
            }
        },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .safeAreaPadding()
                .padding(padding)
                .verticalScroll(rememberScrollState()),
        ) {
            // ---------------- 标题栏
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 18.dp, end = 8.dp, top = 16.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .size(42.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center,
                ) {
                    MtFolderGlyph(size = 26.dp, color = MaterialTheme.colorScheme.onSurface)
                }
                Column(
                    Modifier
                        .weight(1f)
                        .padding(start = 12.dp),
                ) {
                    Text("PanelFM", style = MaterialTheme.typography.titleLarge)
                    Text(
                        when (settings.themeMode) {
                            ThemeMode.SYSTEM -> "主题跟随系统"
                            ThemeMode.LIGHT -> "浅色主题"
                            ThemeMode.DARK -> "深色主题"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val themeNext = settings.themeMode.next()
                val themeIcon = when (settings.themeMode) {
                    ThemeMode.SYSTEM -> "◐"
                    ThemeMode.LIGHT -> "☀"
                    ThemeMode.DARK -> "☾"
                }
                IconTextButton(
                    themeIcon,
                    contentDescription = when (themeNext) {
                        ThemeMode.SYSTEM -> "切换到主题跟随系统"
                        ThemeMode.LIGHT -> "切换到浅色主题"
                        ThemeMode.DARK -> "切换到深色主题"
                    },
                ) {
                    scope.launch {
                        container.prefs.setTheme(themeNext)
                    }
                }
                Box {
                    MtIconButton(icon = MtIcon.MORE, contentDescription = "更多菜单") { showTopMenu = true }
                    ClaudeDropdownMenu(expanded = showTopMenu, onDismissRequest = { showTopMenu = false }) {
                        ClaudeMenuItem(
                            label = "主题跟随系统",
                            icon = MtIcon.BRIGHTNESS,
                            checked = settings.themeMode == ThemeMode.SYSTEM,
                        ) {
                            showTopMenu = false
                            scope.launch { container.prefs.setTheme(ThemeMode.SYSTEM) }
                        }
                        ClaudeMenuItem(
                            label = "动态取色",
                            icon = MtIcon.COLORIZE,
                            trailingText = if (settings.dynamicColor) "开" else "关",
                        ) {
                            showTopMenu = false
                            scope.launch { container.prefs.setDynamicColor(!settings.dynamicColor) }
                        }
                        ClaudeMenuItem(label = "添加网络存储", icon = MtIcon.PLUS) {
                            showTopMenu = false; onAddConnection()
                        }
                        // 说明：「添加本地存储」原为死入口（只弹说明），已移除（AUDIT-UX U8）。
                        ClaudeMenuItem(label = "局域网扫描", icon = MtIcon.WIFI) {
                            showTopMenu = false; onScanLan()
                        }
                        ClaudeMenuItem(label = "设置", icon = MtIcon.SETTINGS) {
                            showTopMenu = false; onOpenSettings()
                        }
                    }
                }
            }

            // ---------------- 权限提示
            if (!storageGranted) {
                PermissionCard(
                    title = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) "需要「所有文件访问」权限" else "需要存储权限",
                    detail = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                        "Android 11+ 必须授予后才能完整浏览 /storage/emulated/0。"
                    else "需要允许读取和写入共享存储，才能浏览和管理设备文件。",
                    actionLabel = "去授权",
                    onAction = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            runCatching {
                                requestStorage.launch(
                                    Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                                        .setData("package:${context.packageName}".toUri())
                                )
                            }
                        } else {
                            requestLegacyStorage.launch(
                                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                            )
                        }
                    },
                )
            }
            if (!localNetGranted) {
                PermissionCard(
                    title = "需要「局域网访问」权限（Android 17）",
                    detail = "未授权时访问 NAS / Alist / SMB 会直接超时。",
                    actionLabel = "去授权",
                    onAction = { runCatching { requestLocalNet.launch(LocalNetwork.PERMISSION) } },
                )
            }

            // ---------------- 本地
            SectionHeader("本地", expanded = expandLocal, onToggle = { expandLocal = !expandLocal })
            if (expandLocal) {
                volumes.forEach { volume ->
                    val space = spaces[volume.authority]
                    MtListRow(
                        title = volume.label,
                        subtitle = space?.let { com.u707t.panelfm.core.ui.usageText(it.total - it.free, it.free) }
                            ?: volume.path,
                        icon = {
                            Box(
                                Modifier
                                    .size(42.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.onSurface),
                                contentAlignment = Alignment.Center,
                            ) {
                                MtVectorIcon(
                                    icon = when (volume.authority) {
                                        "root" -> MtIcon.ANDROID
                                        "app" -> MtIcon.LAYERS
                                        else -> MtIcon.SD
                                    },
                                    size = 24.dp,
                                    tint = MaterialTheme.colorScheme.surface,
                                )
                            }
                        },
                        onClick = { openVolume(volume.authority, volume.label, "/") },
                        extraBelow = space?.let {
                            {
                                UsageBar(used = it.total - it.free, total = it.total, modifier = Modifier.padding(top = 6.dp, end = 24.dp))
                            }
                        },
                    )
                }
            }

            // ---------------- 网络（按分组归拢；分组名在「编辑连接」里填写）
            SectionHeader("网络", expanded = expandNet, onToggle = { expandNet = !expandNet })
            if (expandNet) {
                if (connections.isEmpty()) {
                    MtListRow(
                        title = "还没有网络存储",
                        subtitle = "点右下角 ＋ 添加 SFTP / FTP / FTPS / WebDAV",
                        icon = { NetworkBadge(MtIcon.PLUS) },
                        onClick = onAddConnection,
                    )
                }

                /** 打开连接：进入虚拟根 / 初始路径，然后切到双列页（分组与平铺共用） */
                fun openNetworkConnection(config: ConnectionConfig) {
                    connecting = config.id
                    scope.launch {
                        try {
                            container.openConnection(config)
                            // WebDAV：进入虚拟根（basePath 是挂载点，由协议层拼回）；其余协议进入 basePath / 初始路径。
                            // 连接号统一由 AppContainer 注入（避免各处手工拼串漏掉 c=）。
                            val uri = container.uriForConnection(config)
                            container.browser.open(browserState.focused, uri, config.id, config.name)
                            connecting = null
                            onOpenBrowser()
                        } catch (e: Exception) {
                            connecting = null
                            // 统一走全局状态提示（唯一宿主 + 统一的自动消失时长），不再各页面自建 Snackbar
                            container.browser.showStatus(
                                (e as? VfsException)?.userMessage ?: (e.message ?: "连接失败"),
                            )
                        }
                    }
                }

                val grouped = connections.filter { it.group.isNotBlank() }.groupBy { it.group }
                val ungrouped = connections.filter { it.group.isBlank() }
                ungrouped.forEach { config ->
                    HomeConnectionRow(
                        config = config,
                        connecting = connecting,
                        onOpen = { openNetworkConnection(config) },
                        onLongClick = { menuFor = config },
                    )
                }
                grouped.forEach { (groupName, list) ->
                    SectionHeader(groupName)
                    list.forEach { config ->
                        HomeConnectionRow(
                            config = config,
                            connecting = connecting,
                            onOpen = { openNetworkConnection(config) },
                            onLongClick = { menuFor = config },
                        )
                    }
                }
            }

            // ---------------- 工具
            SectionHeader("工具", expanded = expandTools, onToggle = { expandTools = !expandTools })
            if (expandTools) {
                val active = tasks.count { it.state.isActive }
                ToolRow("回收站", MtIcon.DELETE) { onOpenTrash() }
                ToolRow("远程管理", MtIcon.DNS) { onOpenRemote() }
                ToolRow("已安装应用", MtIcon.EXTENSION) { onOpenApps() }
                ToolRow("文本编辑器", MtIcon.CODE) { onOpenEditor() }
                ToolRow("局域网扫描", MtIcon.EXPLORE, subtitle = "网段发现 · 端口探测") { onScanLan() }
                ToolRow("网络工具箱", MtIcon.WEB, subtitle = "Ping · DNS · HTTP") { onOpenNetToolbox() }
                ToolRow("字符串工具箱", MtIcon.TEXT_SIZE) { onOpenTextToolbox() }
                ToolRow("书签", MtIcon.BOOKMARK) { onOpenBookmarks() }
                ToolRow("传输任务" + if (active > 0) "（$active 进行中）" else "", MtIcon.GET_APP) { onOpenTasks() }
                ToolRow("设置", MtIcon.SETTINGS) { onOpenSettings() }
                ToolRow("关于", MtIcon.INFO) { showAbout = true }
            }

            Box(Modifier.padding(bottom = 96.dp))
        }
    }

    if (showAbout) {
        MessageDialog(
            title = "关于 PanelFM",
            message = "PanelFM ${com.u707t.panelfm.BuildConfig.VERSION_NAME}\n\n" +
                "双列文件管理器：本地 / SFTP（跳板机）/ FTP · FTPS / WebDAV / SMB / S3 / 压缩包。\n\n" +
                "本项目不含任何逆向工程功能（不做 DEX / Arsc / APK 编辑）。",
            onDismiss = { showAbout = false },
        )
    }

    menuFor?.let { config ->
        AlertDialog(
            onDismissRequest = { menuFor = null },
            title = { Text(config.name.ifBlank { config.host }) },
            text = { Text("${config.type.label} · ${config.host}:${config.port}") },
            confirmButton = { TextButton(onClick = { menuFor = null; onEditConnection(config.id) }) { Text("编辑") } },
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        // 只断开这一条连接（旧实现 closeAll() 会把其它连接一起断掉）
                        // MT 0x7f1106fa：第一次点提示，2 秒内再点一次才真正断开
                        if (disconnectArmed == config.id) {
                            container.disconnectConnection(config)
                            disconnectArmed = null
                            menuFor = null
                            container.browser.showStatus("已断开会话")
                        } else {
                            disconnectArmed = config.id
                            container.browser.showStatus("再按一次断开连接")
                        }
                    }) { Text(if (disconnectArmed == config.id) "再按一次断开连接" else "断开") }
                    TextButton(onClick = { deleteTarget = config; menuFor = null }) { Text("删除") }
                }
            },
        )
    }

    deleteTarget?.let { config ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("删除连接") },
            // 说清后果：书签 / 路径历史 / 标签页引用会一起删（DAO 同事务级联）；
            // 主机指纹不级联（属于主机，不属于连接），需要时去编辑页清。
            text = {
                Text(
                    "确定删除「${connectionLabel(config)}」？口令与相关书签会一并移除" +
                        "（路径历史、标签页引用同样清除）。主机指纹不会随之删除，需要时可在编辑页" +
                        "「忘记主机指纹」清除。",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        // 断开失败不能挡住删除：这一步只是尽量释放会话
                        runCatching { container.disconnectConnection(config) }
                        val outcome = withContext(Dispatchers.IO) {
                            deleteConnectionGuarded(config) { id -> container.connectionDao.delete(id) }
                        }
                        runCatching { container.reloadConnections() }
                        // 唯一宿主的状态提示（成功也给一句：删除后列表会变，确认比沉默好）
                        container.browser.showStatus(outcome.message)
                    }
                    deleteTarget = null
                }) { Text("删除") }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text("取消") } },
        )
    }
}

@Composable
private fun NetworkBadge(icon: MtIcon) {
    Box(
        Modifier
            .size(42.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.onSurface),
        contentAlignment = Alignment.Center,
    ) {
        MtVectorIcon(icon = icon, size = 24.dp, tint = MaterialTheme.colorScheme.surface)
    }
}

/** 主页「网络」里的单个连接行（分组与平铺共用） */
@Composable
private fun HomeConnectionRow(
    config: ConnectionConfig,
    connecting: Long?,
    onOpen: () -> Unit,
    onLongClick: () -> Unit,
) {
    MtListRow(
        title = config.name.ifBlank { config.host },
        subtitle = buildString {
            append(config.type.label).append("  ")
            // WebDAV 的二级协议字样跟随 secure 选项（旧实现恒显 http://，443/HTTPS 连接显示错误）
            append(
                if (config.type.scheme == "dav") {
                    if (config.option("secure")?.toBoolean() ?: (config.port == 443)) "https://" else "http://"
                } else ""
            )
            append(config.host).append(":").append(config.port)
            if (config.basePath.isNotBlank() && config.basePath != "/") append(config.basePath)
        },
        icon = {
            NetworkBadge(
                when (config.type.scheme) {
                    "dav" -> MtIcon.CLOUD
                    "ftp", "ftps" -> MtIcon.DNS
                    "sftp" -> MtIcon.LOCK
                    "smb" -> MtIcon.WEB
                    "s3" -> MtIcon.CLOUD
                    else -> MtIcon.DNS
                }
            )
        },
        onClick = onOpen,
        onLongClick = onLongClick,
        trailing = {
            if (connecting == config.id) {
                Text("连接中…", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
            }
        },
    )
}

@Composable
private fun ToolRow(title: String, icon: MtIcon, subtitle: String? = null, onClick: () -> Unit) {
    MtListRow(
        title = title,
        subtitle = subtitle,
        icon = { NetworkBadge(icon) },
        onClick = onClick,
    )
}

@Composable
private fun PermissionCard(title: String, detail: String, actionLabel: String, onAction: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clickable { onAction() }
            .padding(horizontal = 18.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.error)
        Text(detail, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(actionLabel, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
    }
}
