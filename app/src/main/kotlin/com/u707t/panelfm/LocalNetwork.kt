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
     * 把 Wi-Fi + VPN 误当成移动数据。现在交给纯函数 [isWifiOnlyNetworkAllowed]：
     * VPN 按用户设置 [allowVpn]（A5，默认允许）或底层是否计费判定。
     */
    fun isOnWifi(context: Context, allowVpn: Boolean = true): Boolean {
        val caps = activeCapabilities(context) ?: return false
        val isVpn = caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
        val vpnUnderlyingMetered = if (isVpn) activeMetered(context) else null
        return isWifiOnlyNetworkAllowed(
            hasWifiLike = caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET),
            isVpn = isVpn,
            vpnUnderlyingMetered = vpnUnderlyingMetered,
            allowVpn = allowVpn,
        )
    }

    /**
     * 当前网络类型的人话（Wave B · A5）：门禁拒绝时写清「现在是什么网」，
     * 不再笼统说「不是 Wi-Fi」（VPN 用户会以为程序瞎猜）。
     */
    fun networkKindLabel(context: Context): String {
        val caps = activeCapabilities(context) ?: return "未知"
        return when {
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> "有线网络"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动数据"
            else -> "未知网络"
        }
    }

    private fun activeCapabilities(context: Context): android.net.NetworkCapabilities? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            ?: return null
        return cm.getNetworkCapabilities(cm.activeNetwork)
    }

    private fun activeMetered(context: Context): Boolean? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            ?: return null
        return runCatching { cm.isActiveNetworkMetered }.getOrNull()
    }
}
