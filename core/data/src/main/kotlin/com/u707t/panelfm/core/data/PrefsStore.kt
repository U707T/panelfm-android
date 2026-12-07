package com.u707t.panelfm.core.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.u707t.panelfm.core.model.SortBy
import com.u707t.panelfm.core.model.VerifyMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

enum class ThemeMode { SYSTEM, LIGHT, DARK }

/**
 * 主题快捷按钮的循环顺序（审计 U18）：跟随系统 → 浅色 → 深色 → 跟随系统。
 * 旧实现只会在 亮/暗 之间切，回到「跟随系统」必须进 ⋮ 菜单。
 */
fun ThemeMode.next(): ThemeMode = when (this) {
    ThemeMode.SYSTEM -> ThemeMode.LIGHT
    ThemeMode.LIGHT -> ThemeMode.DARK
    ThemeMode.DARK -> ThemeMode.SYSTEM
}

data class AppSettings(
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    /** 配色预设 id（mt / mojian / daiqing / songyan / zheshi）；未知值回落 mt */
    val themePreset: String = "mt",
    /** 动态取色默认关闭（MT 观感是固定中性色板，设置里可开） */
    val dynamicColor: Boolean = false,
    val showHidden: Boolean = false,
    val sortBy: SortBy = SortBy.NAME,
    val sortAscending: Boolean = true,
    val dirsFirst: Boolean = true,
    val maxConcurrentTasks: Int = 2,
    val thumbnailsOnMobile: Boolean = false,
    /**
     * 浏览模式三档：AUTO / SINGLE / DUAL（设置页可改，重启保留）。
     *
     * 默认 **DUAL** 而不是 AUTO：AUTO 在手机上（屏宽 < 600dp）展开成单列，
     * 于是「每次打开都是单列」——本应用的定位是「打开即双列」（与 MT 一致）。
     * 想按屏宽自适应的用户仍可显式选「自动切换」。
     */
    val browseMode: String = "DUAL",
    val userAgent: String = "PanelFM/0.1 (Android)",
    val trustSelfSigned: Boolean = false,
    /** 「设为首页」的路径（URI 字符串），空 = 内部存储根 */
    val homePath: String? = null,
    /** 时间显示到秒 */
    val showSeconds: Boolean = false,
    /** 底栏上滑调出书签 */
    val bookmarkSwipe: Boolean = true,
    /**
     * 视频 / 音频「自动后台播放」：`true` = 退到后台（Home / 最近任务 / 熄屏）继续出声；
     * `false`（**默认**）= 退到后台即暂停。
     *
     * 默认关的理由：本应用的主体是文件管理，播放器是「打开看一眼」的预览场景 ——
     * 随手按 Home 之后声音还在响、且没有媒体通知可以停，属于打扰；
     * 真当播放器用的场景（听歌 / 听剧）可显式打开，见 `SettingsScreen` 的「视频播放」段。
     *
     * 语义由 `MediaScreen` 的 `Lifecycle.Event.ON_STOP` 观察者执行（关闭时 pause，开启时不干预）。
     */
    val backgroundPlay: Boolean = false,
    /** 按文件夹记忆的排序（MT「仅应用于此文件夹」）：key = 去 query 的 uri 字符串，值 = "by|asc|dirs" */
    val folderSorts: Map<String, String> = emptyMap(),
    /** 搜索历史（最近在前，最多 10 条） */
    val searchHistory: List<String> = emptyList(),
    /** 字体大小档位：0 紧凑（0.88）/ 1 适中（0.94，默认）/ 2 标准（1.0） */
    val fontScaleLevel: Int = 1,
    /** MT「保留文件时间」：复制/解压/下载完成后把源 mtime 写回目标 */
    val preserveModifiedTime: Boolean = true,
    /**
     * 传输校验档位（引擎 `TransferTask.verifyFile` 已实现三档，过去 UI 从不传值 = 永远 NONE）。
     * 默认 **SIZE**：HASH 会把源与目标各完整读一遍，远端 / 大文件代价翻倍，必须显式选。
     */
    val verifyMode: VerifyMode = VerifyMode.SIZE,
    /**
     * 回收站保留天数（0 = 不按时间清理）。
     * **默认 0**：自动删除用户数据必须是显式选择，装上就悄悄清掉 30 天前的条目不可接受。
     */
    val trashRetentionDays: Int = 0,
    /** 回收站容量上限（字节；0 = 不限） */
    val trashMaxBytes: Long = 0L,
    /** MT「启动路径 - 左/右窗口」：true = 首页，false = 上次路径 */
    val startAtHome: Boolean = false,
    /**
     * MT「文件列表显示」两档（文案 `0x7f110200/201`）：
     *   0 只显示时间（默认）/ 1 只显示权限
     *
     * **大小不进列表**（v2.4.2）：体积只在「属性」里看，所以 MT 的第三档「时间+大小」已废止。
     * 旧值 2 在读取时归一到 0（时间），见 [Settings] 的映射。
     */
    val listDisplayMode: Int = 0,
    /** MT「超过 X 大小的图片文件不加载缩略图」（字节，0 = 不限制） */
    val thumbnailMaxBytes: Long = 3L * 1024 * 1024,
    /** MT「退出前双次确认」 */
    val confirmExit: Boolean = false,
    /** MT「保存文件时自动将原文件重命名为 .bak 备份文件」 */
    val backupOnSave: Boolean = false,
    /**
     * 外部「打开方式 / 分享」交来的文件：能反查到真实路径时**定位原文件**而不是复制副本。
     *
     * 默认开启 —— 用户点「用 PanelFM 打开」多半是想知道这个文件在哪；
     * 反查不到（微信等 provider 只给数字 id）时自动降级为复制到「接收文件」，行为与旧版一致。
     * 关掉后完全保持旧行为（总是复制 + 预览）。
     */
    val locateIncomingOriginal: Boolean = true,
    /**
     * MT 的输入框历史（`app:recordKey`）：键名照抄 MT（`filter_record` / `rename_multi_pattern` /
     * `editor_find` …），值 = 最近使用在前、去重、最多 12 条。
     */
    val inputHistory: Map<String, List<String>> = emptyMap(),
    /**
     * MT 0x7f110630「开启后点击列表中任意两个项，将会自动选择它们中间所有的项。」
     * 默认关（MT 同默认）；开启后多选态里点第二项 = 区间选择。
     */
    val tapRangeSelect: Boolean = false,
    /**
     * 编辑器「语法」的手动选择：扩展名 → TextMate scope（空串 = 纯文本）。
     * 没有条目的扩展名 = 自动识别（按后缀）。
     */
    val editorLangOverrides: Map<String, String> = emptyMap(),
    /**
     * 编辑器偏好（v2.0.15 · 对齐 NP管理器 编辑器「设置」子菜单）：
     *  - [editorWordwrap] / [editorFluentMode] 三态：`null` = 未设置（换行按语言默认；
     *    流畅模式按文件大小自动，> 2 MB 自动开）；`true` / `false` = 用户显式选择；
     *  - [editorTheme] `""` = 跟随应用浅深色，`light` / `dark` = 固定主题配色（NP 的「颜色风格」）；
     *  - 其余是开关项：显示空白符号 / 等宽字体 / 符号输入栏 / 缩进参考线 / 放大镜。
     */
    val editorWordwrap: Boolean? = null,
    val editorFontSize: Int = 14,
    val editorShowWhitespace: Boolean = false,
    val editorMonospace: Boolean = true,
    val editorSymbolBar: Boolean = false,
    val editorIndentGuide: Boolean = true,
    val editorMagnifier: Boolean = true,
    val editorFluentMode: Boolean? = null,
    val editorTheme: String = "",
    /**
     * 传输限速（字节/秒；0 = 不限速，v2.7.0）。
     *
     * 默认 **0（不限速）**：这是「别把带宽占满」的主动诉求，装上就悄悄限速会让人
     * 以为传输坏了。档位见 `RateLimitPresets`。
     */
    val rateLimitBytesPerSec: Long = 0L,
    /**
     * 仅 Wi-Fi 下传输（v2.7.0）：开启后移动数据下**拒绝入队**并说明原因。
     *
     * 默认 **false**：多数场景是从 NAS / 云端拉文件，用户可能就在移动数据下等着；
     * 关掉只是保持旧行为，不会有任何数据风险（限速同理）。
     */
    val transferWifiOnly: Boolean = false,
    /**
     * 「仅 Wi-Fi 下传输」的子开关（v2.8.0 Wave B · A5）：VPN 下也允许传输。
     *
     * 默认 **true**：修复 🟡6 的判定本就以「VPN 视为网络可用」为目标，关掉它才会退回
     * 「VPN 走计费网络时拒绝」的保守行为。用户显式关闭才改变既有体验。
     */
    val transferAllowVpn: Boolean = true,
    /**
     * 传输完成后发系统通知（v2.7.0）。
     *
     * 默认 **true**：后台传输结束（尤其失败）时用户可能已经切走，
     * 通知栏是唯一能看到结果的地方。关掉后只保留应用内任务条。
     */
    val notifyOnTransferDone: Boolean = true,
    /**
     * 恢复上次的标签页（v2.7.0）。默认 **true**：多标签是「开了 5 个存储」的正常用法，
     * 重启只剩 1 个等于白开。关掉后回到旧行为（只恢复每窗格的当前路径）。
     */
    val restoreTabs: Boolean = true,
)

