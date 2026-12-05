package com.u707t.panelfm.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import com.u707t.panelfm.MainActivity
import com.u707t.panelfm.PanelApp
import com.u707t.panelfm.core.common.Fmt
import com.u707t.panelfm.core.common.Logx
import com.u707t.panelfm.core.transfer.TaskState
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * 传输前台服务（M9）：
 *  - 有任务在跑时把 App 提升到前台（dataSync），通知栏显示进度/速率/当前文件
 *  - 任务全部结束或取消后自动降级退出
 *  - 纯本地实现，不引入 WorkManager / 任何统计 SDK
 *
 * ## 硬约束（v2.7.4 真机崩溃的根因）
 *
 * `startForegroundService()` 之后，系统只给 **5 秒** 调 `startForeground()`。
 * 超时或「服务被 stop 掉了但从未进前台」都会抛
 * `ForegroundServiceDidNotStartInTimeException`，而它是 **RemoteServiceException**，
 * 由系统在 ActivityThread 主线程抛出 —— 应用直接崩，没有任何 catch 机会。
 *
 * 因此本类所有「收场」路径都必须先确认已经进过前台（见 [enterForeground]）：
 *  - 任务在服务起来之前就结束（毫秒级失败/取消，最常见）→ 仍先进前台再 stopSelf；
 *  - 外部（AppContainer）在 Starting 阶段不得 stopService —— 由
 *    [foregroundAction] 保证，这里只负责自己收场。
 */
class TransferService : Service() {

    /**
     * 服务级异常兜底：SupervisorJob 只隔离子协程，**不阻止**未捕获异常上抛到主线程默认处理器。
     * 这里是独立 scope（v2.0.19 只给 AppContainer 加过 handler），漏掉就是后台传输时崩溃/通知冻住。
     */
    private val crashGuard = CoroutineExceptionHandler { _, e ->
        Logx.e("TransferService", "uncaught in service scope: ${e.message}", e)
    }
    private val scope = CoroutineScope(SupervisorJob() + crashGuard + Dispatchers.Main.immediate)
    private var collectJob: Job? = null
    @Volatile private var timeoutHandled = false

