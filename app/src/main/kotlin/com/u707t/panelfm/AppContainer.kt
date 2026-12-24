package com.u707t.panelfm

import android.app.Application
import com.u707t.panelfm.core.common.AppDirs
import com.u707t.panelfm.core.common.Logx
import com.u707t.panelfm.core.common.sha256Hex
import com.u707t.panelfm.core.common.sweepStaleFiles
import com.u707t.panelfm.core.common.PanelDispatchers
import com.u707t.panelfm.core.data.AppSettings
import com.u707t.panelfm.core.data.BookmarkDao
import com.u707t.panelfm.core.data.ConnectionDao
import com.u707t.panelfm.core.data.HostKeyDao
import com.u707t.panelfm.core.data.PanelDb
import com.u707t.panelfm.core.data.PrefsStore
import com.u707t.panelfm.core.data.PreviewPrefDao
import com.u707t.panelfm.core.data.ResumeDao
import com.u707t.panelfm.core.data.SecretStore
import com.u707t.panelfm.core.model.ConnectionConfig
import com.u707t.panelfm.core.transfer.FileOperationPlanner
import com.u707t.panelfm.core.transfer.ResumeEntry
import com.u707t.panelfm.core.transfer.TransferEngine
import com.u707t.panelfm.core.transfer.isActive
import com.u707t.panelfm.core.transfer.isFinished
import com.u707t.panelfm.core.vfs.VfsEnv
import com.u707t.panelfm.core.vfs.VfsRegistry
import com.u707t.panelfm.core.vfs.copyTo
import com.u707t.panelfm.core.vfs.deleteTreeNoFollow
import com.u707t.panelfm.core.vfs.partNameOf
import com.u707t.panelfm.core.vfs.local.LocalVfs
import com.u707t.panelfm.core.vfs.ftp.FtpVfsFactory
import com.u707t.panelfm.core.vfs.archive.ArchiveVfs
import com.u707t.panelfm.core.vfs.s3.S3Vfs
import com.u707t.panelfm.core.vfs.sftp.SftpVfs
import com.u707t.panelfm.core.vfs.smb.SmbVfs
import com.u707t.panelfm.core.vfs.webdav.WebDavVfsFactory
import com.u707t.panelfm.open.IncomingFileReceiver
import com.u707t.panelfm.tools.RemoteHttpServer
import com.u707t.panelfm.tools.TrashService
import com.u707t.panelfm.service.TransferForegroundState
import com.u707t.panelfm.service.TransferForegroundStatus
import com.u707t.panelfm.service.TransferService
import com.u707t.panelfm.service.ForegroundAction
import com.u707t.panelfm.service.foregroundAction
import com.u707t.panelfm.service.needsTransferForeground
import com.u707t.panelfm.ui.browser.BrowserController
import com.u707t.panelfm.ui.browser.ThumbCache
import com.u707t.panelfm.ui.preview.VfsDataSourceFactory
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * 编辑器「离开确认」门禁（第 4 项修复）。
 *
 * 问题：点「传输结果」通知、多文件分享选中、定位原文件这些入口都在 `AppRoot` 里**直接改路由栈**，
 * 编辑器（`Screen.Preview` + `PreviewMode.EDITOR`）连同还只在内存里的正文被一起销毁；
 * 编辑器的「离开确认」只挂在返回键上，草稿又只在 `ON_STOP` 才写。
 *
 * 做法：编辑器组合时注册自己；这些入口统一走 [leaveThen] —— 有未保存修改时先弹
 * 「保存 / 放弃 / 取消」，允许之后才执行导航。没有编辑器在屏上时直接执行，行为不变。
 */
class EditorLeaveGuard {
    /** 非 null = 屏上有一个「需要确认才能离开」的编辑器；参数是「放行后要执行的导航」。 */
    @Volatile
    private var ask: ((() -> Unit) -> Unit)? = null

    /** 编辑器注册（`DisposableEffect` 里调用）；传 null 等价于注销。 */
    fun register(handler: ((() -> Unit) -> Unit)?) {
        ask = handler
    }

    /** 编辑器注销：只有还登记着同一个 handler 时才清，避免误删后来者的注册。 */
    fun unregister(handler: ((() -> Unit) -> Unit)?) {
        if (handler == null || ask === handler) ask = null
    }

    /**
     * 屏上是否登记着编辑器（= 已有一个「离开前可能还要确认」的页面）。
     *
     * 外部入口用它避免**连弹两个确认框**：有编辑器时把确认交给 [leaveThen]（它按
     * 「有没有未保存修改 / 是否正在写盘」决定问不问），`AppRoot` 自己那层「预览页确认」跳过；
     * 没有编辑器时仍由 `AppRoot` 的确认框负责。
     */
    val isArmed: Boolean get() = ask != null

    /** 确认可以离开后执行 [action]（返回键以外的一切「换页」入口都用它）。 */
    fun leaveThen(action: () -> Unit) {
        val current = ask
        if (current == null) action() else current(action)
    }
}

/**
 * 应用级容器（手工 DI，零注解处理器）：
 * 调度器 / 目录 / 持久化 / VFS 会话注册表 / 传输引擎 / 双列控制器。
 */
class AppContainer(val app: Application) {

    val dispatchers = PanelDispatchers()

    val appDirs: AppDirs = AppDirs(app.filesDir.absolutePath, app.cacheDir.absolutePath).also { it.ensure() }

    /**
     * 本容器构造时刻：启动期清理「上次进程留下的临时件」的唯一分界线。
     *
     * 比 `processStartedAt` 更早声明，纯粹是为了**初始化顺序**安全（[init] 里就要用）。
     * 语义：mtime 早于它 = 上一个进程留下的；本进程正在用的文件由 `keep` 保护，与时间无关。
     */
    private val containerStartedAt = System.currentTimeMillis()

    /** 归档长操作（整包重写 / 压缩）的临时目录：`cache/tmp/zipwork` */
    private val zipWorkDir: java.io.File
        get() = java.io.File(appDirs.tmpDir, com.u707t.panelfm.core.vfs.archive.ArchiveTempFiles.DIR_NAME)

    /** APK 转换（合并 / 重签）的工作目录：`cache/tmp/apkwork` */
    private val apkWorkDir: java.io.File
        get() = java.io.File(appDirs.tmpDir, com.u707t.panelfm.core.apk.ApkTempFiles.DIR_NAME)

