package com.u707t.panelfm.ui.connections

import com.u707t.panelfm.core.model.ConnectionType

/**
 * 局域网扫描页的纯逻辑（不碰 Compose / Android，可单测）。
 *
 * 抽出来的两条都是第二轮审计里的「看起来只是文案 / 时序」但实际会骗人的缺陷：
 *  1. 多网段文案：`prefixes.joinToString(", ") + ".0/24"` 只给**最后一段**补了后缀，
 *     两网段时显示成 `192.168.1, 10.8.0.0/24`——第一段看着像一个不带掩码的网段；
 *  2. 停止后立刻再开始：旧协程的 `finally { scanning = false }` 会把**新**扫描的
 *     `scanning` 复位成 false，进度条消失、停止按钮变灰，但探测仍在跑。
 *
 * 端口 → 协议映射与快捷端口表原本在 `LanScanScreen.kt`（含 Compose，无法脱离 Android 编译），
 * 挪到这里后既有的 `LanScanPortHintTest` 也能在隔离 JVM runner 里跑。
 */

/** 扫描页的快捷端口列表：**5244（OpenList / Alist 的 WebDAV）在最前**。 */
internal val lanScanQuickPorts = listOf(5244, 22, 80, 443, 445, 21)

/** 端口小胶囊已统一到 `NetChip`（多选开关），这里只保留连接协议的映射。 */
internal fun connectionTypeForScanPort(port: Int): ConnectionType? = when (port) {
    5244, 80, 443 -> ConnectionType.WEBDAV
    22 -> ConnectionType.SFTP
    21 -> ConnectionType.FTP
    445 -> ConnectionType.SMB
    else -> null
}

/** 「本机网段」文案：每段都带 `/24`，与结果文件里的 `describeTarget` 保持同一口径。 */
internal fun lanSubnetLabel(prefixes: List<String>): String =
    if (prefixes.isEmpty()) {
        "未检测到（请确认 Wi-Fi / 网络连接）"
    } else {
        prefixes.joinToString(", ") { "$it.0/24" }
    }

/**
 * 扫描代号：每次 `start()` 领一个新号，收尾时只有「仍是最新一次」才允许改 `scanning`。
 *
 * 停止与重新开始之间可能只隔一次点击：`job.cancel()` 是异步的，旧协程的 `finally`
 * 会晚于新协程的 `start()` 执行。
 */
internal class ScanGeneration {
    private var current = 0

    /** 领一个新代号（1 起，单调递增）。 */
    fun next(): Int {
        current += 1
        return current
    }

    /** [token] 是否仍是当前代号；false = 该协程已被后一次扫描顶替。 */
    fun isCurrent(token: Int): Boolean = token == current
}
