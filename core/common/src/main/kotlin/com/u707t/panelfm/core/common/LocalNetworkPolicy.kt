package com.u707t.panelfm.core.common

/**
 * 「仅 Wi-Fi」判定的纯逻辑（v2.7.6，审计 🟡6）。
 *
 * 旧实现只看活动网络的 transport 是不是 Wi-Fi / 以太网。开 VPN 时活动网络变成
 * `TRANSPORT_VPN`，Wi-Fi + VPN 会被误判成「不是 Wi-Fi」，直接拒绝入队 / 不加载缩略图 ——
 * 而「仅 Wi-Fi」正是常开 VPN 的用户会打开的开关。
 *
 * Android 没有公开「VPN 的底层网络 transport」，实用判据是：
 * VPN 网络是否计费（`ConnectivityManager.isActiveNetworkMetered`，VPN 的能力由底层网络派生）——
 * 不计费说明底层大概率是 Wi-Fi / 有线，放行；计费或未知则保持拒绝（宁可少传，不误走流量）。
 *
 * 纯函数，无 Android 依赖 —— 单测见 `LocalNetworkPolicyTest`。
 *
 * @param hasWifiLike 活动网络自身的 transport 是 Wi-Fi 或以太网
 * @param isVpn 活动网络是 VPN
 * @param vpnUnderlyingMetered VPN 活动网络是否计费；`null` = 无法判断
 */
fun isWifiOnlyNetworkAllowed(
    hasWifiLike: Boolean,
    isVpn: Boolean,
    vpnUnderlyingMetered: Boolean?,
): Boolean = when {
    hasWifiLike -> true
    isVpn -> vpnUnderlyingMetered == false
    else -> false
}
