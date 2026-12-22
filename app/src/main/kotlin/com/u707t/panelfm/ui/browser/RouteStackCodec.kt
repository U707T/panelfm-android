package com.u707t.panelfm.ui.browser

import com.u707t.panelfm.core.vfs.VfsUri

// ================================================================================================
// 路由栈的**可持久化**形态（审计 🟡：Activity 重建后回落到浏览页）
//
// AppRoot 的路由栈原来是 `remember { mutableStateOf(listOf(Screen.Browser)) }`：改字号 / 语言 /
// 密度、分屏、低内存回收都会重建 Activity，栈随之清零 —— 用户正在看的预览 / 编辑器 / 设置页
// 全没了（编辑器还有草稿兜底，但用户仍要自己重新点进同一个文件）。
//
// 这里只做「可序列化最小栈」的编解码与降级规则，**不引用 Compose / Screen**：
//  - AppRoot 负责 `Screen ↔ SavedRoute` 映射（那是唯一知道各页构造参数的地方）；
//  - 本文件负责：token 编解码、哪些页可保存、恢复时如何降级/截断（纯函数，单测见
//    `RouteStackCodecTest`）。
//
// 为什么放在 ui/browser：AppRoot.kt 是 Compose 文件、无法进纯 JVM 测试；路由 token 的语法与
// 降级规则必须能被单测钉住，因此落到本单元负责的 pure-friendly 目录。
//
// 序列化格式（`rememberSaveable` 的 Saver 产出 `ArrayList<String>`，Bundle 可装）：
//   v1 \u0000 <kind> [ \u0000 <arg> ... ]
//   例：`v1\u0000browser` / `v1\u0000preview\u0000EDITOR\u0000local://root//sdcard/a.txt`
//       `v1\u0000diff\u0000<left>\u0000<right>` / `v1\u0000connedit\u000012`
// 用 `\u0000` 而不是 `|` / `,`：文件名里完全可能出现那些字符，NUL 不会（仓库里
// `ResumeDao` 的复合 key 也是这个约定）。
// ================================================================================================

/** token 语法版本；将来改格式就升版本，旧 token 一律丢弃（降级到浏览页）而不是猜。 */
internal const val ROUTE_TOKEN_VERSION = "v1"

private const val SEP = '\u0000'

/**
 * 可持久化的路由（**最小化**：只留能重建页面的字段）。
 *
 * 刻意不含的：
 *  - `ConnectionEdit` 的 `prefillHost / prefillPort / initialType` —— 那是「从局域网扫描带过来的
 *    一次性草稿」，恢复时置空（见 [SavedRoute.ConnectionEdit]）；
 *  - `Preview` 的 `PreviewRequest` 其它字段 —— 只有 `uri + mode` 能重建；
 *  - 编辑器正文 —— 正文只在草稿里（进程被杀时栈也回不来，草稿才是兜底）。
 */
internal sealed interface SavedRoute {
    data object Browser : SavedRoute
    data object Home : SavedRoute
    data object Tasks : SavedRoute
    data object Settings : SavedRoute
    data object Bookmarks : SavedRoute
    data object LanScan : SavedRoute
    data object NetToolbox : SavedRoute
    data object TextToolbox : SavedRoute
    data object Trash : SavedRoute
    data object Apps : SavedRoute
    data object Remote : SavedRoute
    data object Resume : SavedRoute

    /**
     * 连接编辑页。**只有带 id 的（编辑已存在连接）才可保存**：
     * 新建表单依赖 `prefill* / initialType` 这些一次性输入，恢复成空表单没有意义 →
     * [encodeRoute] 返回 null，整条栈在此截断（用户回到进入表单之前的页面）。
     */
    data class ConnectionEdit(val connectionId: Long?) : SavedRoute

    /** 预览 / 编辑器：`mode` 保留原始枚举名，认不出时由 AppRoot 退回 AUTO。 */
    data class Preview(val uri: String, val mode: String) : SavedRoute

    /** 文本对比：两侧 URI 都必须能解析。 */
    data class TextDiff(val left: String, val right: String) : SavedRoute
}

/**
 * 单页 → token；null = 这条页不可保存（栈在此截断）。
 *
 * ⚠️ 载荷里**不能含分隔符**（NUL）：`Preview("local://root/a\u0000b")` 编码后会被拆成
 * 两段，恢复出来变成 `Preview("local://root/a")` —— 静默指向**另一个文件**。
 * 编码侧遇到含 NUL 的载荷一律判「不可保存」（宁可截断这一页，也不给一个错的路径）。
 */
internal fun encodeRoute(route: SavedRoute): String? {
    val body = when (route) {
        SavedRoute.Browser -> "browser"
        SavedRoute.Home -> "home"
        SavedRoute.Tasks -> "tasks"
        SavedRoute.Settings -> "settings"
        SavedRoute.Bookmarks -> "bookmarks"
        SavedRoute.LanScan -> "lanscan"
        SavedRoute.NetToolbox -> "nettoolbox"
        SavedRoute.TextToolbox -> "texttoolbox"
        SavedRoute.Trash -> "trash"
        SavedRoute.Apps -> "apps"
        SavedRoute.Remote -> "remote"
        SavedRoute.Resume -> "resume"
        // 新建连接表单（id 为空）不可保存：见此类 KDoc
        is SavedRoute.ConnectionEdit -> route.connectionId?.takeIf { it > 0 }?.let { "connedit${SEP}$it" } ?: return null
        is SavedRoute.Preview -> {
            if (route.mode.hasSeparator() || route.uri.hasSeparator()) return null
            "preview${SEP}${route.mode}${SEP}${route.uri}"
        }
        is SavedRoute.TextDiff -> {
            if (route.left.hasSeparator() || route.right.hasSeparator()) return null
            "diff${SEP}${route.left}${SEP}${route.right}"
        }
    }
    return "$ROUTE_TOKEN_VERSION$SEP$body"
}