    /**
     * 应用级协程作用域。
     *
     * ⚠️ 必须挂 [CoroutineExceptionHandler]：`SupervisorJob` 只保证「一个子作业失败不连坐兄弟」，
     * **不会**阻止未捕获异常继续上抛到线程默认处理器 —— 默认处理器直接杀进程。
     * 全仓 100+ 处 `scope.launch`，其中大量是「读数据库 / 落盘 / 连服务器」这类外部失败面，
     * 一处漏掉 try/catch（例如 DataStore 写失败、SQLite 磁盘满、协程里抛的非 VfsException）
     * 就是整个 App 闪退。有了 handler：记一条 ERROR 日志、App 继续跑。
     */
    private val crashGuard = CoroutineExceptionHandler { _, t ->
        runCatching { Logx.e("Scope", "未捕获的协程异常（已兜住，未崩溃）", t) }
        // 兜住 ≠ 修好：这条异常大概率说明某条链路的失败路径没处理。
        // release 看不到 logcat，落一份文件，用户能在「设置 → 崩溃日志」里贴回来。
        runCatching { com.u707t.panelfm.core.common.CrashLog.record("coroutine", t, thread = Thread.currentThread().name) }
    }

    val scope = CoroutineScope(SupervisorJob() + crashGuard + dispatchers.io)

    /**
     * 外部「用其他应用打开」的接收器：
     * `content://` → `cache/incoming/` → `local://incoming/...` → 现有预览链路。
     */
    val incoming = IncomingFileReceiver(app, appDirs, dispatchers, scope)

    init {
        // 冷启动也执行一次缓存清理：不能只靠「下次再收文件」触发 7 天 / 512 MB 策略。
        runCatching { incoming.cleanupNow() }
        // 长操作工作目录（整包重写 / 压缩 / APK 转换）固定到 cache/tmp 下的独立子目录。
        // ⚠️ 启动阶段（主线程）**只建目录**：残留回收要删 GB 级 `convert-*`，
        // 必须放在下面那个后台清理协程里（见 sweepWorkDirs 的注释）。
        runCatching { com.u707t.panelfm.core.vfs.archive.ArchiveTempFiles.setRoot(zipWorkDir) }
        runCatching { apkWorkDir.mkdirs() }
    }

    val env: VfsEnv = VfsEnv(
        appDirs = appDirs,
        dispatchers = dispatchers,
        // 全局 UA 走 lambda：设置里改完即时生效（旧实现固定 "0.1"，改设置无效果）
        userAgent = { _settings.value.userAgent },
        timeoutMs = 30_000L,
        localNetworkAllowed = { LocalNetwork.isGranted(app) },
        // 全局「默认信任自签证书」：只作为连接未显式设置时的兜底
        trustSelfSignedDefault = { _settings.value.trustSelfSigned },
    )

    // ---------------------------------------------------------------- 持久化

    val db = PanelDb(app)
    val connectionDao = ConnectionDao(db)
    val bookmarkDao = BookmarkDao(db)
    // 断点记录删除 / 过期清理时顺带删掉目标目录里的 .part（v2.7.6，审计 🟡4）。
    // 用 lambda 延迟取 locator：它在本属性之后才初始化，清理动作晚于容器构造。
    val resumeDao = ResumeDao(db, partCleaner = { entry -> cleanResumePart(entry) })
    val taskRecordDao = com.u707t.panelfm.core.data.TaskRecordDao(db)
    val tabSessionDao = com.u707t.panelfm.core.data.TabSessionDao(db)
    val secretStore = SecretStore(db)
    val previewPrefDao = PreviewPrefDao(db)
    val hostKeyDao = HostKeyDao(db)
    val prefs = PrefsStore(app)

    private val _settings = MutableStateFlow(AppSettings())
    val settings: StateFlow<AppSettings> = _settings

    /**
     * 设置第一次从 DataStore 读出后完成。
     *
     * 为什么需要它：`incoming.preferLocate` 依赖设置，而设置流是异步首读。
     * 冷启动被「打开方式」拉起时，若在读到设置前就处理 intent，会拿到保守初值。
     * 外部入口先等这个信号（有超时兜底，不让用户干等）。
     */
    val settingsReady = kotlinx.coroutines.CompletableDeferred<Unit>()

    /**
     * 「仅 Wi-Fi 下传输」（v2.7.0）：入队前由 [BrowserController.enqueueChecked] 检查。
     *
     * 放在容器上而不是每次读 settings：入队是高频路径，且 `_settings` 已经在
     * settings 收集器里同步维护（见 init），读一个 volatile 比读 StateFlow 便宜。
     */
    @Volatile
    var transferWifiOnly: Boolean = false

    /** 「仅 Wi-Fi」子开关（v2.8.0 Wave B · A5）：VPN 下也允许传输。默认开。 */
    @Volatile
    var transferAllowVpn: Boolean = true

    /** 传输完成后是否发系统通知（v2.7.0）。 */
    @Volatile
    var notifyOnTransferDone: Boolean = true

    /**
     * 「点传输结果通知 → 打开任务页」（v2.7.0；v2.7.6 审计 🟡8 改为可观察状态）。
     *
     * `TransferDoneNotifier` 的 contentIntent 带 `EXTRA_OPEN_TASKS`，但 MainActivity 只有一个
     * Activity、导航栈在 Compose 里（`AppRoot`），没法从 Intent 直接改。
     *
     * 旧实现是普通 `@Volatile Boolean`：冷启动能读到，但**热启动**（onNewIntent 置位）时
     * Compose 不会因它重组，`AppRoot` 的 `LaunchedEffect(Unit)` 也只在首次组合执行 ——
     * 点通知像没反应。现在改成 StateFlow，`AppRoot` 订阅后用 [consumeOpenTasks] 消费一次
     * （旋转/重组不会重复入栈）。
     */
    private val _pendingOpenTasks = MutableStateFlow(false)
    val pendingOpenTasks: StateFlow<Boolean> = _pendingOpenTasks

    /**
     * 编辑器「离开确认」门禁（第 4 项修复）：外部导航入口（点传输结果通知 / 分享选中 /
     * 定位原文件）在改路由栈前先经过它，避免把未保存的正文连同编辑器一起销毁。
     */
    val editorLeaveGuard = EditorLeaveGuard()

    /** 通知点击入口（MainActivity onCreate / onNewIntent 调用）：只置位，导航由 AppRoot 做。 */
    fun requestOpenTasks() {
        _pendingOpenTasks.value = true
    }

    /** 消费一次「打开任务页」请求；返回 true 表示本次确实是新请求。 */
    fun consumeOpenTasks(): Boolean {
        if (!_pendingOpenTasks.value) return false
        _pendingOpenTasks.value = false
        return true
    }

