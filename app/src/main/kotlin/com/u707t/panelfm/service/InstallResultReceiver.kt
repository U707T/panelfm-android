package com.u707t.panelfm.service

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.widget.Toast
import com.u707t.panelfm.core.common.Logx
import com.u707t.panelfm.MainActivity

/** `PackageInstaller.Session.commit()` 的结果广播（发送端见 `installApkBundle`）。 */
const val ACTION_INSTALL_RESULT = "com.u707t.panelfm.INSTALL_RESULT"

/** 「继续安装」通知的渠道与 id（与传输结果通知 1002 分开，互不覆盖）。 */
private const val CHANNEL_INSTALL_CONFIRM = "panelfm.install.confirm"
private const val NOTIFICATION_INSTALL_CONFIRM = 1003

/**
 * `PackageInstaller` 状态码 → 用户可读文案（纯函数，JVM 单测覆盖）。
 *
 * 为什么必须有这一层：`.apks` 安装的**唯一**结果出口就是 `commit(IntentSender)` 的那条广播。
 * 旧实现只 `commit` 不接收，普通应用必得的 `STATUS_PENDING_USER_ACTION` 无人处理，
 * 于是「会话建好、分包写完、什么界面都不弹」。
 */
object InstallStatus {

    /** 需要调用方 `startActivity(EXTRA_INTENT)` 拉起系统确认界面 */
    const val PENDING_USER_ACTION: Int = PackageInstaller.STATUS_PENDING_USER_ACTION
    const val SUCCESS: Int = PackageInstaller.STATUS_SUCCESS

    fun message(status: Int, detail: String?): String {
        val extra = detail?.takeIf { it.isNotBlank() }?.let { "（$it）" }.orEmpty()
        return when (status) {
            PackageInstaller.STATUS_SUCCESS -> "安装完成"
            PackageInstaller.STATUS_PENDING_USER_ACTION -> "等待确认安装"
            PackageInstaller.STATUS_FAILURE_ABORTED -> "安装已取消"
            PackageInstaller.STATUS_FAILURE_BLOCKED -> "安装被系统拒绝：请允许 PanelFM 安装应用" + extra
            PackageInstaller.STATUS_FAILURE_CONFLICT ->
                "安装冲突：已装版本与安装包签名 / 包名不一致，需先卸载原应用" + extra
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "安装包与当前系统不兼容" + extra
            PackageInstaller.STATUS_FAILURE_INVALID -> "安装包无效（可能缺少 base 或分包不匹配）" + extra
            PackageInstaller.STATUS_FAILURE_STORAGE -> "存储空间不足，安装失败" + extra
            else -> "安装失败（status=$status）" + extra
        }
    }
}

/**
 * `STATUS_PENDING_USER_ACTION` 拉不起系统安装界面时的兜底策略（2026-12-22 审计 🔵）。
 *
 * 纯决策 / 纯文案，单测在 `InstallStatusTest`（本机没有 Android SDK，只有 CI 能跑它）。
 *
 * ## 为什么「失败才发通知」要靠前台状态判断，而不是 try/catch
 *
 * Android 10+ 对后台启动 Activity 的限制是**静默**的：`Context.startActivity()` 既不抛异常，
 * 也不真的启动 —— 旧实现 `runCatching { startActivity(confirm) }` 因此「看起来成功」，
 * 用户却什么都没看到（比 Toast 更糟）。所以：
 *  - 应用在**前台** → 直接拉起（原成功路径，不发通知，避免噪音）；
 *  - 应用在**后台** → 不指望 startActivity，直接发「继续安装」高优先级通知；
 *  - 前台但 `startActivity` 抛了异常（无对应 Activity / OEM 拦截）→ 同样发通知兜底。
 *
 * ## 为什么还要**先判定通知可用性**（2026-12-22 复核返工）
 *
 * 通知权限被拒（Android 13+ `POST_NOTIFICATIONS`）或渠道被用户关成 `IMPORTANCE_NONE` 时，
 * `NotificationManager.notify()` **不抛异常、静默丢弃**：`runCatching` 仍然「成功」，
 * 调用方会以为通知已发出 → Toast 回落永远走不到 → 又变回「什么都没发生」。
 * 所以发之前必须先查（[canNotify]），查不通就直接走 Toast。
 */
object InstallConfirmFallback {

    const val CONTINUE_TITLE = "继续安装"

    /** 是否需要发「继续安装」通知：前台且拉起没抛异常 = 原成功路径，不需要。 */
    fun needsNotification(appForeground: Boolean, startThrew: Boolean): Boolean = !appForeground || startThrew

