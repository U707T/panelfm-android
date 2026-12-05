package com.u707t.panelfm.core.common

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「仅 Wi-Fi」判定纯逻辑（v2.7.6，审计 🟡6）。
 *
 * 回归点：Wi-Fi + VPN 时活动网络是 `TRANSPORT_VPN`，旧实现只看活动网络 transport，
 * 把 Wi-Fi 误判成移动数据直接拒绝入队。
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
    fun `移动数据上的 VPN 仍拒绝`() {
        assertFalse(isWifiOnlyNetworkAllowed(hasWifiLike = false, isVpn = true, vpnUnderlyingMetered = true))
    }

    @Test
    fun `无法判断 VPN 底层是否计费时保守拒绝`() {
        assertFalse(isWifiOnlyNetworkAllowed(hasWifiLike = false, isVpn = true, vpnUnderlyingMetered = null))
    }
}