/**
 * 设置文件损坏时的兜底：**换一份空的**继续跑，而不是让整条 settings 流抛异常。
 *
 * 为什么必须有：DataStore 在 `panel_prefs.preferences_pb` 被写坏（断电 / 磁盘满 / 杀进程
 * 恰好落在 rename 中间）时会抛 `CorruptionException`。没有 handler 时这个异常会从
 * `settings` Flow 里抛出 → 三个收集方（AppContainer、BrowserController、各界面）
 * 全部静默结束 → 用户看到的是「所有设置不生效、永远默认值、浏览器不自动加载」，
 * 而且没有任何提示，只能清数据。换空文件至少让 App 可用，且下次写设置会重建。
 */
private val Context.panelDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "panel_prefs",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

class PrefsStore(private val context: Context) {

    private object Keys {
        val theme = stringPreferencesKey("theme")
        val themePreset = stringPreferencesKey("theme_preset")
        val dynamicColor = booleanPreferencesKey("dynamic_color")
        val showHidden = booleanPreferencesKey("show_hidden")
        val sortBy = stringPreferencesKey("sort_by")
        val sortAsc = booleanPreferencesKey("sort_asc")
        val dirsFirst = booleanPreferencesKey("dirs_first")
        val maxConcurrent = intPreferencesKey("max_concurrent")
        val thumbsMobile = booleanPreferencesKey("thumbs_mobile")
        val singleColumn = booleanPreferencesKey("single_column")
        val browseMode = stringPreferencesKey("browse_mode")
        val userAgent = stringPreferencesKey("user_agent")
        val trustSelfSigned = booleanPreferencesKey("trust_self_signed")
        val homePath = stringPreferencesKey("home_path")
        val showSeconds = booleanPreferencesKey("show_seconds")
        val bookmarkSwipe = booleanPreferencesKey("bookmark_swipe")
        // 视频 / 音频「自动后台播放」：缺省 = false（退到后台即暂停）
        val backgroundPlay = booleanPreferencesKey("background_play")
        val lastLeft = stringPreferencesKey("last_left")
        val lastRight = stringPreferencesKey("last_right")
        val folderSorts = androidx.datastore.preferences.core.stringSetPreferencesKey("folder_sorts")
        val searchHistory = stringPreferencesKey("search_history")
        val fontScaleLevel = intPreferencesKey("font_scale_level")
        // MT 对齐批次（v0.14.0）：保留文件时间 / 启动路径 / 列表显示 / 退出确认 / .bak
        val preserveMtime = booleanPreferencesKey("preserve_mtime")
        val verifyMode = stringPreferencesKey("verify_mode")
        val trashRetentionDays = intPreferencesKey("trash_retention_days")
        val trashMaxBytes = androidx.datastore.preferences.core.longPreferencesKey("trash_max_bytes")
        val startAtHome = booleanPreferencesKey("start_at_home")
        val listDisplayMode = intPreferencesKey("list_display_mode")
        val thumbMaxBytes = androidx.datastore.preferences.core.longPreferencesKey("thumb_max_bytes")
        val confirmExit = booleanPreferencesKey("confirm_exit")
        val backupOnSave = booleanPreferencesKey("backup_on_save")
        val locateIncomingOriginal = booleanPreferencesKey("locate_incoming_original")
        val tapRangeSelect = booleanPreferencesKey("tap_range_select")
        // 编辑器「语法」手动选择（ext|scope 行；scope 空串 = 纯文本）
        val editorLangOverrides = androidx.datastore.preferences.core.stringSetPreferencesKey("editor_lang_overrides")
        // 编辑器偏好（v2.0.15）：自动换行（on/off，缺省 = 按语言默认）· 字号 · 空白符号 · 等宽 · 符号栏 ·
        // 缩进参考线 · 放大镜 · 流畅模式 · 配色（"" = 跟随应用 / light / dark）
        val editorWordwrap = stringPreferencesKey("editor_wordwrap")
        val editorFontSize = intPreferencesKey("editor_font_size")
        val editorShowWhitespace = booleanPreferencesKey("editor_show_whitespace")
        val editorMonospace = booleanPreferencesKey("editor_monospace")
        val editorSymbolBar = booleanPreferencesKey("editor_symbol_bar")
        val editorIndentGuide = booleanPreferencesKey("editor_indent_guide")
        val editorMagnifier = booleanPreferencesKey("editor_magnifier")
        // 三态（on/off/缺省 = 自动）：缺省时「流畅模式」按文件大小自动开（> 2 MB）
        val editorFluentMode = stringPreferencesKey("editor_fluent_mode")
        val editorTheme = stringPreferencesKey("editor_theme")
        // MT 对齐（v1.0）：输入框历史（recordKey → 历史值）
        val inputHistory = androidx.datastore.preferences.core.stringSetPreferencesKey("input_history")
        // 「上次打开的文件」：格式 "<mode>|<uri>|<epochMillis>"；用于意外退出/直接退出后自动回到那里
        val lastOpenedPreview = stringPreferencesKey("last_opened_preview")
        // 「上次打开是否已经稳定」的加载租约（epochMillis）：打开后若干秒没确认就认为上次是
        // 卡死 / OOM / ANR 被杀，下次启动不再自动恢复同一个文件（避免循环闪退）
        val previewOpenLease = androidx.datastore.preferences.core.longPreferencesKey("preview_open_lease")
        // v2.7.0 传输控制：限速（字节/秒，0 = 不限）· 仅 Wi-Fi · 完成通知
        val rateLimitBps = androidx.datastore.preferences.core.longPreferencesKey("rate_limit_bps")
        val transferWifiOnly = booleanPreferencesKey("transfer_wifi_only")
        /** v2.8.0 Wave B · A5：「VPN 下也允许传输」子开关 */
        val transferAllowVpn = booleanPreferencesKey("transfer_allow_vpn")
        val notifyTransferDone = booleanPreferencesKey("notify_transfer_done")
        // v2.7.0 标签页持久化开关
        val restoreTabs = booleanPreferencesKey("restore_tabs")
        // 每个窗格「当前是第几个标签」（标签页列表本身在 tab_session 表里）
        val activeTabLeft = intPreferencesKey("active_tab_left")
        val activeTabRight = intPreferencesKey("active_tab_right")
        // v2.7.0 阅读器（PDF / EPUB）排版：字号档 / 行距档 / 阅读主题 / 缩放 / 夜间反色
        val epubFontScale = intPreferencesKey("reader_epub_font_scale")
        val epubLineHeight = intPreferencesKey("reader_epub_line_height")
        val epubTheme = stringPreferencesKey("reader_epub_theme")
        val pdfZoom = floatPreferencesKey("reader_pdf_zoom")
        val pdfNight = booleanPreferencesKey("reader_pdf_night")
    }