    /**
     * 本次进程启动的时刻（毫秒）。
     *
     * 任务记录收敛（[com.u707t.panelfm.core.data.TaskRecordDao.demoteUnfinishedAtStartup]）用它
     * 区分「上次进程留下的行」与「本次刚入队的行」：只有 `started_at` 早于它的非终态行才会被降级。
     * 少了这个下界，启动瞬间刚入队的任务就有被写成「已中断」的风险。
     */
    private val processStartedAt = System.currentTimeMillis()

    private val _unfinishedAtStartup =
        MutableStateFlow<List<com.u707t.panelfm.core.data.TaskRecord>>(emptyList())

    /**
     * 冷启动时发现的「上次没跑完的任务」（v2.7.0；2026-12-22 审计改为一次性）。
     *
     * 数据来自 init 里的启动收敛：读到非终态行 → 把它们降级成
     * [com.u707t.panelfm.core.data.TaskRecordStatus.INTERRUPTED] → 把**这一批**留在内存里，
     * 由任务页渲染一条**持久、可关闭**的横幅（不能走 snackbar：会自动消失、会被同时刻的其它状态挤掉，
     * 而这是进程被杀后用户唯一的现场线索）。
     *
     * 为什么是 StateFlow 而不是普通字段：init 里的读库在协程里跑，任务页可能先组合、后拿到数据；
     * 普通字段在那个时序下横幅会**永远不出现**，而此刻这些行已经降级成终态、下一次启动也不会再提示。
     *
     * 用户关掉横幅后清空（[dismissUnfinishedAtStartup]），本次进程内不再出现；因为行已经落成终态，
     * 下次冷启动 `unfinished()` 也读不到它们 —— 横幅不会被反复推送。
     */
    val unfinishedTasksAtStartup: StateFlow<List<com.u707t.panelfm.core.data.TaskRecord>> = _unfinishedAtStartup

    /** 用户点「知道了」：只清本次进程内的横幅数据（不动数据库里的历史）。 */
    fun dismissUnfinishedAtStartup() {
        _unfinishedAtStartup.value = emptyList()
    }

    private val _connections = MutableStateFlow<List<ConnectionConfig>>(emptyList())
    val connections: StateFlow<List<ConnectionConfig>> = _connections

    // ---------------------------------------------------------------- VFS

    val localVfs = LocalVfs(env)

    val registry = VfsRegistry(
        factories = buildMap {
            put("dav", WebDavVfsFactory())
            put("ftp", FtpVfsFactory("ftp"))
            put("ftps", FtpVfsFactory("ftps"))
            put("sftp", SftpVfs.Factory(hostKeyDao))
            put("smb", SmbVfs.Factory())
            put("s3", S3Vfs.Factory())
        },
        env = env,
        scope = scope,
    )

    val locator = SessionLocator(this)

    /**
     * 清掉长操作工作目录里**上一次进程留下的**残留（进程被杀时 `finally` 不执行，只能靠启动时收）。
     *
     * **必须跑在后台**：残留可能是 GB 级的 `convert-*` 目录，删起来要几秒到几十秒，
     * 放主线程就是 ANR（调用点只有启动后 5 秒的那个清理协程，一次性）。
     *
     * **判据是「本进程启动前」**（`mtime < containerStartedAt`），没有额外的天数额度：
     * 进程被杀时 `finally` 不执行，留下的就是上一进程的这批；本进程正在用的文件由 `keep` 保护。
     *
     * **keep 语义**：传模块自己登记的「本进程正在用」的路径集合
     * （`ArchiveTempFiles.activePaths()` / `ApkTempFiles.activePaths()`）。命中即跳过 ——
     * 正在重写的整包副本、正在转换的 `convert-*` 目录绝不能删。
     * 进程被杀后新进程的 active 集合是空的，那批残留正是要清掉的。
     *
     * 为什么不直接调 `sweepStaleFiles`：它只对**顶层条目**做 `delete()`，
     * 而 APK 转换的工作目录是非空目录（`delete()` 必然失败）；这里用
     * [com.u707t.panelfm.core.vfs.deleteTreeNoFollow]（**不跟随符号链接**）。
     */
    private fun sweepWorkDirs(): Int {
        val cutoff = containerStartedAt
        fun sweep(dir: java.io.File, keep: Set<String>): Int {
            var removed = 0
            runCatching {
                dir.listFiles()?.forEach { entry ->
                    if (entry.absolutePath in keep) return@forEach
                    if (entry.lastModified() >= cutoff) return@forEach
                    if (runCatching { entry.deleteTreeNoFollow() }.getOrDefault(false)) removed++
                }
            }
            return removed
        }
        val removed = sweep(zipWorkDir, com.u707t.panelfm.core.vfs.archive.ArchiveTempFiles.activePaths()) +
            sweep(apkWorkDir, com.u707t.panelfm.core.apk.ApkTempFiles.activePaths())
        if (removed > 0) Logx.i("AppContainer", "swept $removed stale work item(s) in ${zipWorkDir.name}/${apkWorkDir.name}")
        return removed
    }

    /**
     * 断点记录删除 / 过期时清理目标目录里的 `.part` 半截文件（v2.7.6，审计 🟡4）。
     *
     * 旧实现删除记录只删数据库行，`.part` 变成无主残片：默认「不显示隐藏文件」下
     * 用户看不见，只能等清应用数据。这里按记录里的 dest 反推同目录临时名并尽力删除。
     *
     * `SessionLocator.find` 只 peek 已打开的会话（不新建连接）：为了删一个 7 天前的
     * 远端残片去联网/弹认证不值得；本地目标总能清掉，远端在会话仍活着时也能清掉。
     * 失败只记日志，由 [ResumeDao] 兜住异常。
     */
    private suspend fun cleanResumePart(entry: ResumeEntry) {
        val dest = entry.dest
        val part = entry.tempUri ?: return // Legacy fixed names have no trustworthy owner.
        if (!com.u707t.panelfm.core.vfs.isOwnedResumePart(dest, part)) return
        val vfs = locator.find(part) ?: run {
            Logx.d("AppContainer", "resume part cleanup skipped (session closed): ${part.path}")
            return
        }
        // 审计 🟡：断点页也会列出**正在传输**的检查点，而活跃任务会把目标目录锁握上几小时。
        // 旧实现无上限地等这把锁 —— 用户点「删除记录」后界面直接没反应（既不报错也删不掉）。
        // 现在等锁最多 2s：超时 = 会话忙，跳过清残片，**记录照删**（[ResumeDao] 的文档承诺就是
        // 「清理失败时保留半截文件」，删除记录本身不能被清理动作挡住）。
        var deleted = false
        val lockResult = withTimeoutOrNull(ResumePartLockTimeoutMs) {
            engine.withDestinationLock(dest.parent ?: return@withTimeoutOrNull false) {
                // 目标可能刚被活跃传输更新过：那条记录不是我们要删的，别动它的 .part。
                val latest = resumeDao.findFor(entry.source, dest)
                if (latest != entry) return@withDestinationLock false
                // 锁已到手：删一个 .part 很快，但别让 2s 超时把删除切一半。
                withContext(NonCancellable) { vfs.delete(listOf(part)) }
                deleted = true
                true
            }
        }
        if (lockResult == null && !deleted) {
            Logx.w(
                "AppContainer",
                "resume part cleanup skipped (destination busy > ${ResumePartLockTimeoutMs}ms): ${part.path}",
            )
        }
    }

