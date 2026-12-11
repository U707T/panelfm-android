package com.u707t.panelfm.core.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.u707t.panelfm.core.common.Logx
import com.u707t.panelfm.core.model.SortBy
import com.u707t.panelfm.core.model.VerifyMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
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

    /**
     * 单键读取容错（审计 🟡1 的同族风险 / P2-1）：DataStore 的 Key 只按**名字**比较，某个键历史上
     * 换过类型时（如 `editor_fluent_mode` 从布尔改成三态字符串），按新类型读会抛 `ClassCastException`。
     *
     * ⚠️ 必须是 `inline reified` + [prefValueOrNull]（`as?`）：`Preferences.get` 的类型是擦除的，
     * 普通泛型写法会把 `checkcast` 留在**调用点**（`map` 里、`try` 之外），异常照样穿出去；
     * `reified` 让判定变成运行时的 `instanceof`，类型不符只回落**该键**的默认值。
     */
    private inline fun <reified T> read(p: Preferences, key: Preferences.Key<T>): T? = try {
        p.get(key).prefValueOrNull<T>()
    } catch (e: Exception) {
        Logx.w("PrefsStore", "pref ${key.name} unreadable, using default: ${e.message}")
        null
    }

    val settings: Flow<AppSettings> = context.panelDataStore.data
        // 读侧 IOException（文件被删 / 不可读 / 存储卸载）不能让整条流结束：
        // 旧实现直接 map，异常穿出 Flow → 两个收集方（AppContainer / BrowserController）静默结束，
        // `settingsReady` 永不 complete（await 永久挂起，冷启动与标签恢复整段不执行）。
        .recoverIo(onError = { Logx.e("PrefsStore", "settings read failed: ${it.message}", it) }) {
            emptyPreferences()
        }
        .map { p ->
            AppSettings(
                themeMode = runCatching {
                    ThemeMode.valueOf(read(p, Keys.theme) ?: ThemeMode.SYSTEM.name)
                }.getOrDefault(ThemeMode.SYSTEM),
                themePreset = read(p, Keys.themePreset) ?: "mt",
                dynamicColor = read(p, Keys.dynamicColor) ?: false,
                showHidden = read(p, Keys.showHidden) ?: false,
                sortBy = runCatching {
                    SortBy.valueOf(read(p, Keys.sortBy) ?: SortBy.NAME.name)
                }.getOrDefault(SortBy.NAME),
                sortAscending = read(p, Keys.sortAsc) ?: true,
                dirsFirst = read(p, Keys.dirsFirst) ?: true,
                maxConcurrentTasks = read(p, Keys.maxConcurrent) ?: 2,
                thumbnailsOnMobile = read(p, Keys.thumbsMobile) ?: false,
                // 老数据没有 browse_mode 键：退回旧的「默认单列显示」布尔值，
                // 否则曾开启该开关的用户会突然变成双列（静默改掉用户的既有选择）。
                // ⚠️ `single_column` 只剩这一处迁移读取（v2.1.4 删掉 useSingleColumn 字段与写入口后，
                //    仍然要能读回 v1.x 的存量数据）。
                browseMode = read(p, Keys.browseMode)
                    ?: if (read(p, Keys.singleColumn) == true) "SINGLE" else "DUAL",
                userAgent = read(p, Keys.userAgent) ?: "PanelFM/0.1 (Android)",
                trustSelfSigned = read(p, Keys.trustSelfSigned) ?: false,
                homePath = read(p, Keys.homePath),
                showSeconds = read(p, Keys.showSeconds) ?: false,
                bookmarkSwipe = read(p, Keys.bookmarkSwipe) ?: true,
                backgroundPlay = read(p, Keys.backgroundPlay) ?: false,
                // 边界从右数（值固定 3 段）：目录名本身带 `|` 也能读回来（审计 🟡3）
                folderSorts = (read(p, Keys.folderSorts) ?: emptySet())
                    .mapNotNull { line -> decodeFolderSort(line) }
                    .toMap(),
                searchHistory = (read(p, Keys.searchHistory) ?: "").split('\n').filter { it.isNotBlank() },
                fontScaleLevel = read(p, Keys.fontScaleLevel) ?: 1,
                preserveModifiedTime = read(p, Keys.preserveMtime) ?: true,
                verifyMode = runCatching {
                    VerifyMode.valueOf(read(p, Keys.verifyMode) ?: VerifyMode.SIZE.name)
                }.getOrDefault(VerifyMode.SIZE),
                trashRetentionDays = (read(p, Keys.trashRetentionDays) ?: 0).coerceIn(0, 3650),
                trashMaxBytes = (read(p, Keys.trashMaxBytes) ?: 0L).coerceAtLeast(0L),
                startAtHome = read(p, Keys.startAtHome) ?: false,
                // 旧三档 → 新两档：只有旧值 1（权限+大小）保留为「权限」，其余（含旧默认 2）归到「时间」
                listDisplayMode = if ((read(p, Keys.listDisplayMode) ?: 0) == 1) 1 else 0,
                thumbnailMaxBytes = read(p, Keys.thumbMaxBytes) ?: (3L * 1024 * 1024),
                confirmExit = read(p, Keys.confirmExit) ?: false,
                backupOnSave = read(p, Keys.backupOnSave) ?: false,
                locateIncomingOriginal = read(p, Keys.locateIncomingOriginal) ?: true,
                tapRangeSelect = read(p, Keys.tapRangeSelect) ?: false,
                editorLangOverrides = (read(p, Keys.editorLangOverrides) ?: emptySet())
                    .mapNotNull { line -> parseLangOverride(line) }
                    .toMap(),
                // 编辑器偏好：缺省 → 「未设置」，由界面按语言默认（见 EDITOR-ENGINE.md）
                editorWordwrap = parseTriState(read(p, Keys.editorWordwrap)),
                editorFontSize = (read(p, Keys.editorFontSize) ?: 14).coerceIn(10, 28),
                editorShowWhitespace = read(p, Keys.editorShowWhitespace) ?: false,
                editorMonospace = read(p, Keys.editorMonospace) ?: true,
                editorSymbolBar = read(p, Keys.editorSymbolBar) ?: false,
                editorIndentGuide = read(p, Keys.editorIndentGuide) ?: true,
                editorMagnifier = read(p, Keys.editorMagnifier) ?: true,
                // 「流畅模式」三态：v2.0.15 曾把同一个键写成布尔值——DataStore 的 Key 只按**名字**比较，
                // 类型换了以后再按 String 读会 ClassCastException（整条设置流全崩）。
                // 这里用 asMap() 按键名取原生值，Boolean（老数据）与 String（新数据）都读得回来。
                editorFluentMode = parseTriStateValue(
                    runCatching { p.asMap()[Keys.editorFluentMode] }.getOrNull(),
                ),
                editorTheme = sanitizeEditorTheme(read(p, Keys.editorTheme)),
                rateLimitBytesPerSec = com.u707t.panelfm.core.common.RateLimitPresets.sanitize(
                    read(p, Keys.rateLimitBps) ?: 0L,
                ),
                transferWifiOnly = read(p, Keys.transferWifiOnly) ?: false,
                transferAllowVpn = read(p, Keys.transferAllowVpn) ?: true,
                notifyOnTransferDone = read(p, Keys.notifyTransferDone) ?: true,
                restoreTabs = read(p, Keys.restoreTabs) ?: true,
                inputHistory = (read(p, Keys.inputHistory) ?: emptySet())
                    .mapNotNull { line ->
                        val idx = line.indexOf('|')
                        if (idx <= 0) null
                        else line.substring(0, idx) to line.substring(idx + 1).split('\u0001').filter { it.isNotBlank() }
                    }
                    .toMap(),
            )
        }

    // ------------------------------------------------------------------ 写入出口
    //
    // 审计 🟡2：旧实现的每个 set* 都直连 `panelDataStore.edit {}`，磁盘满 / DataStore 不可写时
    // 异常一路逃到 Compose 的 `rememberCoroutineScope`（那里没人接 → 进程退出），
    // 或开关静默弹回。现在统一走 [write]：失败只记日志 + 返回 false，并把失败广播给界面。

    /**
     * 写入失败广播：设置页收集它弹出「设置未保存：存储不可写」。
     *
     * 为什么用广播而不是让每个调用点检查返回值：`set*` 的调用点有 30+ 处，散落在设置页 /
     * 主页 / 编辑器 / 浏览器；广播保证「不检查返回值的调用方」也能给出可见提示，
     * 需要区分成败的调用方仍可直接用返回的 Boolean。
     */
    private val _writeFailures = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val writeFailures: SharedFlow<Unit> = _writeFailures.asSharedFlow()

    /** 统一的写入出口：返回 false = **没写进磁盘**（调用方必须提示，不能当成功）。 */
    private suspend fun write(block: suspend (MutablePreferences) -> Unit): Boolean = guardWrite(
        report = { e ->
            Logx.e("PrefsStore", "settings write failed: ${e.message}", e)
            _writeFailures.tryEmit(Unit)
        },
    ) {
        context.panelDataStore.edit { block(it) }
    }

    suspend fun setTheme(mode: ThemeMode): Boolean = write { it[Keys.theme] = mode.name }
    suspend fun setThemePreset(id: String): Boolean = write { it[Keys.themePreset] = id }
    suspend fun setDynamicColor(on: Boolean): Boolean = write { it[Keys.dynamicColor] = on }
    suspend fun setShowHidden(on: Boolean): Boolean = write { it[Keys.showHidden] = on }
    suspend fun setSort(by: SortBy, ascending: Boolean): Boolean = write {
        it[Keys.sortBy] = by.name
        it[Keys.sortAsc] = ascending
    }
    suspend fun setDirsFirst(on: Boolean): Boolean = write { it[Keys.dirsFirst] = on }
    suspend fun setMaxConcurrent(n: Int): Boolean = write { it[Keys.maxConcurrent] = n.coerceIn(1, 4) }
    suspend fun setThumbsOnMobile(on: Boolean): Boolean = write { it[Keys.thumbsMobile] = on }

    /** 浏览模式（AUTO / SINGLE / DUAL）。 */
    suspend fun setBrowseMode(mode: String): Boolean = write {
        it[Keys.browseMode] = mode
        // 兼容键：只为「降级回 v1.x / v2.1.3 及更早版本」保留，本版本只读一次做迁移
        it[Keys.singleColumn] = (mode == "SINGLE")
    }
    suspend fun setUserAgent(ua: String): Boolean = write { it[Keys.userAgent] = ua }
    suspend fun setTrustSelfSigned(on: Boolean): Boolean = write { it[Keys.trustSelfSigned] = on }

    suspend fun setShowSeconds(on: Boolean): Boolean = write { it[Keys.showSeconds] = on }
    suspend fun setBookmarkSwipe(on: Boolean): Boolean = write { it[Keys.bookmarkSwipe] = on }

    /** 「自动后台播放」：只写这一个键，缺省（从未设置）时读取端按 `false` 处理 */
    suspend fun setBackgroundPlay(on: Boolean): Boolean = write { it[Keys.backgroundPlay] = on }

    /**
     * 按文件夹记忆排序：value == null 表示清除该文件夹的规则。
     *
     * 写侧与读侧同源（[encodeFolderSort] / [decodeFolderSort]）：目录名里带 `|` 也能读回来。
     * 命中判断按**解码后的 key** 比较（而不是 `startsWith("$key|")`）：
     * 后者会把 `a` 的规则清到 `a|b` 这条规则头上（目录名本身含 `|` 时两者互相前缀）。
     */
    suspend fun setFolderSort(key: String, value: String?): Boolean = write { prefs ->
        val cleaned = (prefs[Keys.folderSorts] ?: emptySet())
            .filterNot { it == key || decodeFolderSort(it)?.first == key }
        prefs[Keys.folderSorts] =
            if (value == null) cleaned.toSet() else (cleaned + encodeFolderSort(key, value)).toSet()
    }

    suspend fun clearFolderSorts(): Boolean = write { it[Keys.folderSorts] = emptySet() }

    suspend fun setFontScaleLevel(level: Int): Boolean = write { it[Keys.fontScaleLevel] = level.coerceIn(0, 2) }
    suspend fun setPreserveModifiedTime(on: Boolean): Boolean = write { it[Keys.preserveMtime] = on }

    /** 传输校验档位：NONE / SIZE / HASH */
    suspend fun setVerifyMode(mode: VerifyMode): Boolean = write { it[Keys.verifyMode] = mode.name }

    /** 回收站保留天数（0 = 不按时间清理） */
    suspend fun setTrashRetentionDays(days: Int): Boolean =
        write { it[Keys.trashRetentionDays] = days.coerceIn(0, 3650) }

    /** 回收站容量上限（0 = 不限） */
    suspend fun setTrashMaxBytes(bytes: Long): Boolean =
        write { it[Keys.trashMaxBytes] = bytes.coerceAtLeast(0L) }

    suspend fun setStartAtHome(on: Boolean): Boolean = write { it[Keys.startAtHome] = on }
    suspend fun setListDisplayMode(mode: Int): Boolean = write { it[Keys.listDisplayMode] = mode.coerceIn(0, 1) }
    suspend fun setThumbnailMaxBytes(bytes: Long): Boolean = write { it[Keys.thumbMaxBytes] = bytes.coerceAtLeast(0) }
    suspend fun setConfirmExit(on: Boolean): Boolean = write { it[Keys.confirmExit] = on }
    suspend fun setBackupOnSave(on: Boolean): Boolean = write { it[Keys.backupOnSave] = on }
    suspend fun setLocateIncomingOriginal(on: Boolean): Boolean =
        write { it[Keys.locateIncomingOriginal] = on }
    suspend fun setTapRangeSelect(on: Boolean): Boolean = write { it[Keys.tapRangeSelect] = on }

    /** 编辑器「语法」：按扩展名记一条手动选择；[scope] 为 null 表示恢复自动识别。 */
    suspend fun setEditorLangOverride(ext: String, scope: String?): Boolean = write { prefs ->
        val cleaned = (prefs[Keys.editorLangOverrides] ?: emptySet()).filterNot { it.startsWith("$ext|") }
        prefs[Keys.editorLangOverrides] =
            if (scope == null) cleaned.toSet() else (cleaned + "$ext|$scope").toSet()
    }

    // ---------------------------------------------------------------- 编辑器偏好（v2.0.15）

    /** 编辑器「自动换行」：`null` = 清除记忆，回到「按语言默认」。 */
    suspend fun setEditorWordwrap(on: Boolean?): Boolean = write { prefs ->
        val encoded = encodeTriState(on)
        if (encoded == null) prefs.remove(Keys.editorWordwrap) else prefs[Keys.editorWordwrap] = encoded
    }

    suspend fun setEditorFontSize(size: Int): Boolean = write { it[Keys.editorFontSize] = size.coerceIn(10, 28) }

    suspend fun setEditorShowWhitespace(on: Boolean): Boolean = write { it[Keys.editorShowWhitespace] = on }

    suspend fun setEditorMonospace(on: Boolean): Boolean = write { it[Keys.editorMonospace] = on }

    suspend fun setEditorSymbolBar(on: Boolean): Boolean = write { it[Keys.editorSymbolBar] = on }

    suspend fun setEditorIndentGuide(on: Boolean): Boolean = write { it[Keys.editorIndentGuide] = on }

    suspend fun setEditorMagnifier(on: Boolean): Boolean = write { it[Keys.editorMagnifier] = on }

    /**
     * 编辑器「流畅模式」三态：`null` = 恢复「按文件大小自动」（超过阈值自动开），
     * `true` / `false` = 用户显式选择（此后不再自动切换）。
     */
    suspend fun setEditorFluentMode(on: Boolean?): Boolean = write { prefs ->
        val encoded = encodeTriState(on)
        if (encoded == null) prefs.remove(Keys.editorFluentMode) else prefs[Keys.editorFluentMode] = encoded
    }

    /** 编辑器配色：`""` = 跟随应用浅深色，`light` / `dark` = 固定主题。 */
    suspend fun setEditorTheme(theme: String): Boolean = write {
        it[Keys.editorTheme] = sanitizeEditorTheme(theme)
    }

    // ---------------------------------------------------------------- 传输控制（v2.7.0）

    /** 传输限速（字节/秒；0 = 不限）。未知档位一律回落「不限」。 */
    suspend fun setRateLimitBytesPerSec(bytesPerSecond: Long): Boolean = write {
        it[Keys.rateLimitBps] = com.u707t.panelfm.core.common.RateLimitPresets.sanitize(bytesPerSecond)
    }

    /** 仅 Wi-Fi 下传输 */
    suspend fun setTransferWifiOnly(on: Boolean): Boolean = write {
        it[Keys.transferWifiOnly] = on
    }

    /** 「仅 Wi-Fi」子开关：VPN 下也允许传输（A5） */
    suspend fun setTransferAllowVpn(on: Boolean): Boolean = write {
        it[Keys.transferAllowVpn] = on
    }

    /** 传输完成后发系统通知 */
    suspend fun setNotifyOnTransferDone(on: Boolean): Boolean = write {
        it[Keys.notifyTransferDone] = on
    }

    /** 恢复上次的标签页 */
    suspend fun setRestoreTabs(on: Boolean): Boolean = write {
        it[Keys.restoreTabs] = on
    }

    /** 记住每个窗格的活动标签下标（标签页列表在 `tab_session`，这里只存「选中的是哪个」）。 */
    suspend fun saveActiveTabs(left: Int, right: Int): Boolean = write {
        it[Keys.activeTabLeft] = left.coerceAtLeast(0)
        it[Keys.activeTabRight] = right.coerceAtLeast(0)
    }

    suspend fun activeTabs(): Pair<Int, Int> = runCatching {
        val p = context.panelDataStore.data.first()
        (read(p, Keys.activeTabLeft) ?: 0) to (read(p, Keys.activeTabRight) ?: 0)
    }.getOrDefault(0 to 0)

    // ---------------------------------------------------------------- 阅读位置与排版（v2.7.0）
    //
    // 位置按文件存（一本书 / 一份 PDF 一条），键用 SHA-1(uri) 而不是原串：
    // 路径可能很长且带特殊字符，直接当键会把 Preferences 撑坏。
    // 排版是全局一份（改一次字号希望所有书都跟着变）。

    /** 一次阅读位置：章 / 页下标 + 百分比。 */
    data class ReadingPosition(val index: Int, val fraction: Float, val at: Long)

    // 键名同源于 [ReaderPositionRetention.PREFIX]（回收逻辑按前缀筛键，两处不能各写一份）
    private fun positionKey(uri: String) = stringPreferencesKey(
        ReaderPositionRetention.keyName(com.u707t.panelfm.core.common.sha1Hex(uri.toByteArray())),
    )

    /**
     * 记住一次阅读位置。
     *
     * [finished] 由**调用方按整本书的语义**判定（EPUB：最后一章滚到底；PDF：停在最后一页）：
     *   - EPUB 的 [fraction] 是**章内滚动比例**，不是整书进度。旧实现把 `fraction >= 0.99`
     *     当「读完」→ 把第 3 章滚到底就删掉整本的续读点，下次打开回到第 1 章 0%
     *     ——静默的进度丢失，比不清理更糟（审计 P1-1）；
     *   - PDF 停在最后一页也删（读完的语义），但页数解析不到时不会误判。
     * 不传 [finished]（默认 false）= 永不自动清理，增长由 [ReaderPositionRetention.MAX_ENTRIES]
     * 兜住，所以也不会回到「只增不减」。
     *
     * 另：键数超过 [ReaderPositionRetention.MAX_ENTRIES] 时，在**同一次** edit 里按时间戳裁掉最旧的。
     */
    suspend fun saveReadingPosition(
        uri: String,
        index: Int,
        fraction: Float,
        finished: Boolean = false,
    ): Boolean {
        if (finished) {
            // 读完了：不留位置，并把这本的旧键删掉（返回值直通「有没有删掉」）
            return clearReadingPosition(uri)
        }
        val encoded = "$index|${fraction.coerceIn(0f, 1f)}|${System.currentTimeMillis()}"
        return write { prefs ->
            prefs[positionKey(uri)] = encoded
            pruneReaderPositions(prefs)
        }
    }

    /** 只留最近 [ReaderPositionRetention.MAX_ENTRIES] 条位置记录（同一事务内完成，不额外 IO）。 */
    @Suppress("UNCHECKED_CAST")
    private fun pruneReaderPositions(prefs: MutablePreferences) {
        // asMap() 是内部 map 的活视图：先 filter 出副本，再边遍历边删才不会并发修改
        val entries = prefs.asMap().entries
            .filter { it.key.name.startsWith(ReaderPositionRetention.PREFIX) }
        val overflow = ReaderPositionRetention.overflow(entries.size)
        if (overflow <= 0) return
        entries
            .sortedBy { ReaderPositionRetention.timestampOf(it.value) }
            .take(overflow)
            .forEach { (key, _) -> prefs.remove(key as Preferences.Key<String>) }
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

    suspend fun clearReadingPosition(uri: String): Boolean =
        write { it.remove(positionKey(uri)) }

    /** EPUB 排版：字号档 0..3 / 行距档 0..2 / 主题 paper·sepia·night。 */
    data class EpubStyle(val fontScale: Int = 1, val lineHeight: Int = 1, val theme: String = "paper")

    suspend fun setEpubStyle(style: EpubStyle): Boolean = write { p ->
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

    suspend fun setPdfView(view: PdfView): Boolean = write { p ->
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
    suspend fun addInputHistory(key: String, value: String, limit: Int = 12): Boolean = write { prefs ->
        val v = value.trim()
        if (v.isEmpty()) return@write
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

    suspend fun addSearchQuery(query: String): Boolean = write { prefs ->
        val q = query.trim()
        if (q.isEmpty()) return@write
        val old = (prefs[Keys.searchHistory] ?: "").split('\n').filter { it.isNotBlank() }
        prefs[Keys.searchHistory] = (listOf(q) + old.filterNot { it == q }).take(10).joinToString("\n")
    }

    /** 清空某个 recordKey 的历史（网络工具箱 Ping 的「清空历史」入口用） */
    suspend fun clearInputHistory(key: String): Boolean = write { prefs ->
        prefs[Keys.inputHistory] = (prefs[Keys.inputHistory] ?: emptySet())
            .filterNot { it.startsWith("$key|") }
            .toSet()
    }

    suspend fun saveLastPaths(left: String?, right: String?): Boolean = write { prefs ->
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
        write { prefs -> prefs[Keys.lastOpenedPreview] = "$mode|$uri|$at" }
        return at
    }

    /**
     * 打开预览时先记一条「加载租约」，加载完成后由 [clearPreviewOpenLease] 撤回。
     *
     * 进程如果在加载期间被系统杀掉（ANR / OOM / 卡死），租约还留着 —— 下次启动据此
     * 判定「上次打开没走完」，跳过自动恢复再试一遍同一个文件（v2.8.8 循环闪退修复）。
     */
    suspend fun markPreviewOpenLease(at: Long): Boolean = write { prefs ->
        prefs[Keys.previewOpenLease] = at
    }

    /** 撤回加载租约。传 null 无条件清；传时间只清仍是这次打开的那条（避免误删新记录）。 */
    suspend fun clearPreviewOpenLease(expectedAt: Long? = null): Boolean = write { prefs ->
        if (expectedAt == null || prefs[Keys.previewOpenLease] == expectedAt) prefs.remove(Keys.previewOpenLease)
    }

    suspend fun previewOpenLease(): Long? = runCatching {
        val p = context.panelDataStore.data.first()
        read(p, Keys.previewOpenLease)
    }.getOrNull()

    /**
     * 用户主动离开预览（返回）→ 不再是「打开着的文件」，下次启动不自动跳回。
     *
     * [expectedUri] 非空时只清「仍匹配该 uri」的那条记录：离开（onDispose 异步清理）与
     * 下一次打开（save）之间没有顺序保证，无条件清理可能把刚保存的新记录误删
     * （2026-10-08 重审 §2）。
     * [expectedAt] 用于启动恢复：连保存时间一起匹配，避免清掉稍后手动打开同一 URI 的记录。
     */
    suspend fun clearLastOpenedPreview(expectedUri: String? = null, expectedAt: Long? = null): Boolean =
        write { prefs ->
            if (expectedUri == null) {
                prefs.remove(Keys.lastOpenedPreview)
                return@write
            }
            val raw = prefs[Keys.lastOpenedPreview] ?: return@write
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

    suspend fun setHomePath(uri: String?): Boolean = write { prefs ->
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