    /** MT 的 recordKey 常量（与 MT 的 app:recordKey 同名，便于日后对表） */
    object RecordKeys {
        const val FILTER = "filter_record"
        const val RENAME_PATTERN = "rename_multi_pattern"
        const val RENAME_SEARCH = "rename_multi_search"
        const val RENAME_REPLACE = "rename_multi_replace"
        const val EDITOR_FIND = "editor_find"
        const val EDITOR_REPLACE = "editor_replace"

        /** 顶部路径栏 / ⋮「输入路径」的历史（存解析后的完整路径，v2.1.5） */
        const val PATH = "path_record"

        /** 网络工具箱 Ping 的目标历史（v2.0.12；NP 的 PingActivity 用 Spinner 存历史，这里并入统一输入历史） */
        const val NET_PING_HOST = "net_ping_host"

        /** 网络工具箱 DNS 查询的域名历史（v2.1.0） */
        const val NET_DNS_HOST = "net_dns_host"

        /** 网络工具箱 HTTP 请求的 URL 历史（v2.1.0） */
        const val NET_HTTP_URL = "net_http_url"

        /** 网络工具箱端口探测的主机历史（v2.1.0） */
        const val NET_PORT_HOST = "net_port_host"
    }

    val settings: Flow<AppSettings> = context.panelDataStore.data.map { p ->
        AppSettings(
            themeMode = runCatching { ThemeMode.valueOf(p[Keys.theme] ?: ThemeMode.SYSTEM.name) }.getOrDefault(ThemeMode.SYSTEM),
            themePreset = p[Keys.themePreset] ?: "mt",
            dynamicColor = p[Keys.dynamicColor] ?: false,
            showHidden = p[Keys.showHidden] ?: false,
            sortBy = runCatching { SortBy.valueOf(p[Keys.sortBy] ?: SortBy.NAME.name) }.getOrDefault(SortBy.NAME),
            sortAscending = p[Keys.sortAsc] ?: true,
            dirsFirst = p[Keys.dirsFirst] ?: true,
            maxConcurrentTasks = p[Keys.maxConcurrent] ?: 2,
            thumbnailsOnMobile = p[Keys.thumbsMobile] ?: false,
            // 老数据没有 browse_mode 键：退回旧的「默认单列显示」布尔值，
            // 否则曾开启该开关的用户会突然变成双列（静默改掉用户的既有选择）。
            // ⚠️ `single_column` 只剩这一处迁移读取（v2.1.4 删掉 useSingleColumn 字段与写入口后，
            //    仍然要能读回 v1.x 的存量数据）。
            browseMode = p[Keys.browseMode]
                ?: if (p[Keys.singleColumn] == true) "SINGLE" else "DUAL",
            userAgent = p[Keys.userAgent] ?: "PanelFM/0.1 (Android)",
            trustSelfSigned = p[Keys.trustSelfSigned] ?: false,
            homePath = p[Keys.homePath],
            showSeconds = p[Keys.showSeconds] ?: false,
            bookmarkSwipe = p[Keys.bookmarkSwipe] ?: true,
            backgroundPlay = p[Keys.backgroundPlay] ?: false,
            folderSorts = (p[Keys.folderSorts] ?: emptySet())
                .mapNotNull { line ->
                    val parts = line.split('|')
                    if (parts.size == 4) parts[0] to "${parts[1]}|${parts[2]}|${parts[3]}" else null
                }
                .toMap(),
            searchHistory = (p[Keys.searchHistory] ?: "").split('\n').filter { it.isNotBlank() },
            fontScaleLevel = p[Keys.fontScaleLevel] ?: 1,
            preserveModifiedTime = p[Keys.preserveMtime] ?: true,
            verifyMode = runCatching {
                VerifyMode.valueOf(p[Keys.verifyMode] ?: VerifyMode.SIZE.name)
            }.getOrDefault(VerifyMode.SIZE),
            trashRetentionDays = (p[Keys.trashRetentionDays] ?: 0).coerceIn(0, 3650),
            trashMaxBytes = (p[Keys.trashMaxBytes] ?: 0L).coerceAtLeast(0L),
            startAtHome = p[Keys.startAtHome] ?: false,
            // 旧三档 → 新两档：只有旧值 1（权限+大小）保留为「权限」，其余（含旧默认 2）归到「时间」
            listDisplayMode = if ((p[Keys.listDisplayMode] ?: 0) == 1) 1 else 0,
            thumbnailMaxBytes = p[Keys.thumbMaxBytes] ?: (3L * 1024 * 1024),
            confirmExit = p[Keys.confirmExit] ?: false,
            backupOnSave = p[Keys.backupOnSave] ?: false,
            locateIncomingOriginal = p[Keys.locateIncomingOriginal] ?: true,
            tapRangeSelect = p[Keys.tapRangeSelect] ?: false,
            editorLangOverrides = (p[Keys.editorLangOverrides] ?: emptySet())
                .mapNotNull { line -> parseLangOverride(line) }
                .toMap(),
            // 编辑器偏好：缺省 → 「未设置」，由界面按语言默认（见 EDITOR-ENGINE.md）
            editorWordwrap = parseTriState(p[Keys.editorWordwrap]),
            editorFontSize = (p[Keys.editorFontSize] ?: 14).coerceIn(10, 28),
            editorShowWhitespace = p[Keys.editorShowWhitespace] ?: false,
            editorMonospace = p[Keys.editorMonospace] ?: true,
            editorSymbolBar = p[Keys.editorSymbolBar] ?: false,
            editorIndentGuide = p[Keys.editorIndentGuide] ?: true,
            editorMagnifier = p[Keys.editorMagnifier] ?: true,
            // 「流畅模式」三态：v2.0.15 曾把同一个键写成布尔值——DataStore 的 Key 只按**名字**比较，
            // 类型换了以后再按 String 读会 ClassCastException（整条设置流全崩）。
            // 这里用 asMap() 按键名取原生值，Boolean（老数据）与 String（新数据）都读得回来。
            editorFluentMode = parseTriStateValue(p.asMap()[Keys.editorFluentMode]),
            editorTheme = sanitizeEditorTheme(p[Keys.editorTheme]),
            rateLimitBytesPerSec = com.u707t.panelfm.core.common.RateLimitPresets.sanitize(
                p[Keys.rateLimitBps] ?: 0L,
            ),
            transferWifiOnly = p[Keys.transferWifiOnly] ?: false,
            transferAllowVpn = p[Keys.transferAllowVpn] ?: true,
            notifyOnTransferDone = p[Keys.notifyTransferDone] ?: true,
            restoreTabs = p[Keys.restoreTabs] ?: true,
            inputHistory = (p[Keys.inputHistory] ?: emptySet())
                .mapNotNull { line ->
                    val idx = line.indexOf('|')
                    if (idx <= 0) null
                    else line.substring(0, idx) to line.substring(idx + 1).split('\u0001').filter { it.isNotBlank() }
                }
                .toMap(),
        )
    }

