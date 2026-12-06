package com.u707t.panelfm.core.common

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「仅 Wi-Fi」判定纯逻辑（v2.7.6，审计 🟡6；v2.8.0 Wave B · A5 增加 VPN 显式选项）。
 *
 * 回归点：Wi-Fi + VPN 时活动网络是 `TRANSPORT_VPN`，旧实现只看活动网络 transport，
 * 把 Wi-Fi 误判成移动数据直接拒绝入队。
 *
 * A5 后 [isWifiOnlyNetworkAllowed] 多一个 `allowVpn`：默认 true = VPN 视为网络可用；
 * 显式 false = 退回「VPN 底层不计费才放行」的保守判定。
 */
class LocalNetworkPolicyTest {

    @Test
    fun `Wi-Fi 与有线网络直接放行`() {
        assertTrue(isWifiOnlyNetworkAllowed(hasWifiLike = true, isVpn = false, vpnUnderlyingMetered = null))
        // 即使系统把 Wi-Fi 标成计费（少见的热点共享场景），transport 是 Wi-Fi 仍按原语义放行
        assertTrue(isWifiOnlyNetworkAllowed(hasWifiLike = true, isVpn = true, vpnUnderlyingMetered = true))
    }

    @Test
    fun `移动数据拒绝`() {
        assertFalse(isWifiOnlyNetworkAllowed(hasWifiLike = false, isVpn = false, vpnUnderlyingMetered = null))
    }

    @Test
    fun `WiFi 上的 VPN 放行`() {
        // 关键回归：VPN 活动网络 + 底层不计费 = Wi-Fi 类网络，不能当成移动数据
        assertTrue(isWifiOnlyNetworkAllowed(hasWifiLike = false, isVpn = true, vpnUnderlyingMetered = false))
    }

    @Test
    fun `默认允许 VPN 下传输`() {
        // A5：设置默认「VPN 下也允许传输」= 开。VPN 下不再依赖底层计费判定
        // （部分 ROM 的 isActiveNetworkMetered 在 VPN 上不可靠）。
        assertTrue(isWifiOnlyNetworkAllowed(hasWifiLike = false, isVpn = true, vpnUnderlyingMetered = true))
        assertTrue(isWifiOnlyNetworkAllowed(hasWifiLike = false, isVpn = true, vpnUnderlyingMetered = null))
    }

    @Test
    fun `关闭 VPN 选项后移动数据上的 VPN 拒绝`() {
        // 用户显式关掉「VPN 下也允许传输」：VPN 走计费网络时不传。
        assertFalse(
            isWifiOnlyNetworkAllowed(
                hasWifiLike = false,
                isVpn = true,
                vpnUnderlyingMetered = true,
                allowVpn = false,
            )
        )
        // 无法判断底层是否计费时保守拒绝
        assertFalse(
            isWifiOnlyNetworkAllowed(
                hasWifiLike = false,
                isVpn = true,
                vpnUnderlyingMetered = null,
                allowVpn = false,
            )
        )
        // 底层不计费（Wi-Fi + VPN）仍放行
        assertTrue(
            isWifiOnlyNetworkAllowed(
                hasWifiLike = false,
                isVpn = true,
                vpnUnderlyingMetered = false,
                allowVpn = false,
            )
        )
    }
}