    /**
     * 是否已经成功调用过 `startForeground()`。
     *
     * 这个标记决定「能不能安全收场」：为 false 时直接 stopSelf() 会踩 5 秒硬约束。
     * 由 [enterForeground] 置位，只在主线程读写。
     */
    private var foregrounded = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        val container = (application as PanelApp).container
        collectJob = scope.launch {
            // 用 taskEvents：任务状态（进度 / 暂停 / 冲突 / 完成）变化时都要刷新通知与前台状态
            container.engine.taskEvents.collectLatest { tasks ->
                val active = tasks.filter { needsTransferForeground(it.state.value) }
                if (active.isEmpty()) {
                    // ⚠️ 这条分支可能就是「首次回调」：任务在服务起来前已经全部结束
                    // （例如一次只复制 1 项、立刻失败）。此时服务是被 startForegroundService()
                    // 拉起来的，**必须先把前台兑现**再退出，否则系统判「5 秒内没进前台」并崩进程。
                    if (!foregrounded) enterForeground(pendingNotification())
                    stopForegroundCompat()
                    TransferForegroundState.publish(TransferForegroundStatus.Stopped)
                    stopSelf()
                    return@collectLatest
                }
                val first = active.first()
                val state = first.state.value
                val text = when (state) {
                    is TaskState.Running ->
                        "${state.currentName} · ${Fmt.transferred(state.doneBytes, state.totalBytes)} · ${Fmt.speed(state.speedBps)}"
                    is TaskState.Paused -> "已暂停"
                    is TaskState.WaitingConflict -> "等待冲突处理"
                    is TaskState.Cancelling -> "正在取消操作…"
                    else -> first.title
                }
                val progress = when (state) {
                    is TaskState.Running -> if (state.totalBytes > 0) ((state.doneBytes * 100) / state.totalBytes).toInt() else 0
                    else -> 0
                }
                val notification = buildNotification(
                    title = if (active.size > 1) "${first.title}（共 ${active.size} 个任务）" else first.title,
                    text = text,
                    progress = progress,
                    indeterminate = progress <= 0,
                )
                enterForeground(notification)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannel()
        val container = (application as PanelApp).container
        // 走到这里说明系统已受理 startForegroundService，5 秒倒计时已经开始。
        // 无论还有没有任务，都必须先兑现 startForeground，然后再决定是否收场 ——
        // 任务可能在 onCreate 的收集器里就已经结束（毫秒级失败 / 取消），
        // 此时直接 stopSelf 会留下「从未进前台」的记录，系统照样抛异常崩进程。
        // 已进过前台就不再重复调用（onCreate 的收集器可能先跑完并已 stopSelf）。
        if (!foregrounded && !enterForeground(pendingNotification())) {
            stopSelf()
            return START_NOT_STICKY
        }
        val stillNeeded = container.engine.tasks.value.any { needsTransferForeground(it.state.value) }
        if (!stillNeeded) {
            // 已经兑现过前台承诺，现在可以安全退出，不留「准备中」僵尸通知。
            stopForegroundCompat()
            TransferForegroundState.publish(TransferForegroundStatus.Stopped)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    /**
     * 唯一的前台入口：成功置 [foregrounded] 并广播 Running；失败广播 Failed 并自行收场。
     *
     * @return false = 没能进入前台（调用方必须停止服务，不能继续裸跑）
     */
    private fun enterForeground(notification: Notification): Boolean {
        val started = runCatching {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        }.recoverCatching { e ->
            // 带 type 的重载在某些 ROM 上会因权限/类型校验抛异常；退回两参重载再试一次。
            // 这里必须尽量成功：startForeground 抛异常 = 服务从未进前台 = 5 秒后系统照样崩进程。
            Logx.w("TransferService", "typed startForeground failed (${e.message}), retrying without type")
            startForeground(NOTIFICATION_ID, notification)
        }.onFailure { Logx.w("TransferService", "startForeground failed: ${it.message}") }
            .isSuccess
        if (started) {
            foregrounded = true
            if (!timeoutHandled) TransferForegroundState.publish(TransferForegroundStatus.Running)
        } else {
            TransferForegroundState.publish(TransferForegroundStatus.Failed)
            stopSelf()
        }
        return started
    }

    /** 进前台用的占位通知（还没拿到任何任务信息时）。 */
    private fun pendingNotification(): Notification =
        buildNotification("PanelFM", "传输任务准备中…", 0, indeterminate = true)

    private fun stopForegroundCompat() {
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
    }

    private fun buildNotification(title: String, text: String, progress: Int, indeterminate: Boolean): Notification {
        // 点通知回到 App（旧实现没有 contentIntent：点通知毫无反应，用户以为卡死）
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
        if (indeterminate) {
            builder.setProgress(0, 0, true)
        } else {
            builder.setProgress(100, progress.coerceIn(0, 100), false)
        }
        return builder.build()
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "传输任务", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "后台文件传输进度"
                    setShowBadge(false)
                }
            )
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    override fun onTimeout(startId: Int) {
        stopForTimeout(startId)
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    override fun onTimeout(startId: Int, fgsType: Int) {
        if (fgsType and android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC != 0) {
            stopForTimeout(startId)
        }
    }

    private fun stopForTimeout(startId: Int) {
        if (timeoutHandled) return
        timeoutHandled = true
        TransferForegroundState.publish(TransferForegroundStatus.TimedOut)
        Logx.w("TransferService", "dataSync foreground-service time limit reached; cancelling active transfers")
        runCatching {
            (application as PanelApp).container.engine.tasks.value
                .filter { needsTransferForeground(it.state.value) }
                .forEach { it.cancel() }
        }.onFailure { Logx.e("TransferService", "cancel after FGS timeout failed: ${it.message}", it) }
        stopForegroundCompat()
        stopSelf(startId)
    }

    override fun onDestroy() {
        collectJob?.cancel()
        // 异常销毁 / 用户 stopService 时通知不一定被系统立刻清掉：显式移除
        stopForegroundCompat()
        scope.cancel()
        if (TransferForegroundState.status.value !in setOf(
                TransferForegroundStatus.Failed,
                TransferForegroundStatus.TimedOut,
            )
        ) TransferForegroundState.publish(TransferForegroundStatus.Stopped)
        Logx.i("TransferService", "onDestroy")
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "panelfm.transfer"
        private const val NOTIFICATION_ID = 1001

        /** `startForegroundService()` 后系统给的硬期限（5 秒）留 1 秒余量。 */
        private const val START_WATCHDOG_MS = 4_000L

        private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

        /**
         * 启动批次号：每次 [start] 自增。
         *
         * 看门狗是延迟 4 秒执行的，如果上一批的看门狗在「下一批刚进入 Starting」时醒来，
         * 它会误判这一批超时（把状态打成 Failed，导致本批不再重试）。带上批次号后，
         * 过期的看门狗只做一件事：什么都不做。
         */
        @Volatile private var startGeneration = 0L

        /**
         * 请求进入前台。
         *
         * @return false = 请求被系统拒绝（Android 12+ 后台启动限制 / 权限缺失），
         *   调用方必须提示「切后台可能被中断」。
         */
        fun start(context: Context): Boolean = runCatching {
            val generation = ++startGeneration
            TransferForegroundState.publish(TransferForegroundStatus.Starting)
            context.startForegroundService(Intent(context, TransferService::class.java))
            // 看门狗：服务若始终没起来（进程被杀 / 系统静默拒绝），状态会永远停在 Starting，
            // 调用方就再也不会重试 start。4 秒后仍未 Running 就判 Failed，让下一批任务重新尝试。
            mainHandler.postDelayed({
                if (generation != startGeneration) return@postDelayed // 过期看门狗
                if (TransferForegroundState.status.value == TransferForegroundStatus.Starting) {
                    Logx.w("TransferService", "service did not reach foreground within ${START_WATCHDOG_MS}ms")
                    TransferForegroundState.publish(TransferForegroundStatus.Failed)
                }
            }, START_WATCHDOG_MS)
            true // request accepted only; observe TransferForegroundState.status for Running/Failed.
        }.onFailure {
            TransferForegroundState.publish(TransferForegroundStatus.Failed)
            Logx.e("TransferService", "startForegroundService failed: ${it.message}", it)
        }.getOrDefault(false)

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, TransferService::class.java)) }
        }
    }
}