    suspend fun setTheme(mode: ThemeMode) = context.panelDataStore.edit { it[Keys.theme] = mode.name }
    suspend fun setThemePreset(id: String) = context.panelDataStore.edit { it[Keys.themePreset] = id }
    suspend fun setDynamicColor(on: Boolean) = context.panelDataStore.edit { it[Keys.dynamicColor] = on }
    suspend fun setShowHidden(on: Boolean) = context.panelDataStore.edit { it[Keys.showHidden] = on }
    suspend fun setSort(by: SortBy, ascending: Boolean) = context.panelDataStore.edit {
        it[Keys.sortBy] = by.name
        it[Keys.sortAsc] = ascending
    }
    suspend fun setDirsFirst(on: Boolean) = context.panelDataStore.edit { it[Keys.dirsFirst] = on }
    suspend fun setMaxConcurrent(n: Int) = context.panelDataStore.edit { it[Keys.maxConcurrent] = n.coerceIn(1, 4) }
    suspend fun setThumbsOnMobile(on: Boolean) = context.panelDataStore.edit { it[Keys.thumbsMobile] = on }

    /** 浏览模式（AUTO / SINGLE / DUAL）。 */
    suspend fun setBrowseMode(mode: String) = context.panelDataStore.edit {
        it[Keys.browseMode] = mode
        // 兼容键：只为「降级回 v1.x / v2.1.3 及更早版本」保留，本版本只读一次做迁移
        it[Keys.singleColumn] = (mode == "SINGLE")
    }
    suspend fun setUserAgent(ua: String) = context.panelDataStore.edit { it[Keys.userAgent] = ua }
    suspend fun setTrustSelfSigned(on: Boolean) = context.panelDataStore.edit { it[Keys.trustSelfSigned] = on }

