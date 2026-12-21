package com.u707t.panelfm

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.core.view.WindowCompat
import com.u707t.panelfm.core.data.ThemeMode
import com.u707t.panelfm.core.ui.MtViewConfiguration
import com.u707t.panelfm.core.ui.PanelTheme
import com.u707t.panelfm.core.ui.fontScaleFactor
import com.u707t.panelfm.ui.AppRoot
import com.u707t.panelfm.ui.browser.PaneSide
import com.u707t.panelfm.ui.browser.persistTabsNow
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : ComponentActivity() {

    companion object {
        /**
         * 「点传输结果通知回到任务页」（v2.7.0）。
         *
         * 用 extra 而不是另开一个 Activity / deep link：应用只有一个 Activity，
         * 一个布尔 extra 就够，且不会在返回栈里多出一层。
         */
        const val EXTRA_OPEN_TASKS = "com.u707t.panelfm.extra.OPEN_TASKS"

        /**
         * 「继续安装」通知回到前台时要拉起的系统安装确认 Intent（见 `InstallResultReceiver`）。
         *
         * 为什么绕经 Activity 而不是让通知的 PendingIntent 直接指向系统安装界面：
         * 后台启动限制同样作用于通知里的 Activity PendingIntent，部分 OEM 直接丢弃；
         * 而「用户点了通知」时本 Activity 一定有前台启动许可，由它 `startActivity` 最稳。
         */
        const val EXTRA_INSTALL_CONFIRM = "com.u707t.panelfm.extra.INSTALL_CONFIRM"

        /**
         * `onStop` 里等标签页落库的上限（审计 🟡5 / P2-3）。
         *
         * 正常写两个小事务是毫秒级；**不能设太长**：`onStop` 阻塞的是主线程，而输入分发的
         * ANR 窗口是 5 s —— 3 s 只剩 2 s 余量，再叠加 `persistPaths()` 与系统回调就危险了。
         * 1.2 s 足够正常写入完成；超时就放弃等待并记一条 CrashLog（写入在后台线程继续）。
         */
        private const val TABS_PERSIST_TIMEOUT_MS = 1_200L

        /** 冷启动等「设置首读完成」的上限：超时按当前（保守）值继续，不把用户卡在启动画面。 */
        private const val SETTINGS_READY_TIMEOUT_MS = 1_500L

        /**
         * 冷/热启动共用的「外部文件」接收队列（2026-12-22 审计 🔵）。
         *
         * 放在 companion（进程级）而不是 Activity 字段：配置变化导致重建时队列与消费者都还在，
         * 排队中的 intent 不会被丢掉；消费者只捕获 `container`（应用级对象），
         * 不会把已销毁的 Activity 实例钉在内存里。
         */
        private val incomingQueue = Channel<QueuedIncoming>(Channel.UNLIMITED)

        /** 入队序号：只用于日志与「按接受顺序处理」的可观测性。 */
        private val incomingSeq = AtomicInteger(0)

        /** 上一条已入队的 intent 实例（重复投递保护，见 [enqueueIncoming]）。 */
        @Volatile
        private var lastQueuedIntent: Intent? = null

        /** 唯一的接收消费者；`null` / 已结束表示需要重新拉起。 */
        @Volatile
        private var incomingConsumer: Job? = null

        /** 一条排队中的外部文件请求。 */
        private class QueuedIncoming(val seq: Int, val intent: Intent, val resumePersisted: Boolean)
    }

    private val container: AppContainer
        get() = (application as PanelApp).container

    override fun onStop() {
        super.onStop()
        // 退到后台（home / 最近任务）时兜底保存双列路径。
        // 默认退出方式是 moveTaskToBack（Activity 不销毁、composition 不 dispose），
        // 没有这个钩子就只能靠「导航后的防抖保存」——加上它双保险。
        runCatching { container.browser.persistPaths() }
        // 标签页**同步**落库（v2.7.0）：onStop 之后进程随时可能被杀，
        // persistPaths 里的两层 launch 在后台回收前几乎跑不完，
        // 「恢复上次的标签页」会在最常见的「切后台被回收」路径上丢最后一次改动。
        persistTabsOnStop()
    }

    /**
     * 把「标签页同步落库」挪到一个专用线程，并给主线程一个**硬上限**（审计 🟡5）。
     *
     * 旧实现直接在主线程连调两次 `persistTabsNow`：那里面是同步 SQLite 事务
     * （`TabSessionDao.replacePane`），后台传输正在写 `task_record` 时主线程要等锁；
     * 失败又被 `runCatching{}.onFailure{ Logx.w }` 吞掉 —— release 包没有 logcat，
     * 结果是「标签恢复既不成功，也没有任何痕迹」。
     *
     * 为什么不用 `runBlocking { withTimeoutOrNull(1200) { … } }`：`persistTabsNow` 是阻塞调用，
     * 里面没有任何挂起点，超时取消只能在它**返回之后**才生效，等于没设上限。
     * 用独立线程 + `join(超时)` 才真的能限住主线程的等待时间；
     * 超时后写入继续在后台线程跑完（它自己是独立事务，不会写坏库）。
     *
     * 读取 Compose 状态 / 控制器内存表的动作在这个线程上也是安全的：主线程此刻正阻塞在
     * `join()` 里，没有并发修改；`ScrollMemory` 只被读。
     */
    private fun persistTabsOnStop() {
        val startedAt = android.os.SystemClock.elapsedRealtime()
        val worker = Thread(
            {
                runCatching {
                    container.browser.persistTabsNow(PaneSide.LEFT)
                    container.browser.persistTabsNow(PaneSide.RIGHT)
                }.onFailure { e ->
                    // 取消不是失败：只跳过上报，**不要**在这里重新抛出 ——
                    // 抛出会从 Thread.run 逃出去，Android 会当成未捕获异常直接杀进程。
                    if (e !is kotlinx.coroutines.CancellationException) {
                        recordTabsPersistFailure(e, android.os.SystemClock.elapsedRealtime() - startedAt)
                    }
                }
            },
            "panelfm-persist-tabs",
        ).apply { isDaemon = true }
        worker.start()
        try {
            worker.join(TABS_PERSIST_TIMEOUT_MS)
        } catch (e: InterruptedException) {
            // 主线程被中断：保留中断标记，交给调用方（这里不再等）
            Thread.currentThread().interrupt()
        }
        if (worker.isAlive) {
            recordTabsPersistFailure(
                IllegalStateException(
                    "persistTabsNow 超过 ${TABS_PERSIST_TIMEOUT_MS}ms 未完成（数据库被后台传输占用？）",
                ),
                android.os.SystemClock.elapsedRealtime() - startedAt,
            )
        }
    }

    /**
     * 落库失败要**可见**：写一条崩溃日志（设置 → 关于 → 崩溃日志 里能复制出来），
     * 同时留一行 logcat 供开发期排查。`CrashLog.record` 自己吞掉写文件异常。
     */
    private fun recordTabsPersistFailure(e: Throwable, elapsedMs: Long) {
        runCatching { com.u707t.panelfm.core.common.Logx.w("MainActivity", "persist tabs on stop failed: ${e.message}") }
        runCatching {
            com.u707t.panelfm.core.common.CrashLog.record(
                tag = "tabs",
                throwable = e,
                thread = Thread.currentThread().name,
                extra = "onStop 标签页落库失败/超时，耗时 ${elapsedMs}ms",
            )
        }
    }

    /**
     * 把外部「打开方式 / 分享」的 intent 入队（2026-12-22 审计 🔵）。
     *
     * ## 修的是什么
     *
     * 冷启动路径本来就是对的：`container.scope.launch { 等设置 → handle(intent) }`，跑在 IO 线程。
     * 但**热路径**（应用已在运行时收到「打开方式 / 分享」）直接在 `onNewIntent` 里同步调用
     * `container.incoming.handle(intent)`：主线程上做 `SharedPreferences.commit()` 同步落盘、
     * ContentResolver 查询、文件拷贝准备。provider 慢一点（SMB / 网盘 / 云相册）就顶着 5 s 的
     * 输入分发 ANR 窗口。现在两条路径合成一条：主线程只入队，真正的处理在 `container.scope` 上串行执行。
     *
     * ## 为什么不「每次 onNewIntent 起一个协程」
     *
     * 1. **顺序**：连点两次「打开 / 分享」（A 再 B）必须按接受顺序处理。接收器的代际判定
     *    （`IncomingFileReceiver.generation`）以「接受顺序」为准：后接受的那次会取消前一次。
     *    并发 launch 不保证顺序，可能出现「旧的顶掉新的」。
     * 2. **不丢**：`Channel.UNLIMITED` + 单消费者，Activity 重建也不会把排队中的 intent 抛掉。
     *
     * ## 重复投递保护
     *
     * 同一个 Intent **实例**只入队一次：Activity 因配置变化重建后，`onCreate` 会再次拿到
     * `getIntent()`（就是上次 `setIntent` 的那个实例），不拦就会把同一个文件再收一遍
     * （多出一份 `a (1).pdf`，还白费一次拷贝）。用户重新点一次「打开方式」给的是**新实例**，
     * 属于新请求，照常处理。
     */
    private fun enqueueIncoming(container: AppContainer, intent: Intent, resumePersisted: Boolean) {
        if (lastQueuedIntent === intent) {
            runCatching {
                com.u707t.panelfm.core.common.Logx.d(
                    "MainActivity",
                    "duplicate incoming intent ignored（Activity 重建后重复投递的同一个实例）",
                )
            }
            return
        }
        lastQueuedIntent = intent
        val seq = incomingSeq.incrementAndGet()
        if (incomingQueue.trySend(QueuedIncoming(seq, intent, resumePersisted)).isFailure) {
            // 队列理论上不会失败（UNLIMITED，且从不 close）。真失败就留痕，绝不静默吞掉用户文件。
            runCatching {
                com.u707t.panelfm.core.common.CrashLog.record(
                    tag = "incoming",
                    throwable = IllegalStateException("接收队列不可用，丢弃了一次外部打开请求（seq=$seq）"),
                    thread = Thread.currentThread().name,
                )
            }
            return
        }
        ensureIncomingConsumer(container)
    }

    /**
     * 拉起唯一的接收消费者（幂等；Activity 重建不会重复创建）。
     *
     * 消费者跑在 `container.scope`（应用级，IO 调度器）上，因此：
     *  - `handle()` 里的 `SharedPreferences.commit()` 与 ContentResolver 查询都离开主线程；
     *  - Activity 销毁（旋转、返回桌面）不会打断正在接收的文件，也不会丢掉排队项。
     */
    private fun ensureIncomingConsumer(container: AppContainer) {
        if (incomingConsumer?.isActive == true) return
        synchronized(incomingQueue) {
            if (incomingConsumer?.isActive == true) return
            incomingConsumer = container.scope.launch {
                // 冷启动时设置（含「定位原文件」开关）可能还没首读完成；超时按当前值继续，
                // 不把用户卡在启动画面 —— 与冷启动路径原有口径一致。
                runCatching { withTimeout(SETTINGS_READY_TIMEOUT_MS) { container.settingsReady.await() } }
                for (request in incomingQueue) {
                    runCatching { container.incoming.handle(request.intent, request.resumePersisted) }
                        .onFailure { e ->
                            // 取消不是失败（用户主动取消接收）：不记崩溃日志，避免噪音。
                            if (e !is kotlinx.coroutines.CancellationException) {
                                runCatching {
                                    com.u707t.panelfm.core.common.Logx.w(
                                        "MainActivity",
                                        "incoming handle failed (seq=${request.seq}): ${e.message}",
                                        e,
                                    )
                                }
                                runCatching {
                                    com.u707t.panelfm.core.common.CrashLog.record(
                                        tag = "incoming",
                                        throwable = e,
                                        thread = Thread.currentThread().name,
                                        extra = "外部打开请求处理失败（seq=${request.seq}）",
                                    )
                                }
                            }
                        }
                }
            }
        }
    }

    /**
     * 「继续安装」通知回来：在前台拉起系统安装确认界面（2026-12-22 审计 🔵）。
     *
     * 取出后**立刻移除** extra：同一次点击不该在后续 `onCreate` / `onNewIntent` 里重复拉起。
     * 拉起失败只记日志 —— 此时用户就在前台，能自己从文件管理再点一次安装。
     */
    private fun launchPendingInstallConfirm(source: Intent?) {
        if (source == null) return
        val confirm = if (android.os.Build.VERSION.SDK_INT >= 33) {
            source.getParcelableExtra(EXTRA_INSTALL_CONFIRM, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            source.getParcelableExtra(EXTRA_INSTALL_CONFIRM)
        } ?: return
        source.removeExtra(EXTRA_INSTALL_CONFIRM)
        confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { startActivity(confirm) }.onFailure {
            runCatching {
                com.u707t.panelfm.core.common.Logx.w(
                    "MainActivity",
                    "install confirm startActivity failed: ${it.message}",
                    it,
                )
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // 全面屏：内容延伸到状态栏/导航栏，由 Compose 侧统一处理安全区
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val container = (application as PanelApp).container
        // ACTION_VIEW / ACTION_SEND(_MULTIPLE) 总是交给接收器：同进程重建由其活动请求去重，
        // 进程重建则从持久化的 pending URI / Ready 缓存记录恢复。
        // 不能把 savedInstanceState 当成文件已接收的证据。
        val incomingView = intent?.action == Intent.ACTION_VIEW
        val incomingSend = intent?.action == Intent.ACTION_SEND ||
            intent?.action == Intent.ACTION_SEND_MULTIPLE
        // 「点传输结果通知」：置一次性标记，由 AppRoot 组合时消费并推到任务页。
        if (intent?.getBooleanExtra(EXTRA_OPEN_TASKS, false) == true) {
            container.requestOpenTasks()
        }
        if (incomingView || incomingSend) {
            // 冷启动也走 [enqueueIncoming]：与热路径完全同一条路径（IO 线程 + 等设置就绪 + 串行处理），
            // 两条入口各写一套是这次审计问题的来源 —— 热路径那次漏掉了「离开主线程」。
            intent?.let { enqueueIncoming(container, it, resumePersisted = savedInstanceState != null) }
        }
        // 通知「继续安装」拉起的冷启动：前台再拉起系统确认界面。
        launchPendingInstallConfirm(intent)
        // 分享 / 打开方式进来时同样不要再叠「恢复上次预览」。
        val incomingIntent = incomingView || incomingSend
        setContent {
            val settings by container.settings.collectAsState()
            val dark = when (settings.themeMode) {
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
                ThemeMode.DARK -> true
                ThemeMode.LIGHT -> false
            }
            // 状态栏 / 导航栏图标颜色跟随**应用内**主题（enableEdgeToEdge 的 auto 只看系统深色，
            // 应用内切换浅色主题时会出现「白底白图标」）
            SideEffect {
                runCatching {
                    val controller = WindowCompat.getInsetsController(window, window.decorView)
                    controller.isAppearanceLightStatusBars = !dark
                    controller.isAppearanceLightNavigationBars = !dark
                }
            }
            PanelTheme(
                darkTheme = dark,
                dynamicColor = settings.dynamicColor,
                presetId = settings.themePreset,
                fontScale = fontScaleFactor(settings.fontScaleLevel),
            ) {
                // 长按口径统一（v2.0.14）：400ms（MT 口径）+ 全 App 同拍。
                // combinedClickable / detectTapGestures 都从 LocalViewConfiguration 读取长按超时，
                // 一处覆盖即生效（详见 MtViewConfiguration KDoc）。
                val baseViewConfiguration = LocalViewConfiguration.current
                CompositionLocalProvider(
                    LocalViewConfiguration provides remember(baseViewConfiguration) {
                        MtViewConfiguration(baseViewConfiguration)
                    },
                ) {
                    AppRoot(
                        container,
                        // 冷启动由 VIEW intent 拉起时，不要让「恢复上次预览」再叠一层。
                        suppressAutoResume = incomingIntent,
                    )
                }
            }
        }
    }

    /**
     * 应用已经在运行时，系统「打开方式 / 分享」会走这里（MainActivity 是 singleTop）。
     * 必须先 setIntent，否则后续 getIntent() 仍指向旧文件。
     *
     * ⚠️ 这里**不能**直接 `container.incoming.handle(intent)`（2026-12-22 审计 🔵）：
     * 那会在主线程上做 `SharedPreferences.commit()` 同步落盘和 ContentResolver 查询，
     * provider 慢一点就顶着输入分发 ANR 窗口。现在与冷启动同一条路径：只入队，
     * 真正的处理在 `container.scope` 上串行执行（见 [enqueueIncoming]）。
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // 应用已运行时点「传输结果」通知：同样置一次性标记
        if (intent.getBooleanExtra(EXTRA_OPEN_TASKS, false)) {
            container.requestOpenTasks()
        }
        when (intent.action) {
            Intent.ACTION_VIEW, Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE ->
                enqueueIncoming(container, intent, resumePersisted = false)
        }
        // 通知「继续安装」：回到前台后再拉起系统确认界面（此时不受后台启动限制）。
        launchPendingInstallConfirm(intent)
    }
}
