package com.u707t.panelfm.ui.preview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「用哪个内置查看器打开」的回归（`PreviewModeSelect.kt`）。
 *
 * 两个调用点共用这张表，所以这里锁的是三件事：
 *  1. AUTO 解析仍与旧的内联表一致（SQLite 必须先判，否则 `.db` 会落到编辑器显示乱码）；
 *  2. SYSTEM 页的逃生口覆盖「文本 / 渲染 / SQLite」这几类，不是只把 AUTO 传回去；
 *  3. 逃生口不会给出重复项，且第一项一定是默认查看器。
 */
class PreviewModeSelectTest {

    @Test
    fun `AUTO 解析表与各类型一致`() {
        assertEquals("文本走编辑器", BuiltInViewer.EDITOR, builtInViewerFor("txt"))
        assertEquals("代码同样走编辑器", BuiltInViewer.EDITOR, builtInViewerFor("kt"))
        assertEquals("没有后缀按未识别处理", BuiltInViewer.EDITOR, builtInViewerFor(""))
        assertEquals("未识别格式也交给编辑器", BuiltInViewer.EDITOR, builtInViewerFor("weird"))
        assertEquals(BuiltInViewer.IMAGE, builtInViewerFor("png"))
        assertEquals(BuiltInViewer.IMAGE, builtInViewerFor("JPG"))
        assertEquals(BuiltInViewer.MEDIA, builtInViewerFor("mp4"))
        assertEquals(BuiltInViewer.MEDIA, builtInViewerFor("mp3"))
        assertEquals(BuiltInViewer.FONT, builtInViewerFor("ttf"))
        assertEquals(BuiltInViewer.PDF, builtInViewerFor("pdf"))
        assertEquals(BuiltInViewer.APK_INFO, builtInViewerFor("apk"))
        assertEquals(BuiltInViewer.OFFICE, builtInViewerFor("docx"))
    }

    @Test
    fun `数据库优先走 SQLite 而不是文本`() {
        listOf("db", "sqlite", "sqlite3").forEach { ext ->
            assertEquals(
                "扩展名 $ext 必须走 SQLite 浏览（按文本打开就是一屏乱码）",
                BuiltInViewer.SQLITE,
                builtInViewerFor(ext),
            )
        }
    }

    /** 这条是 review 的核心：SYSTEM 页不能只有 AUTO 一个出口，必须能按类型落到文本 / 渲染 / SQLite。 */
    @Test
    fun `SYSTEM 页的逃生口覆盖文本 渲染 SQLite`() {
        assertEquals("纯文本只能进编辑器", listOf(BuiltInViewer.EDITOR), builtInOptionsFor("txt"))
        assertEquals(
            "Markdown 除了编辑器还要能切渲染预览",
            listOf(BuiltInViewer.EDITOR, BuiltInViewer.RENDER),
            builtInOptionsFor("md"),
        )
        assertEquals(
            "CSV 同理",
            listOf(BuiltInViewer.EDITOR, BuiltInViewer.RENDER),
            builtInOptionsFor("csv"),
        )
        assertEquals("数据库只有 SQLite 浏览一个出口", listOf(BuiltInViewer.SQLITE), builtInOptionsFor("db"))
    }

    @Test
    fun `逃生口不会重复给出同一查看器`() {
        listOf("txt", "md", "csv", "db", "png", "apk", "docx", "ttf", "pdf", "mp4", "").forEach { ext ->
            val options = builtInOptionsFor(ext)
            assertTrue("$ext 至少要有一个出口", options.isNotEmpty())
            assertEquals("$ext 第一项必须是默认查看器", builtInViewerFor(ext), options.first())
            assertEquals("$ext 不能有重复项", options.size, options.distinct().size)
        }
    }
}