    suspend fun setShowSeconds(on: Boolean) = context.panelDataStore.edit { it[Keys.showSeconds] = on }
    suspend fun setBookmarkSwipe(on: Boolean) = context.panelDataStore.edit { it[Keys.bookmarkSwipe] = on }

    /** 「自动后台播放」：只写这一个键，缺省（从未设置）时读取端按 `false` 处理 */
    suspend fun setBackgroundPlay(on: Boolean) = context.panelDataStore.edit { it[Keys.backgroundPlay] = on }

    /** 按文件夹记忆排序：value == null 表示清除该文件夹的规则 */
    suspend fun setFolderSort(key: String, value: String?) = context.panelDataStore.edit { prefs ->
        val cleaned = (prefs[Keys.folderSorts] ?: emptySet()).filterNot { it.startsWith("$key|") }
        prefs[Keys.folderSorts] = if (value == null) cleaned.toSet() else (cleaned + "$key|$value").toSet()
    }

    suspend fun clearFolderSorts() = context.panelDataStore.edit { it[Keys.folderSorts] = emptySet() }

    suspend fun setFontScaleLevel(level: Int) = context.panelDataStore.edit { it[Keys.fontScaleLevel] = level.coerceIn(0, 2) }
    suspend fun setPreserveModifiedTime(on: Boolean) = context.panelDataStore.edit { it[Keys.preserveMtime] = on }

    /** 传输校验档位：NONE / SIZE / HASH */
    suspend fun setVerifyMode(mode: VerifyMode) = context.panelDataStore.edit { it[Keys.verifyMode] = mode.name }

    /** 回收站保留天数（0 = 不按时间清理） */
    suspend fun setTrashRetentionDays(days: Int) =
        context.panelDataStore.edit { it[Keys.trashRetentionDays] = days.coerceIn(0, 3650) }

    /** 回收站容量上限（0 = 不限） */
    suspend fun setTrashMaxBytes(bytes: Long) =
        context.panelDataStore.edit { it[Keys.trashMaxBytes] = bytes.coerceAtLeast(0L) }

    suspend fun setStartAtHome(on: Boolean) = context.panelDataStore.edit { it[Keys.startAtHome] = on }
    suspend fun setListDisplayMode(mode: Int) = context.panelDataStore.edit { it[Keys.listDisplayMode] = mode.coerceIn(0, 1) }
    suspend fun setThumbnailMaxBytes(bytes: Long) = context.panelDataStore.edit { it[Keys.thumbMaxBytes] = bytes.coerceAtLeast(0) }
    suspend fun setConfirmExit(on: Boolean) = context.panelDataStore.edit { it[Keys.confirmExit] = on }
    suspend fun setBackupOnSave(on: Boolean) = context.panelDataStore.edit { it[Keys.backupOnSave] = on }
    suspend fun setLocateIncomingOriginal(on: Boolean) =
        context.panelDataStore.edit { it[Keys.locateIncomingOriginal] = on }
    suspend fun setTapRangeSelect(on: Boolean) = context.panelDataStore.edit { it[Keys.tapRangeSelect] = on }

