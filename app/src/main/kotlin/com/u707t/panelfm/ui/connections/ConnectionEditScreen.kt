package com.u707t.panelfm.ui.connections

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.u707t.panelfm.AppContainer
import com.u707t.panelfm.DefaultGateway
import com.u707t.panelfm.core.common.Logx
import com.u707t.panelfm.core.model.ConnectionConfig
import com.u707t.panelfm.core.model.ConnectionType
import com.u707t.panelfm.core.ui.HSeparator
import com.u707t.panelfm.core.ui.LoadingState
import com.u707t.panelfm.core.ui.MtScreenTopBar
import com.u707t.panelfm.core.ui.safeAreaPadding
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.sftp.SshKeys
import com.u707t.panelfm.heldConnectionKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 连接编辑器：FTP / FTPS / WebDAV / SMB / S3 / SFTP。
 *
 * 结构（v2.0.24 拆分）：
 *  - [ConnectionEditState]：全部表单字段 + 配置/口令构造 + 协议切换迁移规则；
 *  - [ConnectionCommonFields] / [SftpSection] / [SmbSection] / [S3Section] / [ProtocolSwitches]：
 *    按协议分段的渲染（`ConnectionFormSections.kt`）；
 *  - 本文件只负责：编辑态加载（失败/已删除分开处理）、私钥选择、保存/测试流程、页面骨架。
 */
