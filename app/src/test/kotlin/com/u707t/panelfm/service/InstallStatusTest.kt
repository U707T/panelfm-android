package com.u707t.panelfm.service

import android.content.pm.PackageInstaller
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `.apks` 安装结果文案（v2.4.1）。
 *
 * 回归点：旧实现只 `commit(IntentSender)`、不接收结果，`STATUS_PENDING_USER_ACTION`
 * 无人处理 → 点了「安装」什么都不弹。这里锁住「每个状态都有话说」，尤其是
 * 签名/包名冲突必须明确提示「先卸载原应用」，而不是笼统一句失败。
 */
class InstallStatusTest {

    @Test
    fun `成功与等待确认`() {
        assertEquals("安装完成", InstallStatus.message(InstallStatus.SUCCESS, null))
        assertEquals(
            "等待确认安装",
            InstallStatus.message(InstallStatus.PENDING_USER_ACTION, null),
        )
    }

    @Test
    fun `签名冲突要指名卸载`() {
        val text = InstallStatus.message(PackageInstaller.STATUS_FAILURE_CONFLICT, "INSTALL_FAILED_UPDATE_INCOMPATIBLE")
        assertTrue(text, text.contains("卸载"))
        assertTrue(text, text.contains("INSTALL_FAILED_UPDATE_INCOMPATIBLE"))
    }

    @Test
    fun `未知状态也要带上原始码与原因`() {
        val text = InstallStatus.message(99, "boom")
        assertTrue(text, text.contains("99"))
        assertTrue(text, text.contains("boom"))
    }

    // ---------------------------------------------------------------- 后台启动限制的兜底（2026-12-22）

    @Test
    fun `只有后台或被拦下时才需要发继续安装通知`() {
        // 前台 + 拉起没抛异常 = 老的成功路径，不能额外弹通知（保持通知栏干净）
        assertTrue(!InstallConfirmFallback.needsNotification(appForeground = true, startThrew = false))
        // 后台：Android 10+ 会静默拦截后台启动（既不生效也不抛异常），必须发通知
        assertTrue(InstallConfirmFallback.needsNotification(appForeground = false, startThrew = false))
        // 前台但 startActivity 真的抛了（无对应 Activity / OEM 拦截）
        assertTrue(InstallConfirmFallback.needsNotification(appForeground = true, startThrew = true))
    }

    @Test
    fun `继续安装通知文案说明原因与出路`() {
        val plain = InstallConfirmFallback.continueText(null)
        assertTrue("要说明点它能做什么", plain.contains("继续"))
        assertTrue("要提到回到前台的入口", plain.contains("PanelFM"))
        val failed = InstallConfirmFallback.continueText("ActivityNotFoundException")
        assertTrue("失败原因要带上，便于用户/反馈定位", failed.contains("ActivityNotFoundException"))
        assertTrue(failed.contains("继续"))
    }

    // ---------------------------------------------------------------- 通知可用性（2026-12-22 复核返工）

    @Test
    fun `通知可用性要求总开关与运行时权限同时成立`() {
        assertTrue(InstallConfirmFallback.canNotify(notificationsEnabled = true, permissionGranted = true))
        // 渠道/应用通知被关（NONE）
        assertTrue(!InstallConfirmFallback.canNotify(notificationsEnabled = false, permissionGranted = true))
        // Android 13+ POST_NOTIFICATIONS 被拒
        assertTrue(!InstallConfirmFallback.canNotify(notificationsEnabled = true, permissionGranted = false))
        assertTrue(!InstallConfirmFallback.canNotify(notificationsEnabled = false, permissionGranted = false))
    }

    @Test
    fun `通知没真的发出去就必须回落 Toast`() {
        // 权限被拒 / 渠道被关：notify 会静默丢弃 → 必须 Toast（这正是上一轮的缺口）
        assertTrue(
            InstallConfirmFallback.shouldToast(
                needsNotification = true,
                canNotify = false,
                posted = false,
            ),
        )
        // 可通知且确实发成功：不要再叠一条 Toast
        assertTrue(
            !InstallConfirmFallback.shouldToast(
                needsNotification = true,
                canNotify = true,
                posted = true,
            ),
        )
        // 可通知但 notify 本身失败（渠道被系统策略封禁等）：同样要 Toast，不能静默
        assertTrue(
            InstallConfirmFallback.shouldToast(
                needsNotification = true,
                canNotify = true,
                posted = false,
            ),
        )
        // 前台拉起成功（不需要通知兜底）：无论通知是否可用都不该弹 Toast
        assertTrue(!InstallConfirmFallback.shouldToast(needsNotification = false, canNotify = true, posted = false))
        assertTrue(!InstallConfirmFallback.shouldToast(needsNotification = false, canNotify = false, posted = false))
    }
}