    private val mounted = ConcurrentHashMap<String, com.u707t.panelfm.core.vfs.VirtualFileSystem>()

    /** 应用级持有的会话租约：只要 App 还引用着该连接，就不被空闲回收器关掉 */
    private val heldLeases = ConcurrentHashMap<String, com.u707t.panelfm.core.vfs.VfsLease>()
    private val connectionIntents = ConnectionOpenIntents()

    private val archives = ConcurrentHashMap<String, ArchiveVfs>()
    private val archiveVersions = ConcurrentHashMap<String, CacheSourceVersion>()
    /**
     * 被替换掉的挂载**延迟回收**（第 6 批 🟡3）：旧实现是个无上限集合、且唯一清理点是进程退出，
     * 每次「包内增删改名 / 口令重试 / 源版本变化」都泄漏一代句柄与 cache 副本。
     * 现在：宽限期（给后台 reader 收尾）+ 有界（超过 [com.u707t.panelfm.core.vfs.archive.RetiredArchiveRecycler.DEFAULT_MAX_RETIRED]
     * 代就关最旧的）。当前在用的实例只走 [archives]，永远不经过这里。
     */
    private val retiredArchives = com.u707t.panelfm.core.vfs.archive.RetiredArchiveRecycler<ArchiveVfs>()

    private data class OpeningArchive(
        val version: CacheSourceVersion,
        val passwordFingerprint: String?,
        val result: kotlinx.coroutines.CompletableDeferred<ArchiveVfs>,
    )
    private val openingArchives = ConcurrentHashMap<String, OpeningArchive>()

    val planner = FileOperationPlanner(locator)

    val engine = TransferEngine(
        planner = planner,
        locator = locator,
        resumeStore = resumeDao,
        dispatchers = dispatchers,
        scope = scope,
        interruptScope = scope,
    )

    /** 任务持久化桥（v2.7.0）：引擎状态 → `task_record` 表。 */
    val taskRecords = TaskRecordBridge(taskRecordDao)

    /**
     * 在 [parent] 下取一个不冲突的子目录名（MT 行为：同名自动加 (1)(2)…）。
     * 用于「解压到单独的文件夹」，避免直接覆盖已有目录。
     *
     * 编号插在**扩展名之前**（[com.u707t.panelfm.core.data.numberedChildName]）：
     * 旧实现 `"$baseName ($i)"` 会把 `app.apk` 变成 `app.apk (1)`，产物类型不再被识别
     * （APK 安装器 / 预览 / 解压都按最后一个 `.` 之后判类型）。目录名没有扩展名，仍得到 `dir (1)`。
     */
    suspend fun uniqueChild(parent: com.u707t.panelfm.core.vfs.VfsUri, baseName: String): com.u707t.panelfm.core.vfs.VfsUri {
        val vfs = locator.find(parent) ?: return parent.child(baseName)
        val existing = runCatching { vfs.list(parent).map { it.name }.toSet() }.getOrDefault(emptySet())
        if (baseName !in existing) return parent.child(baseName)
        var i = 1
        while (true) {
            val candidate = com.u707t.panelfm.core.data.numberedChildName(baseName, i)
            if (candidate !in existing) return parent.child(candidate)
            i++
        }
    }

    val browser = BrowserController(this)

    /**
     * 「APKS / XAPK / APKM → APK」：合并分包 + 清单补丁 + 内置测试证书重签（见 core:apk）。
     *
     * 签名材料放 **noBackupFilesDir**：① 放 cache 会被系统清掉，清一次签名就换一次，
     * 装过的包全变成「签名不一致」；② 放 filesDir 会进云备份 —— 私钥跟着备份跑到别的设备上，
     * 既没用也不安全。工作目录放 cache/tmp，转换结束即删。
     */
    val apkConvert = com.u707t.panelfm.core.apk.ApksToApk(
        // 中间产物放 cache/tmp/apkwork（独立子目录：进程被杀后的残留能整体识别并回收）
        workRoot = apkWorkDir,
        signingKeyDir = java.io.File(app.noBackupFilesDir, "apk-signing"),
    )

    /** 本地回收站（删除 → 回收站，可还原） */
    // TrashService 只依赖「URI → 绝对路径」这一步（纯 JVM 可测），生产用 LocalVfs 实现它。
    val trash = TrashService(appDirs) { uri -> localVfs.absolutePath(uri) }

    /** 远程管理：内置只读 HTTP 服务 */
    val remote = RemoteHttpServer(
        locator,
        protectedRoots = listOf(app.filesDir, app.noBackupFilesDir, app.getDatabasePath("panel.db").parentFile!!),
    )

    /** Media3 播放用的统一 VFS 数据源（本地/SFTP/WebDAV/SMB/S3 通吃） */
    @androidx.media3.common.util.UnstableApi
    val vfsDataSourceFactory = VfsDataSourceFactory(locator, app, resolver = { resolveSession(it) })

