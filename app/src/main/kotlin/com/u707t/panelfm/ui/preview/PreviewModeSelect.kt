package com.u707t.panelfm.ui.preview

import com.u707t.panelfm.core.common.MimeTypes
import com.u707t.panelfm.core.common.RenderFormats
import com.u707t.panelfm.core.common.SqliteFormats

// ================================================================================================
// 「用哪个内置查看器打开」的选择（**纯函数**，`PreviewModeSelectTest` 直接锁）。
//
// 为什么不直接返回 PreviewMode：那个 enum 带着 MtIcon（Compose 类型），拖进来就没法在隔离 JVM 里
// 单测。这里只回答「哪种内置查看器」，映射成 PreviewMode 的一步在 OpenWith.kt（`toPreviewMode`）。
//
// 两个调用点必须用**同一张表**（上一轮删菜单时踩的坑就是「注释说能切、实际切不了」）：
//  - PreviewScreen 解析 AUTO：kind → 查看器；
//  - SYSTEM 页的页内逃生口：同一张表，但**绝不回 AUTO** —— AUTO 会再解析回 SYSTEM（死循环）。
// ================================================================================================

/** 内置查看器种类（与 [PreviewMode] 一一对应，但不带图标/Compose 依赖） */
internal enum class BuiltInViewer {
    EDITOR,
    RENDER,
    SQLITE,
    IMAGE,
    MEDIA,
    PDF,
    OFFICE,
    APK_INFO,
    FONT,
}

/**
 * AUTO 的解析表：扩展名 → 内置查看器（与 `PreviewScreen` 原来那份内联 `when` 逐条一致）。
 *
 * 判断顺序有意义：SQLite 必须先判（`.db` 的 kind 是 OTHER，否则会落到编辑器显示乱码）。
 */
internal fun builtInViewerFor(extension: String): BuiltInViewer {
    val kind = MimeTypes.kindOf(extension)
    return when {
        // 未识别但确实是数据库 → SQLite 浏览（别把二进制当文本预览显示一屏乱码）
        kind == MimeTypes.Kind.OTHER && SqliteFormats.isSqlite(extension) -> BuiltInViewer.SQLITE
        kind == MimeTypes.Kind.IMAGE -> BuiltInViewer.IMAGE
        kind == MimeTypes.Kind.AUDIO || kind == MimeTypes.Kind.VIDEO -> BuiltInViewer.MEDIA
        kind == MimeTypes.Kind.FONT -> BuiltInViewer.FONT
        kind == MimeTypes.Kind.PDF -> BuiltInViewer.PDF
        kind == MimeTypes.Kind.APK -> BuiltInViewer.APK_INFO
        kind == MimeTypes.Kind.DOCUMENT -> BuiltInViewer.OFFICE
        // TEXT / CODE / 未识别 → 编辑器（v2.0.17：文本只有一个页面，查看与编辑合一）
        else -> BuiltInViewer.EDITOR
    }
}

/**
 * 页内可用的内置入口（纯函数）：**第一个是 AUTO 的选择**，其后是该类型额外能用的内置模式。
 *
 * 这是 SYSTEM 页逃生口的候选清单。它必须能覆盖「文本 / 渲染 / SQLite」这几类 ——
 * 只把 AUTO 传回去会再解析成 SYSTEM，用户永远出不去。
 */
internal fun builtInOptionsFor(extension: String): List<BuiltInViewer> {
    val base = builtInViewerFor(extension)
    return buildList {
        add(base)
        // Markdown / CSV 之类：编辑器之外还有渲染预览
        if (base != BuiltInViewer.RENDER && RenderFormats.isRenderable(extension)) add(BuiltInViewer.RENDER)
        // 数据库：除了 SQLite 浏览不该有别的选择（base 已经是它）
        if (base != BuiltInViewer.SQLITE && SqliteFormats.isSqlite(extension)) add(BuiltInViewer.SQLITE)
    }
}
