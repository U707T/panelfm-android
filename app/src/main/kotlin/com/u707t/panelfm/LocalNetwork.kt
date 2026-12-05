package com.u707t.panelfm

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.u707t.panelfm.core.common.isWifiOnlyNetworkAllowed

/**
 * Android 17 (API 37) 起访问局域网需要 ACCESS_LOCAL_NETWORK 运行时权限；
 * 未授权时所有局域网协议都会「连接超时」，因此必须在连接前检查并给出明确引导。
 */
object LocalNetwork {

    const val PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"

    val required: Boolean get() = Build.VERSION.SDK_INT >= 37

    fun isGranted(context: Context): Boolean {
        if (!required) return true
        return context.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * 当前是否在 Wi-Fi / 有线网络下（用于「缩略图仅 Wi-Fi 加载」与「仅 Wi-Fi 传输」策略）。
     *
     * 开 VPN 时活动网络是 `TRANSPORT_VPN`（不是 Wi-Fi），旧实现会直接判成「非 Wi-Fi」，
     * 把 Wi-Fi + VPN 误当成移动数据。这里对 VPN 用「底层是否计费」兜底判定
     * （Android 未公开底层 transport，见 [isWifiOnlyNetworkAllowed] 的 KDoc）。
     */
    fun isOnWifi(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        val isVpn = caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
        val vpnUnderlyingMetered = if (isVpn) {
            runCatching { cm.isActiveNetworkMetered }.getOrNull()
        } else {
            null
        }
        return isWifiOnlyNetworkAllowed(
            hasWifiLike = caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET),
            isVpn = isVpn,
            vpnUnderlyingMetered = vpnUnderlyingMetered,
        )
    }
}
