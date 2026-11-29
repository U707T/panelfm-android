package com.u707t.panelfm

import android.app.Application
import com.u707t.panelfm.core.common.BuildInfo
import com.u707t.panelfm.core.common.CrashLog
import com.u707t.panelfm.core.common.Logx

class PanelApp : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        // release 只保留 WARN 以上（DEBUG/INFO 会记录路径、连接名、任务标题等，不进 logcat）。
        // 过滤统一交给 minLevel —— 旧实现 `enabled = BuildConfig.DEBUG` 在 release 连 WARN/ERROR
        // 一起关掉（「WARN 以上保留」的意图空转）；同时 Logx.w 补上 minLevel 检查，四个等级同语义。
        Logx.minLevel = if (BuildConfig.DEBUG) android.util.Log.DEBUG else android.util.Log.WARN
        // 版本号桥接给 core:common（崩溃日志要写进文件，不能依赖 app 的 BuildConfig）
        BuildInfo.install(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
        val start = System.currentTimeMillis()
        container = AppContainer(this)
        // 崩溃落盘：装在 container 之后（需要 cache/logs 目录），但要在任何 UI 之前。
        // 这是「闪退」类反馈唯一的取证手段：release 包没有 logcat，用户只能把文件内容贴回来。
        runCatching { CrashLog.install(container.appDirs.logsDir) }
            .onFailure { Logx.w("PanelApp", "崩溃日志初始化失败：${it.message}") }
        Logx.i("PanelApp", "init in ${System.currentTimeMillis() - start}ms")
    }

    override fun onTerminate() {
        container.close()
        super.onTerminate()
    }
}