    init {
        ThumbCache.init(appDirs.thumbsDir)
        // 任务持久化（v2.7.0）：引擎不依赖数据库，由这里注入三个回调。
        // 回调内部全部 runCatching —— 写库失败绝不能影响传输本身。
        engine.onTaskEnqueued = { task -> taskRecords.onEnqueued(task) }
        engine.onTaskStateChanged = { task, state ->
            taskRecords.onStateChanged(task, state)
            // 终态发系统通知（v2.7.0）：后台传完 / 失败时用户可能已经切走，
            // 通知栏是唯一能看到结果的地方。前台服务那条通知会被一并移除，
            // 所以这里必须另发一条（见 TransferDoneNotifier 的 KDoc）。
            //
            // ⚠️ 排除 Cancelled：用户主动点了取消，再弹一条「已取消」通知纯属噪音，
            // 而且固定通知 id 会覆盖掉上一条真正的完成结果。
            if (state.isFinished && state !is com.u707t.panelfm.core.transfer.TaskState.Cancelled &&
                notifyOnTransferDone
            ) {
                com.u707t.panelfm.service.TransferDoneNotifier.notify(app, task.title, state)
            }
        }
        engine.onTaskRemoved = { task -> taskRecords.onRemoved(task) }
        // 「仅 Wi-Fi 下传输」（v2.7.0）：门禁下沉到引擎，覆盖全部 6 条入队路径
        // （跨窗格 / 解压 / 目录对比 / 预览保存 / 失败重试 / 批量），
        // 挂在调用点必然漏掉裸 enqueue。
        engine.enqueueGate = { request ->
            if (transferWifiOnly && com.u707t.panelfm.core.transfer.requiresNetwork(request) &&
                !LocalNetwork.isOnWifi(app, allowVpn = transferAllowVpn)) {
                // A5：写清当前网络类型（VPN 用户不再看到笼统的「不是 Wi-Fi」）
                val kind = LocalNetwork.networkKindLabel(app)
                val vpnHint = if (kind == "VPN" && !transferAllowVpn) {
                    "；可在设置里打开「VPN 下也允许传输」"
                } else {
                    ""
                }
                "已开启「仅 Wi-Fi 传输」：当前网络是 $kind，已取消$vpnHint（可在设置里关闭）"
            } else null
        }
        // 「清空任务列表」才真删记录（自动收场不删，见 onRemoved 的 KDoc）
        engine.onTaskCleared = { task -> taskRecords.onCleared(task) }
        engine.startStateObserver()
        scope.launch {
            var concurrencyApplied = false
            prefs.settings.collect { s ->
                _settings.value = s
                // 「定位此文件」开关：外部收文件时优先定位原文件而不是复制副本。
                // preferLocate 初值是 false（保守），所以这里必须先把真实设置写进去，
                // 再放行「设置已就绪」，否则冷启动首次外部打开会误判。
                incoming.preferLocate = s.locateIncomingOriginal
                settingsReady.complete(Unit)
                // 并发数必须在这里落地：设置页只在「点按钮那一刻」调 updateConcurrency，
                // 冷启动不补这一步的话，用户选的 1/3/4 会在重启后悄悄回到默认 2。
                if (!concurrencyApplied) {
                    concurrencyApplied = true
                    engine.updateConcurrency(s.maxConcurrentTasks)
                }
                // 限速（v2.7.0）：与并发数同理 —— 引擎侧补进每个入队请求，
                // 冷启动不补的话用户设的限速会在重启后失效。
                engine.rateLimitBytesPerSec = s.rateLimitBytesPerSec
                transferWifiOnly = s.transferWifiOnly
                transferAllowVpn = s.transferAllowVpn
                notifyOnTransferDone = s.notifyOnTransferDone
            }
        }
        // 请求已接受不等于已进入前台；同时观察任务和服务真实生命周期。
        scope.launch {
            var failedForBatch = false
            kotlinx.coroutines.flow.combine(
                engine.taskEvents,
                TransferForegroundState.status,
            ) { tasks, status -> tasks to status }.collect { (tasks, _) ->
                val needed = tasks.any { needsTransferForeground(it.state.value) }
                val status = TransferForegroundState.status.value
                when (foregroundAction(needed, status)) {
                    ForegroundAction.Start -> {
                        if (!failedForBatch && !TransferService.start(app)) {
                            failedForBatch = true
                            browser.showStatus("后台传输通知不可用：切到后台后传输可能被系统中断")
                        }
                    }
                    // 只在服务确实 Running 时才停。Starting 阶段停服务会让它没机会
                    // 兑现 5 秒内 startForeground 的系统承诺 → ForegroundServiceDidNotStartInTimeException 崩进程。
                    ForegroundAction.Stop -> TransferService.stop(app)
                    ForegroundAction.Reset -> {
                        failedForBatch = false
                        TransferForegroundState.publish(TransferForegroundStatus.Stopped)
                    }
                    ForegroundAction.None -> Unit
                }
                // 失败 / 超时只提示一次（同一批任务不刷屏）
                if (needed && !failedForBatch &&
                    (status == TransferForegroundStatus.Failed || status == TransferForegroundStatus.TimedOut)
                ) {
                    failedForBatch = true
                    browser.showStatus(
                        if (status == TransferForegroundStatus.TimedOut)
                            "后台传输达到系统时间限制，任务已停止，请回到应用后重试"
                        else "后台传输保障已停止：切到后台后任务可能被系统中断",
                    )
                }
            }
        }
        scope.launch { reloadConnections() }
        // 清理过期断点续传记录（取消/失败留下的记录超过 7 天即丢弃）
        scope.launch {
            runCatching { resumeDao.purgeStale(System.currentTimeMillis() - 7L * 24 * 3600 * 1000) }
        }
        // 任务记录收敛 + 历史清理（v2.7.0；2026-12-22 审计 audit-transfer#1 / audit-editor-data#2）。
        //
        // 修复的问题：进程被杀后行会停在 RUNNING/QUEUED/PAUSED/WAITING，于是
        //  ① 「上次有 N 个任务没有跑完」横幅**每次冷启动都复现**（用户点掉也没用）；
        //  ② 历史区**永久多一条**（30 天清理原来只清终态，非终态永远轮不到）。
        //
        // 顺序刻意是「先清理、后收敛」，两步写在同一个协程里（结果才可预期）：
        //  1) 先按保留期清理（终态按 ended_at、遗留非终态按 started_at，见 purgeFinishedBefore）：
        //     超过保留期的遗留行在这里就被删掉，**根本不会进横幅**（它们的断点记录也早在 7 天前
        //     被 resumeDao 清掉了，再提示「断点已保留」是假话）；
        //  2) 再把**保留期内、且早于本次进程启动**的非终态行降级成 INTERRUPTED，这一批留在内存里当横幅数据。
        //     先清理再收敛的好处：横幅与历史区里出现的行一定还在库里（点开历史能看到），不会「提示了却查不到」。
        //  3) 降级后的行是终态：下一次冷启动 unfinished() 读不到 → 横幅只提示一次；
        //     它们要等到自己的 ended_at/started_at 也超过保留期才被清掉，所以「历史永久多一条」不再增加。
        //
        // 「会不会丢可续传」的答案是**不会**：续传靠目标目录里的 `.part` + ResumeStore 的断点记录
        // （按 source→dest 匹配），与 task_record.status 无关（见 TaskRecordStatus.INTERRUPTED 的 KDoc）。
        // 所以这里只换状态，绝不删行、更不碰断点记录。
        //
        // ⚠️ 提示本身不用 browser.showStatus：那是 snackbar 队列（自动消失、上限 8 条），
        // 这条提示在 init 的协程里发出，时机可能早于浏览器 UI 首次组合，
        // 也可能被同时刻的连接加载 / 路径恢复挤掉。而它是「进程被杀后用户唯一的现场线索」，
        // 丢了等于这个功能没做。改为存进 [unfinishedTasksAtStartup]（StateFlow），由任务页渲染持久横幅。
        scope.launch {
            val retentionCutoff = System.currentTimeMillis() - 30L * 24 * 3600 * 1000
            // 两段各自 runCatching：清理失败（磁盘满 / 库被锁）不能连坐收敛 ——
            // 收敛才是「横幅不再复现」的关键，清理晚一次没有代价。
            runCatching { taskRecordDao.purgeFinishedBefore(retentionCutoff) }
            runCatching {
                val interrupted = taskRecordDao.demoteUnfinishedAtStartup(processStartedAt)
                if (interrupted.isNotEmpty()) {
                    _unfinishedAtStartup.value = interrupted
                    Logx.i("TaskRecord", "unfinished tasks converged at startup: ${interrupted.size}")
                }
            }
        }
        // 回收站自动清理：启动 5 秒后在后台跑一次（幂等；没有过期条目时几乎零成本）。
        // 不放在主线程：统计容量要遍历索引，大回收站可能几十毫秒。
        //
        // 必须读 prefs.settings.first()，不能读 _settings.value：后者是内存镜像，冷启动
        // 5 秒内可能还停在默认值 (0,0)，那会让「保留 N 天」这一次启动**静默失效**。
        scope.launch {
            kotlinx.coroutines.delay(5_000)
            runCatching {
                val s = prefs.settings.first()
                val (removed, freed) = trash.autoPurge(s.trashRetentionDays, s.trashMaxBytes)
                if (removed > 0) {
                    Logx.i("Trash", "auto purge $removed item(s), freed ${com.u707t.panelfm.core.common.Fmt.size(freed)}")
                }
            }
            // 顺带清掉上次转换 / 导出被中断留下的临时产物（进程被杀时 finally 不会执行）。
            // 只删 24 小时前的：正在跑的转换绝不能碰。
            runCatching {
                val cutoff = System.currentTimeMillis() - 24L * 3600 * 1000
                fun sweep(dir: String, vararg prefixes: String) {
                    java.io.File(dir).listFiles()?.forEach { f ->
                        if (prefixes.any { f.name.startsWith(it) } && f.lastModified() < cutoff) {
                            // 不跟随符号链接：残留目录里如果有链接，别顺着删到用户目录去
                            runCatching { f.deleteTreeNoFollow() }
                        }
                    }
                }
                sweep(appDirs.tmpDir, "convert-", "apk-convert-")
                sweep(appDirs.cacheDir, "panelfm-export-")
                // 压缩包整包缓存（v2.7.6，审计 🟡12）：单独目录 + 3 天窗口，避免只增不减
                runCatching { sweepStaleFiles(java.io.File(appDirs.tmpDir, "archives")) }
                // 长操作工作目录（整包重写 / 压缩 / APK 转换）的残留回收：只清「本进程启动前」的，
                // keep 跳过正在用的目标。放在这个一次性后台协程里跑（主线程只做过 mkdirs）
                runCatching { sweepWorkDirs() }
            }
        }
        // 定期回收空闲网络会话
        scope.launch {
            while (true) {
                kotlinx.coroutines.delay(60_000)
                runCatching { registry.closeIdle() }
            }
        }
    }