/**
 * token → 单页；null = 格式不认（旧版本 / 脏数据 / 缺参数 / **多出来的段**）。
 *
 * 段数必须**精确**匹配：`v1\u0000preview\u0000AUTO\u0000local://root/a\u0000b` 这种多一段的
 * token 只可能来自「编码时载荷里带了 NUL」或外部脏数据 —— 直接判不认并截断，
 * 绝不按前几段拼出一个「看起来合法、其实指向别处」的页。
 */
internal fun decodeRoute(token: String): SavedRoute? {
    val parts = token.split(SEP)
    if (parts.size < 2 || parts[0] != ROUTE_TOKEN_VERSION) return null
    val kind = parts[1]
    return when (kind) {
        "browser" -> SavedRoute.Browser.takeIf { parts.size == 2 }
        "home" -> SavedRoute.Home.takeIf { parts.size == 2 }
        "tasks" -> SavedRoute.Tasks.takeIf { parts.size == 2 }
        "settings" -> SavedRoute.Settings.takeIf { parts.size == 2 }
        "bookmarks" -> SavedRoute.Bookmarks.takeIf { parts.size == 2 }
        "lanscan" -> SavedRoute.LanScan.takeIf { parts.size == 2 }
        "nettoolbox" -> SavedRoute.NetToolbox.takeIf { parts.size == 2 }
        "texttoolbox" -> SavedRoute.TextToolbox.takeIf { parts.size == 2 }
        "trash" -> SavedRoute.Trash.takeIf { parts.size == 2 }
        "apps" -> SavedRoute.Apps.takeIf { parts.size == 2 }
        "remote" -> SavedRoute.Remote.takeIf { parts.size == 2 }
        "resume" -> SavedRoute.Resume.takeIf { parts.size == 2 }
        "connedit" -> parts.getOrNull(2)?.toLongOrNull()?.let { SavedRoute.ConnectionEdit(it) }
            ?.takeIf { parts.size == 3 }
        "preview" -> {
            if (parts.size != 4) return null
            val mode = parts.getOrNull(2) ?: return null
            val uri = parts.getOrNull(3)?.takeIf { it.isNotBlank() } ?: return null
            SavedRoute.Preview(uri, mode)
        }
        "diff" -> {
            if (parts.size != 4) return null
            val left = parts.getOrNull(2)?.takeIf { it.isNotBlank() } ?: return null
            val right = parts.getOrNull(3)?.takeIf { it.isNotBlank() } ?: return null
            SavedRoute.TextDiff(left, right)
        }
        else -> null
    }
}

/** 载荷里是否带了分隔符（NUL）—— 带了就不能编码，否则恢复出来会指向别的东西。 */
private fun String.hasSeparator(): Boolean = indexOf(SEP) >= 0

/**
 * 保存整条栈：**遇到不可保存的页就停**。
 *
 * 不在栈中间留洞：`[Browser, ConnectionEdit(新建)]` 只存 `[Browser]`，
 * 恢复出来是「浏览器 + 无表单」，而不是「浏览器 + 空表单」。
 */
internal fun saveRouteTokens(routes: List<SavedRoute?>): List<String> {
    val out = ArrayList<String>(routes.size)
    for (route in routes) {
        val token = route?.let { encodeRoute(it) } ?: break
        out += token
    }
    return out
}

/**
 * 恢复整条栈：解码 + 逐条校验 + 遇到第一条不可恢复的页就截断。
 *
 * 降级规则：
 *  - token 不认（旧版本 / 脏数据）→ 截断；
 *  - 预览 / 对比的 URI 解析不出来 → 截断（否则会得到一个永远打不开的页）；
 *  - 结果为空 → `[Browser]`；
 *  - 根页不是 Browser → 补一个 Browser 在最前面（返回手势 / `stack.size > 1` 的语义靠它）。
 *
 * ⚠️ 必须是 `break` 而不是 `continue`：栈是**有序路径**，中间某一层坏掉时，
 * 它上面那几层就没有可返回的父页了（保留它们 = 返回键落到一个用户没去过的页）。
 *
 * @param uriOk 判断一个存档 URI 现在还能不能解析（注入以便纯 JVM 单测）
 */
internal fun restoreRouteStack(
    tokens: List<String>,
    uriOk: (String) -> Boolean = { runCatching { VfsUri.parseStored(it) }.isSuccess },
): List<SavedRoute> {
    val out = ArrayList<SavedRoute>(tokens.size)
    for (token in tokens) {
        val route = decodeRoute(token) ?: break
        val usable = when (route) {
            is SavedRoute.Preview -> uriOk(route.uri)
            is SavedRoute.TextDiff -> uriOk(route.left) && uriOk(route.right)
            else -> true
        }
        if (!usable) break
        out += route
    }
    // 保证恢复结果非空（调用方的 `stack.last()` 依赖这一点）：坏/空存档一律回到浏览页
    if (out.isEmpty()) return listOf(SavedRoute.Browser)
    if (out.first() !is SavedRoute.Browser) out.add(0, SavedRoute.Browser)
    return out
}

/**
 * 一次性预览请求要不要再压栈。
 *
 * 场景（审计 🟡 的联动检查）：Activity 重建后栈已恢复（栈顶可能就是一个预览），
 * 而控制器里还挂着一个没被消费的 `previewRequest`；如果直接 push，就会出现「两层同一个预览」。
 * 只有「栈顶不是同一个 uri + mode」时才需要 push。
 */
internal fun previewPushNeeded(
    topUri: String?,
    topMode: String?,
    requestUri: String,
    requestMode: String,
): Boolean = topUri != requestUri || topMode != requestMode