    /**
     * 通知是否真的能送达（纯函数，两个输入由调用方采集）：
     *  - [notificationsEnabled]：`NotificationManager.areNotificationsEnabled()`（总开关 / 渠道被关都算 false）；
     *  - [permissionGranted]：Android 13+ 的 `POST_NOTIFICATIONS` 运行时权限（低于 33 恒 true）。
     */
    fun canNotify(notificationsEnabled: Boolean, permissionGranted: Boolean): Boolean =
        notificationsEnabled && permissionGranted

    /**
     * 兜底链的最后一步：是否需要 Toast。
     *
     * = 「需要通知兜底」且「通知**没有真的发出去**」。注意第三个参数：就算
     * [canNotify] 为 true，`notify()` 仍可能失败（渠道被系统级策略封禁等），
     * 那种情况同样必须给 Toast，否则就是「静默丢弃」的老问题换了个入口。
     */
    fun shouldToast(needsNotification: Boolean, canNotify: Boolean, posted: Boolean): Boolean =
        needsNotification && (!canNotify || !posted)

    /** 通知正文：说清「为什么在这里」以及「点一下能做什么」。 */
    fun continueText(cause: String?): String = if (cause.isNullOrBlank()) {
        "安装包已准备好，点此回到 PanelFM 继续完成安装确认"
    } else {
        "无法直接打开系统安装界面（$cause），点此回到 PanelFM 继续安装"
    }
}

/**
 * 接收安装会话的结果。
 *
 * - `STATUS_PENDING_USER_ACTION`：系统把「去确认」的 Intent 放在 `EXTRA_INTENT` 里，
 *   **必须由调用方拉起** —— 不处理就等于安装流程停在这里；
 * - 其余状态：用 Toast 报结果（含「签名不一致」这类必须说清楚的原因）。
 *
 * 注册方式：manifest（`exported=false`）。`PendingIntent` 是 PanelFM 自己创建的，
 * 广播以本应用身份发出，不需要导出。
 */
class InstallResultReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_INSTALL_RESULT) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val detail = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        if (status == InstallStatus.PENDING_USER_ACTION) {
            val confirm = confirmIntent(intent)
            if (confirm != null) {
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                // 只有前台才直接拉起：后台启动在 Android 10+ 会被**静默**拦截（不抛异常），
                // 旧实现因此既不弹界面也不报错 —— 用户完全不知道安装停在哪一步。
                val foreground = isAppForeground(context)
                var failure: Throwable? = null
                if (foreground) {
                    runCatching { context.startActivity(confirm) }
                        .onFailure {
                            failure = it
                            Logx.w("InstallResult", "startActivity failed: ${it.message}", it)
                        }
                }
                val needsNotification = InstallConfirmFallback.needsNotification(foreground, failure != null)
                // 前台且拉起成功 = 老的成功路径：不发通知。顺手清掉上一条「继续安装」——
                // 用户已经看到系统界面了，陈旧通知只会误导（复核指出这里原来直接 return，留着旧通知）。
                if (!needsNotification) {
                    cancelContinueInstall(context)
                    return
                }
                val canNotify = canPostNotifications(context)
                val posted = canNotify && notifyContinueInstall(context, confirm, failure?.message)
                // 通知不可用（权限被拒 / 渠道关闭）或 notify 静默失败 → 必须给 Toast，
                // 否则用户在后台完全看不到任何线索（这是本轮复核发现的缺口）。
                if (InstallConfirmFallback.shouldToast(needsNotification, canNotify, posted)) {
                    toast(
                        context,
                        "无法打开系统安装界面：" + (failure?.message ?: "应用在后台，请回到 PanelFM 重试"),
                    )
                }
                return
            }
            toast(context, "系统安装界面不可用（缺少确认 Intent）")
            return
        }
        // 结果已经出来了：之前那条「继续安装」通知不再有用（用户可能已经从通知回前台完成安装）。
        cancelContinueInstall(context)
        Logx.i("InstallResult", "status=$status detail=${detail.orEmpty()}")
        toast(context, InstallStatus.message(status, detail))
    }

    @Suppress("DEPRECATION")
    private fun confirmIntent(intent: Intent): Intent? =
        if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        } else {
            intent.getParcelableExtra(Intent.EXTRA_INTENT)
        }

    /**
     * 本进程是否在前台。
     *
     * 用 `RunningAppProcessInfo.importance` 而不是「最近用过 startActivity」之类间接信号：
     * 后台启动限制的判定基准就是进程重要性。`getRunningAppProcesses()` 对**本进程**总是可见的
     * （不需要额外权限，也拿不到别的应用的进程详情），所以这里没有隐私面。
     * 任何异常一律按「不在前台」处理 —— 宁可多发一条可点的通知，也不要静默什么都不发生。
     */
    private fun isAppForeground(context: Context): Boolean {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return false
        val myPid = Process.myPid()
        val importance = runCatching {
            manager.runningAppProcesses?.firstOrNull { it.pid == myPid }?.importance
        }.getOrNull() ?: return false
        return importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }

    /**
     * 通知是否真的能送达：**发之前**必须问（2026-12-22 复核返工）。
     *
     * 为什么不能只靠 `runCatching { notify() }`：权限被拒或渠道被关成 `IMPORTANCE_NONE` 时，
     * `NotificationManager.notify()` 既不抛异常也不投递 —— 静默丢弃。少了这一步，
     * 「通知没发出 → 回落 Toast」的逻辑永远走不到，用户又是什么都看不到。
     *
     * 两个信号都要查（缺一不可）：
     *  - `areNotificationsEnabled()`：应用总开关 + 本渠道是否被关（API 24+，覆盖「用户手动关掉这个渠道」）；
     *  - `POST_NOTIFICATIONS`（Android 13+）：被拒时上面那个仍可能返回 true，
     *    而 `notify()` 依然静默丢弃。
     */
    private fun canPostNotifications(context: Context): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        val enabled = runCatching { manager.areNotificationsEnabled() }.getOrDefault(false)
        val granted = Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        return InstallConfirmFallback.canNotify(enabled, granted)
    }

    /**
     * 发一条高优先级「继续安装」通知：点它回到 MainActivity，由前台再拉起系统确认界面。
     *
     * 为什么把 [confirm] 塞进通知的 contentIntent，而不是让 PendingIntent 直接指向系统安装界面：
     * 后台启动限制同样作用于通知里的 Activity PendingIntent（部分 OEM 直接丢弃），
     * 而用户点通知时 MainActivity 一定有前台启动许可（见 `MainActivity.EXTRA_INSTALL_CONFIRM`）。
     *
     * @return true = 通知已发出（调用方不必再 Toast）；false = 通知不可用（渠道被关 / 无权限）。
     */
    private fun notifyContinueInstall(context: Context, confirm: Intent, cause: String?): Boolean {
        // 双保险：即使调用方忘了问，这里也不把「静默丢弃」当成功返回 true。
        if (!canPostNotifications(context)) return false
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        return runCatching {
            ensureChannel(manager)
            val contentIntent = PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java)
                    .addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP,
                    )
                    .putExtra(MainActivity.EXTRA_INSTALL_CONFIRM, confirm),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = Notification.Builder(context, CHANNEL_INSTALL_CONFIRM)
                .setContentTitle(InstallConfirmFallback.CONTINUE_TITLE)
                .setContentText(InstallConfirmFallback.continueText(cause))
                .setStyle(Notification.BigTextStyle().bigText(InstallConfirmFallback.continueText(cause)))
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentIntent(contentIntent)
                // 用户点过就等于处理完了，别把陈旧的通知留在栏里。
                .setAutoCancel(true)
                .setShowWhen(true)
                .build()
            manager.notify(NOTIFICATION_INSTALL_CONFIRM, notification)
            true
        }.getOrElse {
            Logx.w("InstallResult", "continue-install notification failed: ${it.message}", it)
            false
        }
    }

    /** 安装结果已出 / 用户已处理：撤掉「继续安装」通知。 */
    private fun cancelContinueInstall(context: Context) {
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_INSTALL_CONFIRM)
        }
    }

    /**
     * 通知渠道（IMPORTANCE_HIGH：后台被拦时这是用户唯一能看见的入口）。
     *
     * 单独一条渠道而不是复用「传输结果」：用户可以单独关掉安装提醒，不牵连传输结果通知；
     * 渠道描述同时解释了它出现的场景，避免被当成骚扰通知。
     */
    private fun ensureChannel(manager: NotificationManager) {
        if (manager.getNotificationChannel(CHANNEL_INSTALL_CONFIRM) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_INSTALL_CONFIRM,
                "安装确认",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "安装会话被后台启动限制拦下时，用于回到前台继续安装"
                setShowBadge(true)
            },
        )
    }

    private fun toast(context: Context, text: String) {
        runCatching { Toast.makeText(context, text, Toast.LENGTH_LONG).show() }
    }
}