    /** 编辑器「语法」：按扩展名记一条手动选择；[scope] 为 null 表示恢复自动识别。 */
    suspend fun setEditorLangOverride(ext: String, scope: String?) = context.panelDataStore.edit { prefs ->
        val cleaned = (prefs[Keys.editorLangOverrides] ?: emptySet()).filterNot { it.startsWith("$ext|") }
        prefs[Keys.editorLangOverrides] =
            if (scope == null) cleaned.toSet() else (cleaned + "$ext|$scope").toSet()
    }

    // ---------------------------------------------------------------- 编辑器偏好（v2.0.15）

    /** 编辑器「自动换行」：`null` = 清除记忆，回到「按语言默认」。 */
    suspend fun setEditorWordwrap(on: Boolean?) = context.panelDataStore.edit { prefs ->
        val encoded = encodeTriState(on)
        if (encoded == null) prefs.remove(Keys.editorWordwrap) else prefs[Keys.editorWordwrap] = encoded
    }

    suspend fun setEditorFontSize(size: Int) = context.panelDataStore.edit { it[Keys.editorFontSize] = size.coerceIn(10, 28) }

    suspend fun setEditorShowWhitespace(on: Boolean) = context.panelDataStore.edit { it[Keys.editorShowWhitespace] = on }

    suspend fun setEditorMonospace(on: Boolean) = context.panelDataStore.edit { it[Keys.editorMonospace] = on }

    suspend fun setEditorSymbolBar(on: Boolean) = context.panelDataStore.edit { it[Keys.editorSymbolBar] = on }

    suspend fun setEditorIndentGuide(on: Boolean) = context.panelDataStore.edit { it[Keys.editorIndentGuide] = on }

    suspend fun setEditorMagnifier(on: Boolean) = context.panelDataStore.edit { it[Keys.editorMagnifier] = on }

    /**
     * 编辑器「流畅模式」三态：`null` = 恢复「按文件大小自动」（超过阈值自动开），
     * `true` / `false` = 用户显式选择（此后不再自动切换）。
     */
    suspend fun setEditorFluentMode(on: Boolean?) = context.panelDataStore.edit { prefs ->
        val encoded = encodeTriState(on)
        if (encoded == null) prefs.remove(Keys.editorFluentMode) else prefs[Keys.editorFluentMode] = encoded
    }

    /** 编辑器配色：`""` = 跟随应用浅深色，`light` / `dark` = 固定主题。 */
    suspend fun setEditorTheme(theme: String) = context.panelDataStore.edit {
        it[Keys.editorTheme] = sanitizeEditorTheme(theme)
    }

    // ---------------------------------------------------------------- 传输控制（v2.7.0）

    /** 传输限速（字节/秒；0 = 不限）。未知档位一律回落「不限」。 */
    suspend fun setRateLimitBytesPerSec(bytesPerSecond: Long) = context.panelDataStore.edit {
        it[Keys.rateLimitBps] = com.u707t.panelfm.core.common.RateLimitPresets.sanitize(bytesPerSecond)
    }

    /** 仅 Wi-Fi 下传输 */
    suspend fun setTransferWifiOnly(on: Boolean) = context.panelDataStore.edit {
        it[Keys.transferWifiOnly] = on
    }

    /** 「仅 Wi-Fi」子开关：VPN 下也允许传输（A5） */
    suspend fun setTransferAllowVpn(on: Boolean) = context.panelDataStore.edit {
        it[Keys.transferAllowVpn] = on
    }

    /** 传输完成后发系统通知 */
    suspend fun setNotifyOnTransferDone(on: Boolean) = context.panelDataStore.edit {
        it[Keys.notifyTransferDone] = on
    }

    /** 恢复上次的标签页 */
    suspend fun setRestoreTabs(on: Boolean) = context.panelDataStore.edit {
        it[Keys.restoreTabs] = on
    }

    /** 记住每个窗格的活动标签下标（标签页列表在 `tab_session`，这里只存「选中的是哪个」）。 */
    suspend fun saveActiveTabs(left: Int, right: Int) = context.panelDataStore.edit {
        it[Keys.activeTabLeft] = left.coerceAtLeast(0)
        it[Keys.activeTabRight] = right.coerceAtLeast(0)
    }

    suspend fun activeTabs(): Pair<Int, Int> = runCatching {
        val p = context.panelDataStore.data.first()
        (p[Keys.activeTabLeft] ?: 0) to (p[Keys.activeTabRight] ?: 0)
    }.getOrDefault(0 to 0)

    // ---------------------------------------------------------------- 阅读位置与排版（v2.7.0）
    //
    // 位置按文件存（一本书 / 一份 PDF 一条），键用 SHA-1(uri) 而不是原串：
    // 路径可能很长且带特殊字符，直接当键会把 Preferences 撑坏。
    // 排版是全局一份（改一次字号希望所有书都跟着变）。

    /** 一次阅读位置：章 / 页下标 + 百分比。 */
    data class ReadingPosition(val index: Int, val fraction: Float, val at: Long)

    private fun positionKey(uri: String) =
        stringPreferencesKey("reader_pos_" + com.u707t.panelfm.core.common.sha1Hex(uri.toByteArray()))

    suspend fun saveReadingPosition(uri: String, index: Int, fraction: Float) {
        runCatching {
            val encoded = "$index|${fraction.coerceIn(0f, 1f)}|${System.currentTimeMillis()}"
            context.panelDataStore.edit { it[positionKey(uri)] = encoded }
        }
    }

