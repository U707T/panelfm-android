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
        runCatching { container.browser.persistTabsNow(PaneSide.LEFT) }
        runCatching { container.browser.persistTabsNow(PaneSide.RIGHT) }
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
            container.pendingOpenTasks = true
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
            container.pendingOpenTasks = true
        }
        container.incoming.handle(intent)
    }
}
