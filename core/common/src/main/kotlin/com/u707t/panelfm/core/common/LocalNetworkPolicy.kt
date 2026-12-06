package com.u707t.panelfm.core.common

/**
 * 「仅 Wi-Fi」判定的纯逻辑（v2.7.6，审计 🟡6；v2.8.0 Wave B · A5 增加 VPN 显式选项）。
 *
 * 旧实现只看活动网络的 transport 是不是 Wi-Fi / 以太网。开 VPN 时活动网络变成
 * `TRANSPORT_VPN`，Wi-Fi + VPN 会被误判成「不是 Wi-Fi」，直接拒绝入队 / 不加载缩略图 ——
 * 而「仅 Wi-Fi」正是常开 VPN 的用户会打开的开关。
 *
 * Android 没有公开「VPN 的底层网络 transport」，实用判据是：
 * VPN 网络是否计费（`ConnectivityManager.isActiveNetworkMetered`，VPN 的能力由底层网络派生）。
 *
 * [allowVpn]（A5）把「VPN 算不算网络可用」变成显式选择：
 *  - `true`（设置默认）：VPN 视为可用，不再看底层计费 —— 与「Wi-Fi + VPN 放行」的既有行为一致，
 *    也覆盖 `isActiveNetworkMetered` 在部分 ROM 上对 VPN 判断不可靠的情况；
 *  - `false`（用户在设置里关掉）：退回保守判定，只有 VPN 底层**不计费**才放行，
 *    「VPN 走移动数据」时拒绝传输。
 *
 * 纯函数，无 Android 依赖 —— 单测见 `LocalNetworkPolicyTest`。
 *
 * @param hasWifiLike 活动网络自身的 transport 是 Wi-Fi 或以太网
 * @param isVpn 活动网络是 VPN
 * @param vpnUnderlyingMetered VPN 活动网络是否计费；`null` = 无法判断
 * @param allowVpn 用户是否允许「VPN 下也传输」（A5 设置项）
 */
fun isWifiOnlyNetworkAllowed(
    hasWifiLike: Boolean,
    isVpn: Boolean,
    vpnUnderlyingMetered: Boolean?,
    allowVpn: Boolean = true,
): Boolean = when {
    hasWifiLike -> true
    isVpn && allowVpn -> true
    isVpn -> vpnUnderlyingMetered == false
    else -> false
}