    suspend fun readingPosition(uri: String): ReadingPosition? = runCatching {
        val raw = context.panelDataStore.data.first()[positionKey(uri)] ?: return@runCatching null
        val parts = raw.split('|')
        if (parts.size != 3) return@runCatching null
        ReadingPosition(
            index = parts[0].toIntOrNull() ?: return@runCatching null,
            fraction = (parts[1].toFloatOrNull() ?: return@runCatching null).coerceIn(0f, 1f),
            at = parts[2].toLongOrNull() ?: 0L,
        )
    }.getOrNull()

    suspend fun clearReadingPosition(uri: String) {
        runCatching { context.panelDataStore.edit { it.remove(positionKey(uri)) } }
    }

    /** EPUB 排版：字号档 0..3 / 行距档 0..2 / 主题 paper·sepia·night。 */
    data class EpubStyle(val fontScale: Int = 1, val lineHeight: Int = 1, val theme: String = "paper")

    suspend fun setEpubStyle(style: EpubStyle) = context.panelDataStore.edit { p ->
        p[Keys.epubFontScale] = style.fontScale.coerceIn(0, 3)
        p[Keys.epubLineHeight] = style.lineHeight.coerceIn(0, 2)
        p[Keys.epubTheme] = sanitizeEpubTheme(style.theme)
    }

    suspend fun epubStyle(): EpubStyle = runCatching {
        val p = context.panelDataStore.data.first()
        EpubStyle(
            fontScale = (p[Keys.epubFontScale] ?: 1).coerceIn(0, 3),
            lineHeight = (p[Keys.epubLineHeight] ?: 1).coerceIn(0, 2),
            theme = sanitizeEpubTheme(p[Keys.epubTheme]),
        )
    }.getOrDefault(EpubStyle())

    /** PDF 视图：缩放档（1.0 / 1.5 / 2 / 3 / 4）+ 夜间反色。 */
    data class PdfView(val zoom: Float = 1f, val nightMode: Boolean = false)

    suspend fun setPdfView(view: PdfView) = context.panelDataStore.edit { p ->
        p[Keys.pdfZoom] = view.zoom.coerceIn(PDF_ZOOM_MIN, PDF_ZOOM_MAX)
        p[Keys.pdfNight] = view.nightMode
    }

    suspend fun pdfView(): PdfView = runCatching {
        val p = context.panelDataStore.data.first()
        PdfView(
            zoom = (p[Keys.pdfZoom] ?: 1f).coerceIn(PDF_ZOOM_MIN, PDF_ZOOM_MAX),
            nightMode = p[Keys.pdfNight] ?: false,
        )
    }.getOrDefault(PdfView())

    companion object {
        /** PDF 缩放上限：再大就只是把像素拉糊（渲染本身按 scale 重画，见 pdfRenderSize）。 */
        const val PDF_ZOOM_MIN = 1f
        const val PDF_ZOOM_MAX = 4f

        /** 缩放档位（点按「放大 / 缩小」按这一组跳；不做连续手势缩放：重渲染成本高）。 */
        val PDF_ZOOM_STEPS = listOf(1f, 1.5f, 2f, 3f, 4f)

        val EPUB_THEMES = listOf("paper", "sepia", "night")
    }

    /**
     * MT 的输入框历史（`app:recordKey`）：记一条历史（去重、最近在前、最多 [limit] 条）。
     * 键名用 [RecordKeys] 里的常量，与 MT 的资源键保持一致。
     */
    suspend fun addInputHistory(key: String, value: String, limit: Int = 12) = context.panelDataStore.edit { prefs ->
        val v = value.trim()
        if (v.isEmpty()) return@edit
        val all = (prefs[Keys.inputHistory] ?: emptySet()).filterNot { it.startsWith("$key|") }
        val old = (prefs[Keys.inputHistory] ?: emptySet())
            .firstOrNull { it.startsWith("$key|") }
            ?.substringAfter('|')
            ?.split('\u0001')
            ?.filter { it.isNotBlank() }
            ?: emptyList()
        val merged = (listOf(v) + old.filterNot { it == v }).take(limit)
        prefs[Keys.inputHistory] = (all + "$key|" + merged.joinToString("\u0001")).toSet()
    }

    suspend fun addSearchQuery(query: String) = context.panelDataStore.edit { prefs ->
        val q = query.trim()
        if (q.isEmpty()) return@edit
        val old = (prefs[Keys.searchHistory] ?: "").split('\n').filter { it.isNotBlank() }
        prefs[Keys.searchHistory] = (listOf(q) + old.filterNot { it == q }).take(10).joinToString("\n")
    }

    /** 清空某个 recordKey 的历史（网络工具箱 Ping 的「清空历史」入口用） */
    suspend fun clearInputHistory(key: String) = context.panelDataStore.edit { prefs ->
        prefs[Keys.inputHistory] = (prefs[Keys.inputHistory] ?: emptySet())
            .filterNot { it.startsWith("$key|") }
            .toSet()
    }

    suspend fun saveLastPaths(left: String?, right: String?) = context.panelDataStore.edit { prefs ->
        if (left == null) prefs.remove(Keys.lastLeft) else prefs[Keys.lastLeft] = left
        if (right == null) prefs.remove(Keys.lastRight) else prefs[Keys.lastRight] = right
    }

    /** 异步读上次双列路径（启动不阻塞主线程） */
    suspend fun lastPathsSuspend(): Pair<String?, String?> {
        val p = context.panelDataStore.data.first()
        return p[Keys.lastLeft] to p[Keys.lastRight]
    }

    // ------------------------------------------------------------------ 上次打开的文件

    data class LastOpened(val mode: String, val uri: String, val at: Long)

