package com.u707t.panelfm.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.u707t.panelfm.MainActivity
import com.u707t.panelfm.core.common.Fmt
import com.u707t.panelfm.core.common.Logx
import com.u707t.panelfm.core.transfer.TaskState

/**
 * 传输结束后的系统通知（v2.7.0）。
 *
 * ## 为什么需要它
 *
 * 旧实现的通知只服务**前台服务**：有任务在跑时 `startForeground` 挂一条进度通知，
 * 全部任务结束就 `stopForeground(STOP_FOREGROUND_REMOVE)` + `stopSelf()` ——
 * **通知连同结果一起消失**。后台传 2 GB、用户切去看别的 App，回来时既不知道传完没有，
 * 也不知道失败了什么，只能进任务页翻（而失败任务已经因为「不自动收走」堆在那里）。
 *
 * 这里在终态额外发一条**普通通知**（不是前台服务通知）：
 *  - 成功 / 部分失败 / 完全失败三种文案；
 *  - 点击回到任务页（`MainActivity` + extra）；
 *  - 同一个通知 id 覆盖更新，不会一次批量任务刷出十几条。
 *
 * 与前台服务通知的关系：两条**互不干扰** —— 前台服务那条在任务跑的时候占着
 * `NOTIFICATION_ID = 1001`，这里的终态通知用另一个 id，任务结束后前者被移除、
 * 后者留下。用户能在通知栏看到「跑完了」而不是「什么都没了」。
 */
object TransferDoneNotifier {

    private const val CHANNEL_ID = "panelfm.transfer.done"
    private const val NOTIFICATION_ID = 1002

    /**
     * 发一条终态通知。
     *
     * 只在「任务真的结束」时调用（[TaskState.isFinished]）；调用方负责先判断设置开关。
     * 整个函数 runCatching 包住：通知权限被拒 / 渠道被关 / 系统限制都不能影响传输收尾。
     */
    fun notify(context: Context, title: String, state: TaskState) {
        runCatching {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            ensureChannel(manager)
            val (text, isFailure) = describe(state)
            val notification = Notification.Builder(context, CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(text)
                .setSmallIcon(
                    if (isFailure) android.R.drawable.stat_notify_error
                    else android.R.drawable.stat_sys_download_done,
                )
                .setContentIntent(contentIntent(context))
                .setAutoCancel(true)
                // 不设 setOnlyAlertOnce：连续两批任务完成时第二条也要能提醒，
                // 否则用户以为「传完了没通知」。（固定 id 会覆盖上一条，这是期望行为：
                // 通知栏只留最新的传输结果，而不是堆一屏。）
                .setShowWhen(true)
                .build()
            manager.notify(NOTIFICATION_ID, notification)
        }.onFailure { Logx.w("TransferDone", "notify failed: ${it.message}") }
    }

    /** 清掉终态通知（用户清空任务列表时）。 */
    fun clear(context: Context) {
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        }
    }

    /**
     * 终态 → 一行文案 + 是否算失败（纯函数，单测在 `TransferDoneNotifierTest`）。
     *
     * 文案口径与任务页一致：「成功 x · 跳过 y · 失败 z」，不额外编新词。
     */
    fun describe(state: TaskState): Pair<String, Boolean> = when (state) {
        is TaskState.Done -> {
            val failed = state.failureTotal.takeIf { it > 0 } ?: state.failed
            val text = buildString {
                append("成功 ${state.ok}")
                if (state.skipped > 0) append(" · 跳过 ${state.skipped}")
                if (failed > 0) append(" · 失败 $failed")
                if (state.bytes > 0) append(" · ${Fmt.size(state.bytes)}")
            }
            text to (failed > 0)
        }
        is TaskState.Failed -> (state.message.ifBlank { "传输失败" }) to true
        TaskState.Cancelled -> "已取消" to false
        else -> "已结束" to false
    }

    private fun contentIntent(context: Context): PendingIntent = PendingIntent.getActivity(
        context,
        0,
        Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(MainActivity.EXTRA_OPEN_TASKS, true),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun ensureChannel(manager: NotificationManager) {
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "传输结果", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "传输完成 / 失败后的结果提示"
                setShowBadge(false)
            },
        )
    }
}