    suspend fun reloadConnections() {
        val list = withContext(Dispatchers.IO) { connectionDao.all() }
        _connections.value = list
    }

    fun connectionOf(id: Long?): ConnectionConfig? = id?.let { cid -> connections.value.firstOrNull { it.id == cid } }

    fun connectionByAuthority(scheme: String, authority: String): ConnectionConfig? =
        connections.value.singleOrNull { it.scheme == scheme && "${it.host}:${it.port}" == authority }

    /**
     * 由一个 VFS URI 反查它属于哪个连接配置。
     *
     * 三级匹配，覆盖所有 URI 形态：
     *  1. `?c=<connectionId>`（最精确，支持同主机多账号）；
     *  2. `authority == host:port`（WebDAV / SFTP / FTP / SMB）；
     *  3. S3 的 authority 是 **bucket 名**，不是 host:port —— 先按连接的默认 bucket 匹配，
     *     只有一个 S3 连接时直接采用它。
     */
    fun connectionForUri(uri: com.u707t.panelfm.core.vfs.VfsUri): ConnectionConfig? =
        connectionConfigForUri(connections.value, uri)

    /**
     * 在当前**活着**的会话里找 URI 所属的 VFS。
     *
     * 为什么要有这条：`mounted` 表只是历史缓存（会话被空闲回收 / 断开后不会自动清理），
     * 单靠它会返回一个已经死掉的实例；而 URI 丢了 `?c=` 时（历史书签、旧路径记录、
     * 解析层丢掉 query）又没法用连接号定位。这里直接以「注册表里真实存在的会话」为准。
     */
    fun liveSessionFor(uri: com.u707t.panelfm.core.vfs.VfsUri): com.u707t.panelfm.core.vfs.VirtualFileSystem? =
        connectionForUri(uri)?.let { registry.peek(it) }

    /**
     * 解析 URI 所属会话；**找不到时自动重连一次**。
     *
     * 这是「存储会话不可用（请重新打开该存储）」的正解：把「请用户手动重开存储」
     * 变成「应用自己重连」。重连失败才把原因交给上层展示。
     */
    suspend fun resolveSession(uri: com.u707t.panelfm.core.vfs.VfsUri): com.u707t.panelfm.core.vfs.VirtualFileSystem? {
        locator.find(uri)?.let { return it }
        liveSessionFor(uri)?.let { return it }
        val config = connectionForUri(uri) ?: return null
        return runCatching {
            openConnection(config)
            locator.find(uri) ?: liveSessionFor(uri)
        }.getOrNull()
    }

