package com.u707t.panelfm.core.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 传输网络策略的默认值（v2.8.0 Wave B · A5）。
 *
 * 两个默认值都会改变用户既有体验，必须显式钉住：
 * 「仅 Wi-Fi」默认关（旧行为）；VPN 子开关默认开（关掉才会拦 VPN 走计费网络）。
 */
class TransferWifiDefaultsTest {

    @Test
    fun `仅 Wi-Fi 默认关闭且 VPN 子开关默认打开`() {
        val settings = AppSettings()
        assertFalse("「仅 Wi-Fi 下传输」默认关：不替用户拦移动数据", settings.transferWifiOnly)
        assertTrue("「VPN 下也允许传输」默认开：与既有 VPN 可用行为一致", settings.transferAllowVpn)
    }
}