@Composable
fun ConnectionEditScreen(
    container: AppContainer,
    connectionId: Long?,
    onBack: () -> Unit,
    prefillHost: String? = null,
    prefillPort: Int? = null,
    /** 从侧边栏「添加网络存储 ▶」进入时预选协议 */
    initialType: ConnectionType? = null,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    // 只读：设置页的全局「信任自签证书」开关（新建连接的初值来源）
    val settings = container.settings.collectAsState()

    var loadingExisting by remember(connectionId) { mutableStateOf(connectionId != null) }
    var existing by remember(connectionId) { mutableStateOf<ConnectionConfig?>(null) }
    var rawSecret by remember(connectionId) { mutableStateOf<String?>(null) }
    // 读库失败 ≠ 记录不存在：前者必须给错误 + 重试，后者提示已删除。
    // 旧实现把两者都当 null，编辑页会静默变成「添加」，保存时插一条重复连接。
    var loadError by remember(connectionId) { mutableStateOf<String?>(null) }
    var missingExisting by remember(connectionId) { mutableStateOf(false) }
    var loadAttempt by remember(connectionId) { mutableStateOf(0) }

    LaunchedEffect(connectionId, loadAttempt) {
        if (connectionId == null) {
            loadingExisting = false
            return@LaunchedEffect
        }
        loadingExisting = true
        loadError = null
        missingExisting = false
        existing = null
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val config = container.connectionDao.all().firstOrNull { it.id == connectionId }
                config?.let { it to container.secretStore.read(container.connectionDao.secretRef(it.id)) }
            }
        }
        result.onFailure { e ->
            loadError = e.message ?: e.javaClass.simpleName
        }.onSuccess { loaded ->
            if (loaded == null) {
                missingExisting = true
            } else {
                val (config, secretResult) = loaded
                when (secretResult) {
                    is com.u707t.panelfm.core.data.SecretReadResult.Missing -> {
                        rawSecret = null
                        existing = config
                    }
                    is com.u707t.panelfm.core.data.SecretReadResult.Present -> {
                        rawSecret = secretResult.value
                        existing = config
                    }
                    is com.u707t.panelfm.core.data.SecretReadResult.Failure -> {
                        // 绝不把失败伪装成「没有口令」：不创建可编辑表单，因此改名后保存也不会删密文。
                        loadError = "读取已保存口令失败（${secretResult.message}）。配置未打开，也不会更改凭据。"
                    }
                }
            }
        }
        loadingExisting = false
    }

    if (loadingExisting) {
        Column(Modifier.fillMaxSize().safeAreaPadding()) {
            MtScreenTopBar(title = if (connectionId == null) "添加连接" else "编辑连接", onBack = onBack)
            LoadingState("正在读取连接配置…")
        }
        return
    }
    loadError?.let { message ->
        Column(Modifier.fillMaxSize().safeAreaPadding()) {
            MtScreenTopBar(title = "编辑连接", onBack = onBack)
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("读取连接配置失败", style = MaterialTheme.typography.titleMedium)
                Text(
                    message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(onClick = { loadAttempt++ }) { Text("重试") }
            }
        }
        return
    }
    if (missingExisting) {
        Column(Modifier.fillMaxSize().safeAreaPadding()) {
            MtScreenTopBar(title = "编辑连接", onBack = onBack)
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("连接不存在或已被删除", style = MaterialTheme.typography.titleMedium)
                Text(
                    "它可能刚在侧拉栏里被删除。返回列表刷新后再试。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(onClick = onBack) { Text("返回列表") }
            }
        }
        return
    }

    val state = remember(connectionId) {
        // 「信任自签证书」新建时按全局开关取初值（设置页文案说的就是这件事）；
        // 编辑既有连接仍以连接自己的值为先（见 ConnectionEditState 的参数说明）。
        ConnectionEditState(
            existing = existing,
            rawSecret = rawSecret,
            prefillHost = prefillHost,
            prefillPort = prefillPort,
            initialType = initialType,
            trustSelfSignedDefault = settings.value.trustSelfSigned,
        )
    }
    // 编辑既有连接时的原始 (host, port)：判断 host/port 是否被改动过（改过则旧指纹仍在库里）
    val originalHostKey = existing
        ?.takeIf { it.host.isNotBlank() }
        ?.let { HostKeyTarget(it.host.trim(), it.port) }

    var status by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var publicKeyLine by remember { mutableStateOf<String?>(null) }
    var showThumbOptions by remember { mutableStateOf(false) }

    /**
     * 删除 `known_host` 里的一条主机指纹（第二轮审计 🟡1）。
     *
     * TOFU 失败文案让用户「忘记主机指纹」，可过去没有任何入口：`HostKeyDao.forget()` 全仓零调用，
     * 而 `known_host` 的键是 `(host, port)`，删连接重建也不清。用户只能清 App 数据。
     */
    fun forgetHostKey(target: HostKeyTarget) {
        if (busy) return
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { container.hostKeyDao.forget(target.host, target.port) }
            }
            status = result.fold(
                onSuccess = { "已清除主机指纹（${target.label}），下次连接将重新记录" },
                onFailure = { e -> "清除主机指纹失败：${e.message ?: e.javaClass.simpleName}" },
            )
        }
    }

    val keyPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            try {
                val imported = withContext(Dispatchers.IO) {
                    val input = context.contentResolver.openInputStream(uri)
                        ?: throw IllegalStateException("无法读取私钥文件")
                    importPrivateKeyAtomically(
                        input = input,
                        keysDir = File(container.appDirs.keysDir),
                        rawName = uri.lastPathSegment ?: "id_key",
                    )
                }
                state.keyPath = imported.absolutePath
                status = "已导入私钥：${imported.name}"
            } catch (e: Exception) {
                status = "私钥导入失败：${e.message}"
            }
        }
    }

    // 端口跟随协议默认值：仅当当前端口仍是「上一个协议的默认值」（用户没手改过）才更新——
    // 编辑既有连接切协议（FTP→SMB 后端口仍 21）也一并修掉；prefill（局域网扫描）不覆盖。
    var prevType by remember { mutableStateOf(state.type) }
    LaunchedEffect(state.type) {
        if (prefillPort == null && state.port == prevType.defaultPort.toString()) {
            state.port = state.type.defaultPort.toString()
        }
        prevType = state.type
    }

    // 保存 / 测试进行中拦截系统返回：中途退出会留下「secret 已更新、配置未更新」的半态
    BackHandler(enabled = busy) { status = "正在与服务器交互，请稍候…" }

    /**
     * 「小闪电」快捷按钮：读取当前默认网关并填入主机 / IP（WebDAV 则拼成 URL）。
     *
     * 读网关要碰系统路由表（/proc 兜底还要读文件），放 IO 上；读不到就明确提示，
     * **不做「猜一个 .1 填进去」**——网段改过网关时那会把用户引到错误的主机上排查。
     */
    fun fillDefaultGateway() {
        if (busy) return
        scope.launch {
            val gateway = withContext(Dispatchers.IO) {
                runCatching { DefaultGateway.ipv4(context) }.getOrNull()
            }
            if (gateway.isNullOrBlank()) {
                status = "未读取到默认网关（当前网络可能没有默认路由，如仅移动数据 / VPN）"
                return@launch
            }
            if (state.type == ConnectionType.WEBDAV) {
                // WebDAV 只有 URL 一行：按当前端口 / HTTPS / 路径把网关拼成完整 URL；
                // 已经是该网关时只提示，不覆盖用户手填的路径
                if (WebDavUrl.parse(state.url)?.host == gateway) {
                    status = "当前 URL 已指向默认网关：$gateway"
                    return@launch
                }
                val davPort = state.port.toIntOrNull() ?: state.type.defaultPort
                state.host = gateway
                state.port = davPort.toString()
                state.url = WebDavUrl.build(gateway, davPort, state.secure, state.basePath)
                status = "已填入默认网关：$gateway"
                return@launch
            }
            status = if (gateway == state.host.trim()) {
                "当前主机就是默认网关：$gateway"
            } else {
                state.host = gateway
                "已填入默认网关：$gateway"
            }
        }
    }

    fun doSave() {
        busy = true
        status = null
        scope.launch {
            try {
                if (!state.applyUrlIfWebDav()) {
                    status = "URL 格式不正确，示例：http://192.168.1.9:5244/dav"
                    busy = false
                    return@launch
                }
                // 端口范围校验：旧实现 filter 掉非数字后就存，`99999` 这类值会一路写进 DB，
                // 直到连接时才以「连接被拒绝」的形式暴露，用户很难联想到是配置问题。
                val portNumber = state.port.toIntOrNull() ?: state.type.defaultPort
                if (portNumber !in 1..65535) {
                    status = "端口必须在 1–65535 之间（当前：${state.port}）"
                    busy = false
                    return@launch
                }
                state.smbProblem?.let { problem ->
                    status = problem
                    busy = false
                    return@launch
                }
                val config = state.buildConfig()
                val secret = state.buildSecret()
                // 局部快照：existing 是 delegated property，无法智能转换（且异步写入后可能变）
                val editing = existing
                if (editing != null) {
                    val oldSecretRead = withContext(Dispatchers.IO) {
                        container.secretStore.read(container.connectionDao.secretRef(editing.id))
                    }
                    if (oldSecretRead is com.u707t.panelfm.core.data.SecretReadResult.Failure) {
                        status = "保存已取消：无法确认原口令状态，原凭据保持不变。请先重试读取。"
                        busy = false
                        return@launch
                    }
                    val oldSecret = (oldSecretRead as? com.u707t.panelfm.core.data.SecretReadResult.Present)?.value
                    // 配置和口令在同一 SQLite transaction 内提交，任一失败均回滚到旧值。
                    val saved = withContext(Dispatchers.IO) {
                        container.connectionDao.updateWithSecret(config, container.secretStore, secret)
                    }
                    if (!saved) {
                        status = "保存失败：配置或口令未写入，原配置与凭据保持不变。请稍后重试。"
                        busy = false
                        return@launch
                    }
                    if (editing.sessionKey != config.sessionKey || oldSecret != secret) {
                        val wasMounted = container.mountedOf(heldConnectionKey(editing)) != null
                        container.disconnectConnection(editing)
                        // 选项改动（例如打开「允许写入管理共享」）会换会话键并断开旧会话，
                        // 而窗格仍指向旧会话：改完立刻删除 / 改名会先报「会话不可用」，再靠
                        // 现有路径重连。这里后台按新配置重开，尽量让改完即可直接操作；
                        // 失败不拦保存（窗格下一次操作仍会走原有的自恢复路径）。
                        if (wasMounted) {
                            container.scope.launch {
                                runCatching { container.openConnection(config) }.onFailure {
                                    Logx.w("ConnectionEdit", "选项变更后重开会话失败：${config.name}", it)
                                }
                            }
                        }
                    }
                } else {
                    val id = withContext(Dispatchers.IO) {
                        container.connectionDao.insertWithSecret(config, container.secretStore, secret)
                    }
                    if (id <= 0) {
                        status = "创建失败：配置或口令未写入，数据库中未留下半成品。请稍后重试。"
                        busy = false
                        return@launch
                    }
                }
                container.reloadConnections()
                busy = false
                onBack()
            } catch (e: Exception) {
                busy = false
                status = "保存失败：${e.message}"
            }
        }
    }

    fun doTest() {
        busy = true
        status = "正在测试读取文件列表…"
        scope.launch {
            // MT（0x7f1102b7）：卡住时给出可操作提示——主/被动模式是最常见的元凶
            val isFtp = state.type == ConnectionType.FTP || state.type == ConnectionType.FTPS
            val stuckHint = if (isFtp) {
                "正在测试读取文件列表… (如果卡在这一步，请尝试切换主/被动模式)"
            } else {
                "正在测试读取文件列表…"
            }
            val hintJob = launch {
                kotlinx.coroutines.delay(6_000)
                if (busy) status = stuckHint
            }
            try {
                if (!state.applyUrlIfWebDav()) {
                    hintJob.cancel()
                    status = "URL 格式不正确，示例：http://192.168.1.9:5244/dav"
                    busy = false
                    return@launch
                }
                val portNumber = state.port.toIntOrNull() ?: state.type.defaultPort
                if (portNumber !in 1..65535) {
                    hintJob.cancel()
                    status = "端口必须在 1–65535 之间（当前：${state.port}）"
                    busy = false
                    return@launch
                }
                state.smbProblem?.let { problem ->
                    hintJob.cancel()
                    status = problem
                    busy = false
                    return@launch
                }
                val config = state.buildConfig()
                val count = container.testConnection(config, secretOverride = state.buildSecret())
                status = "连接成功：根目录 $count 项"
            } catch (e: Exception) {
                status = "连接失败：" + ((e as? VfsException)?.userMessage ?: e.message)
            } finally {
                hintJob.cancel()
                busy = false
            }
        }
    }

    Column(Modifier.fillMaxSize().safeAreaPadding()) {
        MtScreenTopBar(
            title = (if (existing == null) "添加 " else "编辑 ") + state.type.label,
            onBack = onBack,
        )

        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                listOf(
                    ConnectionType.SFTP, ConnectionType.SMB, ConnectionType.S3,
                    ConnectionType.WEBDAV, ConnectionType.FTP, ConnectionType.FTPS,
                ).forEach { t ->
                    TextButton(
                        onClick = { state.selectType(t) },
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(
                            horizontal = 10.dp,
                            vertical = 2.dp,
                        ),
                    ) {
                        Text(
                            // MT 的协议名：`对象存储(S3)` 带括号
                            if (t == ConnectionType.S3) "对象存储(S3)" else t.label,
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (t == state.type) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // ---------------- 连接字段（复刻 MT 的 `TextInputLayout`：label 在上、下划线、hint 在框内）
            ConnectionCommonFields(state, busy, ::fillDefaultGateway)

            // ---------------- 协议专属
            if (state.type == ConnectionType.SFTP) {
                SftpSection(
                    state = state,
                    onPickKey = { keyPicker.launch(arrayOf("*/*")) },
                    onForgetHostKey = ::forgetHostKey,
                    originalHostKey = originalHostKey,
                    busy = busy,
                    onShowPublicKey = {
                        scope.launch {
                            val line = runCatching {
                                withContext(Dispatchers.IO) {
                                    SshKeys.loadKeyPairs(state.keyPath, state.keyPassphrase.ifEmpty { null })
                                        .firstOrNull()?.let { pair -> SshKeys.publicKeyLine(pair.public) }
                                }
                            }.getOrNull()
                            if (line == null) {
                                status = "读取公钥失败（口令是否正确？）"
                            } else {
                                publicKeyLine = line
                            }
                        }
                    },
                )
            }
            if (state.type == ConnectionType.SMB) SmbSection(state)
            if (state.type == ConnectionType.S3) S3Section(state)

            // ---------------- 开关项 / 缩略图选项
            ProtocolSwitches(state)
            ThumbnailOptions(state, showThumbOptions) { showThumbOptions = !showThumbOptions }

            Spacer(Modifier.padding(bottom = 4.dp))
        }

        // ---------------- 状态
        // 配色按 connStatusTone 归类：旧实现只认五个前缀，「创建失败 / 保存已取消 / 私钥导入失败」
        // 全是中性灰——一次没保存成功的操作看起来和「正在…」没有区别。
        status?.let { text ->
            Text(
                text,
                style = MaterialTheme.typography.bodySmall,
                color = when (connStatusTone(text)) {
                    ConnStatusTone.SUCCESS -> MaterialTheme.colorScheme.primary
                    ConnStatusTone.ERROR -> MaterialTheme.colorScheme.error
                    ConnStatusTone.NEUTRAL -> MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }

        HSeparator()

        // ---------------- 底部：测试 / 取消 / 保存（MT 布局）
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(enabled = state.ready(busy), onClick = { doTest() }) {
                Text(if (busy) "测试中…" else "测试")
            }
            Spacer(Modifier.weight(1f))
            TextButton(enabled = !busy, onClick = onBack) { Text("取消") }
            Button(enabled = state.ready(busy), onClick = { doSave() }) {
                Text(if (busy) "保存中…" else "保存")
            }
        }
    }

    publicKeyLine?.let { line ->
        AlertDialog(
            onDismissRequest = { publicKeyLine = null },
            title = { Text("公钥（粘贴到 authorized_keys）") },
            text = { Text(line, style = MaterialTheme.typography.labelSmall) },
            confirmButton = {
                TextButton(onClick = {
                    clipboard.setText(AnnotatedString(line))
                    publicKeyLine = null
                    status = "公钥已复制到剪贴板"
                }) { Text("复制") }
            },
            dismissButton = { TextButton(onClick = { publicKeyLine = null }) { Text("关闭") } },
        )
    }
}