    /** 打开（或复用）一个网络连接，返回可用的 VFS 实例；secretOverride 用于「测试连接」尚未落库的口令 */
    suspend fun openConnection(
        config: ConnectionConfig,
        secretOverride: String? = null,
    ): com.u707t.panelfm.core.vfs.VirtualFileSystem {
        val ticket = connectionIntents.begin(config.id)
        val secret = secretOverride
            ?: withContext(Dispatchers.IO) { secretStore.get(connectionDao.secretRef(config.id)) }
        val lease = registry.acquire(config, secret)
        val vfs = lease.use()
        // 第 8 批 🔵3：先连接、成功后才登记。旧实现在 connect() 之前就把租约登记进 heldLeases ——
        // 连接失败后该会话仍被当作「App 正在引用」持有（refs≥1，空闲回收器永不回收），
        // mounted 也指向一个从未连接成功的实例；账实不符。
        try {
            vfs.connect()
        } catch (t: Throwable) {
            runCatching { lease.close() }
            throw t
        }
        var published = false
        connectionIntents.publish(ticket) {
            if (registry.activate(config, lease)) {
                val key = heldConnectionKey(config)
                heldLeases.entries.filter { it.key.startsWith("${config.id}|") && it.key != key }.forEach { old ->
                    if (heldLeases.remove(old.key, old.value)) old.value.close()
                    mounted.remove(old.key)
                }
                heldLeases.put(key, lease)?.close()
                mounted[key] = vfs
                published = true
            }
        }
        if (!published) {
            lease.close()
            throw com.u707t.panelfm.core.vfs.VfsException.Network(
                com.u707t.panelfm.core.vfs.VfsException.Network.Kind.DISCONNECTED,
                "连接请求已被更新或取消，请重新打开",
            )
        }
        withContext(Dispatchers.IO) { connectionDao.touch(config.id) }
        return vfs
    }

    /**
     * 测试未保存的连接配置：lease 只覆盖 connect + list 生命周期，
     * 不写入 mounted/heldLeases，也不 touch connection 表。
     */
    suspend fun testConnection(config: ConnectionConfig, secretOverride: String?): Int {
        val secret = secretOverride
        val lease = registry.acquire(config, secret)
        try {
            val vfs = lease.use()
            vfs.connect()
            val uri = com.u707t.panelfm.core.vfs.VfsUri.of(
                config.scheme,
                "${config.host}:${config.port}",
                config.openPath,
            )
            return withContext(dispatchers.vfs) { vfs.list(uri).size }
        } finally {
            lease.close()
        }
    }

    /** 断开单个连接（侧边栏「断开」/ 删除连接）：释放租约、摘掉挂载表并立即关闭会话 */
    fun disconnectConnection(config: ConnectionConfig) {
        val activation = connectionIntents.disconnect(config.id) {
            val token = registry.activationToken(config)
            heldLeases.remove(heldConnectionKey(config))?.close()
            mounted.remove(heldConnectionKey(config))
            token
        }
        scope.launch { registry.closeConnection(config, activation) }
    }

    /** 只撤销本次观察到的会话；之后新开的会话不受异步清理影响。 */
    fun disconnectAll() {
        val activations = connectionIntents.disconnectAll {
            val snapshot = connections.value.map { it to registry.activationToken(it) }
            heldLeases.keys.toList().forEach { key -> heldLeases.remove(key)?.close() }
            mounted.clear()
            snapshot
        }
        scope.launch { activations.forEach { (config, token) -> registry.closeConnection(config, token) } }
    }

    fun mountedOf(key: String): com.u707t.panelfm.core.vfs.VirtualFileSystem? = mounted[key]

    /**
     * 生成「属于某连接」的 URI：统一在这里补 `?c=<connectionId>`。
     *
     * 为什么必须收敛到一处：会话隔离（`VfsUri.sameMount`、书签 / 最近路径 / 同步路径等入口）
     * 全都依赖 URI 上带着连接号。旧实现只有两个地方手工拼 `"c=${'$'}{config.id}"`，
     * 其余入口（书签、最近路径、同步、返回上级）都不带 —— 于是同主机不同账号会被
     * `sameMount` 判成同一挂载点，`isInside` 误报「目标在源内部」直接拒绝操作。
     */
    fun uriForConnection(
        config: com.u707t.panelfm.core.model.ConnectionConfig,
        path: String = config.openPath,
    ): com.u707t.panelfm.core.vfs.VfsUri = connectionUri(config, path)

    fun archiveOf(hostUri: String): ArchiveVfs? = archives[hostUri]
        ?: runCatching { archives[com.u707t.panelfm.core.vfs.VfsUri.parse(hostUri).toString()] }.getOrNull()

    private suspend fun archiveSourceVersion(
        host: com.u707t.panelfm.core.vfs.VfsUri,
    ): CacheSourceVersion = withContext(Dispatchers.IO) {
        if (host.scheme == "local") {
            val file = runCatching { java.io.File(localVfs.absolutePath(host)) }.getOrNull()
            if (file?.isFile == true) CacheSourceVersion(file.length(), file.lastModified())
            else CacheSourceVersion()
        } else {
            val vfs = locator.find(host) ?: return@withContext CacheSourceVersion()
            runCatching { vfs.stat(host) }.getOrNull()?.let {
                CacheSourceVersion(
                    size = it.size,
                    lastModified = it.lastModified,
                    etag = it.etag,
                )
            } ?: CacheSourceVersion()
        }
    }

