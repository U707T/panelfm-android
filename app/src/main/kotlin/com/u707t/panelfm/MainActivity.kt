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
import kotlinx.coroutines.launch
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
         * `onStop` 里等标签页落库的上限（审计 🟡5 / P2-3）。
         *
         * 正常写两个小事务是毫秒级；**不能设太长**：`onStop` 阻塞的是主线程，而输入分发的
         * ANR 窗口是 5 s —— 3 s 只剩 2 s 余量，再叠加 `persistPaths()` 与系统回调就危险了。
         * 1.2 s 足够正常写入完成；超时就放弃等待并记一条 CrashLog（写入在后台线程继续）。
         */
        private const val TABS_PERSIST_TIMEOUT_MS = 1_200L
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
            // 设置（含「定位原文件」开关）是异步首读。冷启动直接处理会用到保守初值，
            // 用户关掉的开关会被忽略一次。这里等它就绪（最多 1.5 s，超时按当前值处理，
            // 不把用户卡在启动画面）。
            val incomingIntent = intent
            container.scope.launch {
                runCatching {
                    kotlinx.coroutines.withTimeout(1_500) { container.settingsReady.await() }
                }
                container.incoming.handle(incomingIntent, resumePersisted = savedInstanceState != null)
            }
        }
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
     * 应用已运行时设置早已就绪，但为保持与冷启动同一条路径（含超时兜底），仍走 await。
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // 应用已运行时点「传输结果」通知：同样置一次性标记
        if (intent.getBooleanExtra(EXTRA_OPEN_TASKS, false)) {
            container.requestOpenTasks()
        }
        container.incoming.handle(intent)
    }
}