    /**
     * 记录「当前正打开着的文件」。
     * 退出/被杀时如果这一条还在（用户没主动返回），下次启动会自动回到它 ——
     * 覆盖「看视频时被系统杀掉」「直接退出 App」两种场景。
     *
     * @return 本次记录的时间戳；加载租约（[markPreviewOpenLease]）用它配对。
     */
    suspend fun saveLastOpenedPreview(mode: String, uri: String): Long {
        val at = System.currentTimeMillis()
        context.panelDataStore.edit { prefs ->
            prefs[Keys.lastOpenedPreview] = "$mode|$uri|$at"
        }
        return at
    }

    /**
     * 打开预览时先记一条「加载租约」，加载完成后由 [clearPreviewOpenLease] 撤回。
     *
     * 进程如果在加载期间被系统杀掉（ANR / OOM / 卡死），租约还留着 —— 下次启动据此
     * 判定「上次打开没走完」，跳过自动恢复再试一遍同一个文件（v2.8.8 循环闪退修复）。
     */
    suspend fun markPreviewOpenLease(at: Long) = context.panelDataStore.edit { prefs ->
        prefs[Keys.previewOpenLease] = at
    }

    /** 撤回加载租约。传 null 无条件清；传时间只清仍是这次打开的那条（避免误删新记录）。 */
    suspend fun clearPreviewOpenLease(expectedAt: Long? = null) = context.panelDataStore.edit { prefs ->
        if (expectedAt == null || prefs[Keys.previewOpenLease] == expectedAt) prefs.remove(Keys.previewOpenLease)
    }

    suspend fun previewOpenLease(): Long? = context.panelDataStore.data.first()[Keys.previewOpenLease]

    /**
     * 用户主动离开预览（返回）→ 不再是「打开着的文件」，下次启动不自动跳回。
     *
     * [expectedUri] 非空时只清「仍匹配该 uri」的那条记录：离开（onDispose 异步清理）与
     * 下一次打开（save）之间没有顺序保证，无条件清理可能把刚保存的新记录误删
     * （2026-10-08 重审 §2）。
     * [expectedAt] 用于启动恢复：连保存时间一起匹配，避免清掉稍后手动打开同一 URI 的记录。
     */
    suspend fun clearLastOpenedPreview(expectedUri: String? = null, expectedAt: Long? = null) = context.panelDataStore.edit { prefs ->
        if (expectedUri == null) {
            prefs.remove(Keys.lastOpenedPreview)
            return@edit
        }
        val raw = prefs[Keys.lastOpenedPreview] ?: return@edit
        if (previewRecordMatches(raw, expectedUri, expectedAt)) prefs.remove(Keys.lastOpenedPreview)
    }

    suspend fun lastOpenedPreview(): LastOpened? =
        context.panelDataStore.data.first()[Keys.lastOpenedPreview]?.let { raw ->
            val first = raw.indexOf('|')
            val last = raw.lastIndexOf('|')
            if (first <= 0 || last <= first) return@let null
            val at = raw.substring(last + 1).toLongOrNull() ?: return@let null
            LastOpened(
                mode = raw.substring(0, first),
                uri = raw.substring(first + 1, last),
                at = at,
            )
        }

    suspend fun setHomePath(uri: String?) = context.panelDataStore.edit { prefs ->
        if (uri == null) prefs.remove(Keys.homePath) else prefs[Keys.homePath] = uri
    }
}

/**
 * 解析编辑器「语法」覆盖的一条记录（`ext|scope`）。
 *
 * 空扩展名（Makefile 之类无后缀文件）是合法键——旧实现 `idx <= 0` 会把它整条丢弃，
 * 导致这类文件的手动语法选择「存不回来」（2026-10-08 重审 §3 · 🔵10）。
 */
internal fun parseLangOverride(line: String): Pair<String, String>? {
    val idx = line.indexOf('|')
    if (idx < 0) return null
    return line.substring(0, idx) to line.substring(idx + 1)
}

/**
 * 编辑器偏好的三态编解码（v2.0.15）：
 * `"on"` / `"off"` 是用户显式设置，缺省（老数据 / 清空记忆）返回 `null` ——
 * 「自动换行」按语言默认、「流畅模式」按文件大小自动。
 */
internal fun parseTriState(raw: String?): Boolean? = when (raw) {
    "on" -> true
    "off" -> false
    else -> null
}

/** [parseTriState] 的逆；`null` = 不带值（调用方负责删除键）。 */
internal fun encodeTriState(on: Boolean?): String? = when (on) {
    null -> null
    true -> "on"
    false -> "off"
}

/**
 * 从「原生值」解析三态（用于踩过类型变更的键）：
 * v2.0.15 的 `editor_fluent_mode` 是布尔键，v2.0.16 改成三态字符串键，
 * 而 DataStore 的 `Key` 只按名字比较 —— 直接按新类型读老数据会 `ClassCastException`，
 * 所以这条路允许 Boolean（老数据）与 String（新数据）两种形态。
 */
internal fun parseTriStateValue(raw: Any?): Boolean? = when (raw) {
    is Boolean -> raw
    is String -> parseTriState(raw)
    else -> null
}

/** 编辑器配色白名单：只认 `light` / `dark`，其余（空串 / 未知值 / 脏数据）= 跟随应用。 */
internal fun sanitizeEditorTheme(raw: String?): String = if (raw == "light" || raw == "dark") raw else ""

/** EPUB 阅读主题白名单：`paper` / `sepia` / `night`，其余一律回落纸白。 */
internal fun sanitizeEpubTheme(raw: String?): String =
    if (raw == "sepia" || raw == "night") raw else "paper"