    /**
     * 挂载压缩包：本地文件直接随机访问；远程文件先下载到 cache（zip 才支持随机访问，7z/tar 顺序读）。
     * 归档复用必须通过源版本校验；未知版本每次都视为新版本，不能无条件复用旧句柄。
     */
    suspend fun openArchive(
        host: com.u707t.panelfm.core.vfs.VfsUri,
        onProgress: com.u707t.panelfm.core.vfs.ProgressCallback? = null,
        password: String? = null,
    ): ArchiveVfs {
        val key = host.toString()
        val sourceVersion = archiveSourceVersion(host)
        archives[key]?.let { cached ->
            val cachedVersion = archiveVersions[key]
            if (sourceVersion.isReliable && cachedVersion == sourceVersion &&
                (password == null || cached.password == password)
            ) return cached
        }
        val mine = OpeningArchive(
            version = sourceVersion,
            passwordFingerprint = password?.let(::secretFingerprint),
            result = kotlinx.coroutines.CompletableDeferred(),
        )
        val inflight = openingArchives.putIfAbsent(key, mine)
        if (inflight != null) {
            if (!archivePasswordsCompatible(password, inflight.passwordFingerprint) ||
                !archiveVersionsCompatible(sourceVersion, inflight.version)
            ) {
                // 在途挂载与本次请求不兼容（口令不同 / 源已变）：等它收尾后重试。
                // 失败可以吞掉（由重试路径给出真实错误），取消必须透传。
                awaitIgnoringFailure(inflight.result)
                return openArchive(host, onProgress, password)
            }
            val result = inflight.result.await()
            // A replacement can happen while the older download is in flight. Do not hand its
            // mounted index to a caller that already observed a different reliable version.
            val currentVersion = archiveSourceVersion(host)
            if (!archiveVersionsCompatible(currentVersion, inflight.version)) {
                return openArchive(host, onProgress, password)
            }
            return result
        }
        try {
            // Do not close the prior mount: background decompression/readers may still hold it.
            forgetArchive(key)
            val vfs = openArchiveInner(host, onProgress, password)
            mine.result.complete(vfs)
            // 宽限期到了再回收上一代（第 6 批 🟡3）：挂在 scope 上做定时清理，
            // 用 NonCancellable 兜住 —— scope 被取消时若跳过这一步，句柄就再没人关。
            if (retiredArchives.size > 0) {
                scope.launch {
                    kotlinx.coroutines.delay(com.u707t.panelfm.core.vfs.archive.RetiredArchiveRecycler.DEFAULT_GRACE_MILLIS)
                    withContext(kotlinx.coroutines.NonCancellable) { retiredArchives.sweep() }
                }
            }
            return vfs
        } catch (t: Throwable) {
            mine.result.completeExceptionally(t)
            throw t
        } finally {
            openingArchives.remove(key, mine)
        }
    }

    private suspend fun awaitIgnoringFailure(result: kotlinx.coroutines.Deferred<ArchiveVfs>) {
        try {
            result.await()
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (_: Throwable) {
            // 在途挂载失败：由本次调用的重试路径重建并给出真实错误。
        }
    }

    private suspend fun openArchiveInner(
        host: com.u707t.panelfm.core.vfs.VfsUri,
        onProgress: com.u707t.panelfm.core.vfs.ProgressCallback?,
        password: String?,
    ): ArchiveVfs {
        val kind = ArchiveVfs.ArchiveKind.ofFileName(host.name)
            ?: throw com.u707t.panelfm.core.vfs.VfsException.Unsupported("不支持的压缩格式：${host.name}")
        val prepared = withContext(Dispatchers.IO) {
            if (host.scheme == "local") {
                val path = localVfs.absolutePath(host)
                val file = java.io.File(path)
                file to if (file.isFile) CacheSourceVersion(file.length(), file.lastModified()) else CacheSourceVersion()
            } else {
                val vfs = locator.find(host)
                    ?: throw com.u707t.panelfm.core.vfs.VfsException.Unsupported("会话不可用")
                val meta = vfs.stat(host)
                val version = CacheSourceVersion(meta.size, meta.lastModified, meta.etag)
                // The source version is part of the filename. Unknown versions get a unique key,
                // so a failed/partial download can never be mistaken for a later cache hit.
                val prefix = host.toString().hashCode().toString(16)
                val name = "arc-$prefix-${version.cacheKey(host.toString())}-${host.name}"
                // v2.7.6（审计 🟡12）：远端压缩包的整包副本单独放 `cache/tmp/archives/`。
                // 旧实现直接落在 cache/tmp 根下、文件名带源版本，源一变化就生成新副本而旧副本
                // 永不删除（一个 2 GB 的包在应用内改 3 次 ≈ 8 GB 只能靠系统清缓存）。
                // 下载前扫一次超龄副本（保留本次目标）；3 天窗口避开仍被后台 reader 持有的包。
                val archiveCacheDir = java.io.File(appDirs.tmpDir, "archives").apply { runCatching { mkdirs() } }
                val tmp = java.io.File(archiveCacheDir, name)
                val expected = meta.size.takeIf { it >= 0L }
                if (!tmp.isFile || (expected != null && tmp.length() != expected)) {
                    runCatching { sweepStaleFiles(archiveCacheDir, keep = tmp) }
                    writeAtomically(tmp, expectedLength = expected) { out ->
                        val reader = vfs.openRead(host)
                        try {
                            reader.copyTo(out) { done -> onProgress?.onProgress(done, meta.size) }
                        } finally {
                            runCatching { reader.close() }
                        }
                    }
                }
                tmp to version
            }
        }
        val local = prepared.first
        val sourceVersion = prepared.second
        val vfs = ArchiveVfs(host, kind, local, env, password)
        try {
            vfs.connect()
        } catch (t: Throwable) {
            // connect() may have opened ZIP/7z/native resources before rejecting a bad archive.
            runCatching { vfs.close() }
            throw t
        }
        val key = host.toString()
        archives[key] = vfs
        archiveVersions[key] = sourceVersion
        return vfs
    }

    fun forgetArchive(host: String) {
        val key = runCatching { com.u707t.panelfm.core.vfs.VfsUri.parse(host).toString() }.getOrDefault(host)
        archives.remove(key)?.let {
            archiveVersions.remove(key)
            // 只是「退役」，不能立刻 close：后台 reader 可能还在读（第 6 批 🟡3）
            retiredArchives.retire(it)
            // 退役时顺手做一次时间判定，避免宽限期已过的旧代一直挂着
            retiredArchives.sweep()
        }
    }

    /** 保存口令；返回 false = 写入失败（UI 必须提示，不能假装保存成功） */
    suspend fun saveSecret(configId: Long, secret: String?): Boolean =
        withContext(Dispatchers.IO) { secretStore.put(connectionDao.secretRef(configId), secret) }

    /**
     * 读取口令。内部会查 secret_ref 并做 Keystore 解密，**必须**离开主线程：
     * 编辑页的加载与保存都调用它，调用方本身已在协程里。
     */
    suspend fun loadSecret(configId: Long): String? =
        withContext(Dispatchers.IO) { secretStore.get(connectionDao.secretRef(configId)) }

    fun close() {
        runCatching { remote.stop() }
        disconnectAll()
        archives.values.toList().forEach { runCatching { it.close() } }
        retiredArchives.closeAll()
        archives.clear()
        archiveVersions.clear()
        Logx.i("AppContainer", "closed")
    }

    companion object {
        /**
         * 清理断点残片时等目标目录锁的上限（审计 🟡）。
         *
         * 活跃传输会长时间持有目标目录锁（直到这个文件传完 / 用户取消），无上限等待会让
         * 「删除记录」按钮看起来完全没反应。2s 足够覆盖正常的一轮删除，又不会让界面卡住。
         */
        private const val ResumePartLockTimeoutMs = 2_000L
    }
}
