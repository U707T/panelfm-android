package com.u707t.panelfm.tools

import com.u707t.panelfm.core.vfs.ByteArrayReader
import com.u707t.panelfm.core.vfs.FileMetadata
import com.u707t.panelfm.core.vfs.ListOptions
import com.u707t.panelfm.core.vfs.ProgressCallback
import com.u707t.panelfm.core.vfs.VfsCapabilities
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsLocator
import com.u707t.panelfm.core.vfs.VfsReader
import com.u707t.panelfm.core.vfs.VfsState
import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.core.vfs.VfsWriter
import com.u707t.panelfm.core.vfs.VirtualFileSystem
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicInteger

/**
 * 远程管理 Web UI（v2.9 重构）的纯 JVM 回归测试。
 *
 * 覆盖：静态资源授权与 CSP、目录页结构/转义/面包屑、服务端排序与非法参数回退、
 * inline 预览白名单与强制下载、错误页、分页上限提示，以及安全辅助函数的转义/头注入防护。
 * 真实 `RemoteHttpServer` 通过 loopback socket 收发，不复制业务代码。
 */
class RemoteWebUiTest {

    private val root = VfsUri.of("memory", "test", "/shared")

    // ------------------------------------------------------------ 测试桩

    private class MemoryTreeVfs : VirtualFileSystem {
        override val id = "memory"
        override val scheme = "memory"
        override val label = "memory"
        override val capabilities = VfsCapabilities(writable = false)
        override val state = MutableStateFlow<VfsState>(VfsState.Ready)
        val statCalls = AtomicInteger()
        val listCalls = AtomicInteger()
        val openCalls = AtomicInteger()
        var entries: List<FileMetadata> = emptyList()
        var deniedNames: Set<String> = emptySet()
        var failList = false
        var failOpen = false

        override suspend fun connect() = Unit

        override suspend fun stat(uri: VfsUri): FileMetadata {
            statCalls.incrementAndGet()
            if (uri.path == "/shared") return FileMetadata(uri, "shared", isDirectory = true)
            if (uri.name in deniedNames) throw VfsException.Permission()
            val parent = uri.path.substringBeforeLast('/', "")
            if (parent != "/shared") throw VfsException.NotFound(uri)
            return entries.firstOrNull { it.name == uri.name } ?: throw VfsException.NotFound(uri)
        }

        override suspend fun list(uri: VfsUri, options: ListOptions): List<FileMetadata> {
            listCalls.incrementAndGet()
            if (failList) throw VfsException.Io("列表失败")
            return if (uri.path == "/shared") entries else emptyList()
        }

        override fun openRead(uri: VfsUri, offset: Long, length: Long): VfsReader {
            openCalls.incrementAndGet()
            if (failOpen) throw VfsException.Io("读取失败")
            return ByteArrayReader(("content:" + uri.name).toByteArray())
        }

        override suspend fun mkdir(uri: VfsUri, parents: Boolean): Unit = error("read-only")
        override suspend fun delete(uris: List<VfsUri>, onProgress: ProgressCallback?): Unit = error("read-only")
        override suspend fun rename(from: VfsUri, to: VfsUri): Boolean = error("read-only")
        override suspend fun openWrite(uri: VfsUri, size: Long?, offset: Long): VfsWriter = error("read-only")
    }

    private class Response(val code: Int, val headers: Map<String, List<String>>, val body: String) {
        fun header(name: String): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.joinToString(", ")
    }

    private fun withServer(vfs: MemoryTreeVfs, block: (base: String) -> Unit) {
        val server = RemoteHttpServer(
            object : VfsLocator {
                override fun find(uri: VfsUri): VirtualFileSystem = vfs
            },
            bindAddress = { InetAddress.getByName("127.0.0.1") },
        )
        try {
            val base = server.start(root) ?: error("server did not start")
            block(base)
        } finally {
            server.stop()
        }
    }

    private fun get(url: String): Response {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 3_000
        connection.readTimeout = 3_000
        val code = connection.responseCode
        val stream = if (code in 200..299) connection.inputStream else connection.errorStream
        val body = stream?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
        val headers = connection.headerFields.entries
            .filter { it.key != null }
            .associate { it.key to it.value }
        connection.disconnect()
        return Response(code, headers, body)
    }

    private fun file(
        name: String,
        size: Long = 10,
        modified: Long = 1_700_000_000_000L,
        symlink: Boolean = false,
    ): FileMetadata = FileMetadata(
        uri = root.child(name),
        name = name,
        isDirectory = false,
        isSymlink = symlink,
        size = size,
        lastModified = modified,
    )

    private fun dir(name: String, modified: Long = 1_700_000_000_000L): FileMetadata = FileMetadata(
        uri = root.child(name),
        name = name,
        isDirectory = true,
        lastModified = modified,
    )

    private fun enc(segment: String): String = URLEncoder.encode(segment, "UTF-8").replace("+", "%20")

    private fun rowNames(html: String): List<String> =
        Regex("data-name=\"([^\"]*)\"").findAll(html).map { it.groupValues[1] }.toList()

    private fun assertNoUnsafeCsp(csp: String) {
        assertFalse("CSP 不得含 unsafe-inline：$csp", csp.contains("unsafe-inline"))
        assertFalse("CSP 不得含 unsafe-eval：$csp", csp.contains("unsafe-eval"))
        assertTrue(csp.contains("default-src 'none'"))
        assertTrue(csp.contains("style-src 'self'"))
        assertTrue(csp.contains("script-src 'self'"))
        assertTrue(csp.contains("img-src 'self' data:"))
        assertTrue(csp.contains("base-uri 'none'"))
        assertTrue(csp.contains("form-action 'none'"))
        assertTrue(csp.contains("frame-ancestors 'none'"))
    }

    // ------------------------------------------------------------ 静态资源

    @Test
    fun `授权后样式与脚本可加载且 CSP 禁止内联脚本`() {
        val vfs = MemoryTreeVfs().apply { entries = listOf(file("a.txt")) }
        withServer(vfs) { base ->
            val css = get(base + "__panelfm/ui.css")
            assertEquals(200, css.code)
            assertTrue(css.header("Content-Type")!!.startsWith("text/css"))
            assertTrue(css.body.contains("prefers-color-scheme"))
            assertTrue(css.body.contains("#1976d2"))
            assertTrue(css.body.contains("#42a5f5"))
            assertEquals(RemoteUi.CSP, css.header("Content-Security-Policy"))
            assertNoUnsafeCsp(css.header("Content-Security-Policy")!!)
            assertEquals("no-store", css.header("Cache-Control"))
            assertEquals("nosniff", css.header("X-Content-Type-Options"))
            assertEquals("no-referrer", css.header("Referrer-Policy"))

            val js = get(base + "__panelfm/ui.js")
            assertEquals(200, js.code)
            assertTrue(js.header("Content-Type")!!.startsWith("text/javascript"))
            assertTrue(js.body.contains("addEventListener"))
            assertTrue(js.body.contains("compareName"))
            assertEquals(RemoteUi.CSP, js.header("Content-Security-Policy"))

            // 静态资源不触碰 VFS。
            assertEquals(0, vfs.statCalls.get())
            assertEquals(0, vfs.listCalls.get())
            assertEquals(0, vfs.openCalls.get())
        }
    }

    @Test
    fun `未授权访问静态资源与页面一律 403 且不触碰 VFS`() {
        val vfs = MemoryTreeVfs().apply { entries = listOf(file("a.txt")) }
        withServer(vfs) { base ->
            val origin = base.trimEnd('/').substringBeforeLast('/')
            val asset = get("$origin/__panelfm/ui.css")
            assertEquals(403, asset.code)
            assertEquals("", asset.body)
            assertEquals(403, get("$origin/__panelfm/ui.js").code)
            assertEquals(403, get("$origin/").code)
            val wrongToken = get("$origin/0123456789abcdef/__panelfm/ui.css")
            assertEquals(403, wrongToken.code)
            assertEquals(0, vfs.statCalls.get())
            assertEquals(0, vfs.listCalls.get())
            assertEquals(0, vfs.openCalls.get())
        }
    }

    // ------------------------------------------------------------ 目录页

    @Test
    fun `目录页包含条目面包屑并转义危险文件名`() {
        val dangerous = "<script>alert(1)</script>.txt"
        val vfs = MemoryTreeVfs().apply {
            entries = listOf(
                file("readme.txt", size = 1024),
                dir("子目录"),
                file(dangerous, size = 2),
                file("a&b\"<x>.md", size = 3),
                file("link.txt", symlink = true),
            )
        }
        withServer(vfs) { base ->
            val page = get(base)
            assertEquals(200, page.code)
            assertTrue(page.header("Content-Type")!!.startsWith("text/html"))
            assertNoUnsafeCsp(page.header("Content-Security-Policy")!!)

            assertTrue(page.body.contains("aria-label=\"所在路径\""))
            assertTrue(page.body.contains("根目录"))
            assertTrue(page.body.contains("<title>共享根目录 · PanelFM 远程浏览</title>"))
            assertTrue(page.body.contains("共享根目录"))
            assertTrue(page.body.contains("data-name=\"readme.txt\""))
            assertTrue(page.body.contains("data-name=\"子目录\" data-dir=\"1\""))
            assertTrue(page.body.contains("data-size=\"1024\""))

            // 文件名必须转义：不得产出可执行的 <script> 标签。
            assertFalse(page.body.contains("<script>alert(1)</script>"))
            assertTrue(page.body.contains("&lt;script&gt;alert(1)&lt;/script&gt;"))
            assertTrue(page.body.contains("a&amp;b&quot;&lt;x&gt;.md"))
            // 符号链接行不渲染。
            assertFalse(page.body.contains("data-name=\"link.txt\""))

            // href 必须是百分号编码后的路径；属性里不能出现裸引号/尖括号。
            val hrefs = Regex("href=\"([^\"]*)\"").findAll(page.body).map { it.groupValues[1] }.toList()
            assertTrue(hrefs.any { it.contains("%3Cscript%3E") })
            assertTrue(hrefs.none { it.contains("<") || it.contains("\"") })

            // 外部资源 + defer；无内联 style / 事件处理器。
            assertTrue(page.body.contains("__panelfm/ui.css"))
            assertTrue(page.body.contains("__panelfm/ui.js"))
            assertTrue(page.body.contains("defer"))
            // favicon 用内联 data URI，避免浏览器请求不带 token 的 /favicon.ico。
            assertTrue(page.body.contains("rel=\"icon\""))
            assertTrue(page.body.contains("data:image/svg+xml"))
            assertFalse(page.body.contains("<style"))
            assertFalse(Regex("\\sstyle=\"").containsMatchIn(page.body))
            assertFalse(Regex("\\son[a-z]+=\"").containsMatchIn(page.body))

            // 子目录：面包屑可回根、空目录状态。
            val sub = get(base + enc("子目录"))
            assertEquals(200, sub.code)
            assertTrue(sub.body.contains("这个文件夹是空的"))
            assertTrue(sub.body.contains("aria-current=\"page\">子目录"))
            assertTrue(sub.body.contains(">根目录</a>"))

            // 目录行提供“进入”语义，文件行提供下载动作。
            assertTrue(page.body.contains("aria-label=\"打开 子目录\""))
            assertTrue(page.body.contains("?download=1"))
        }
    }

    @Test
    fun `服务端排序参数决定行序且非法参数回退名称升序`() {
        val vfs = MemoryTreeVfs().apply {
            entries = listOf(
                file("b.txt", size = 300, modified = 3_000),
                file("a.txt", size = 100, modified = 1_000),
                dir("zdir"),
                dir("adir"),
                file("file10.txt", size = 5, modified = 5_000),
                file("file2.txt", size = 4, modified = 2_000),
            )
        }
        withServer(vfs) { base ->
            val bySizeDesc = rowNames(get(base + "?sort=size&order=desc").body)
            assertEquals(listOf("adir", "zdir", "b.txt", "a.txt", "file10.txt", "file2.txt"), bySizeDesc)

            val byTimeAsc = rowNames(get(base + "?sort=time&order=asc").body)
            assertEquals(listOf("adir", "zdir", "a.txt", "file2.txt", "b.txt", "file10.txt"), byTimeAsc)

            val byNameDesc = rowNames(get(base + "?sort=name&order=desc").body)
            assertEquals(listOf("zdir", "adir", "file10.txt", "file2.txt", "b.txt", "a.txt"), byNameDesc)

            // 未知 sort/order 回退到名称升序，不报错。
            val fallback = get(base + "?sort=bogus&order=nope")
            assertEquals(200, fallback.code)
            assertEquals(listOf("adir", "zdir", "a.txt", "b.txt", "file2.txt", "file10.txt"), rowNames(fallback.body))
            assertEquals("name", Regex("data-sort=\"([^\"]+)\"").find(fallback.body)!!.groupValues[1])
        }
    }

    // ------------------------------------------------------------ 文件响应

    @Test
    fun `预览白名单 inline，脚本型与未知类型强制附件`() {
        val vfs = MemoryTreeVfs().apply {
            entries = listOf(
                file("note.txt", size = 5),
                file("photo.png", size = 5),
                file("doc.pdf", size = 5),
                file("clip.mp4", size = 5),
                file("page.html", size = 5),
                file("app.js", size = 5),
                file("draw.svg", size = 5),
                file("package.zip", size = 5),
                file("照片.png", size = 5),
            )
        }
        withServer(vfs) { base ->
            val text = get(base + "note.txt")
            assertEquals(200, text.code)
            assertEquals("text/plain; charset=utf-8", text.header("Content-Type"))
            assertTrue(text.header("Content-Disposition")!!.startsWith("inline"))
            assertEquals("content:note.txt", text.body)
            assertNoUnsafeCsp(text.header("Content-Security-Policy")!!)
            assertEquals("nosniff", text.header("X-Content-Type-Options"))

            assertEquals("image/png", get(base + "photo.png").header("Content-Type"))
            assertTrue(get(base + "doc.pdf").header("Content-Disposition")!!.startsWith("inline"))
            assertTrue(get(base + "clip.mp4").header("Content-Disposition")!!.startsWith("inline"))

            listOf("page.html", "app.js", "draw.svg", "package.zip").forEach { name ->
                val response = get(base + name)
                assertEquals(name, 200, response.code)
                assertEquals(name, "application/octet-stream", response.header("Content-Type"))
                assertTrue(name, response.header("Content-Disposition")!!.startsWith("attachment"))
            }

            // ?download=1 对白名单类型也强制附件。
            val forced = get(base + "photo.png?download=1")
            assertEquals("application/octet-stream", forced.header("Content-Type"))
            assertTrue(forced.header("Content-Disposition")!!.startsWith("attachment"))

            // 中文文件名用 RFC 5987 编码，响应头不得含裸 CR/LF。
            val chinese = get(base + enc("照片.png"))
            val disposition = chinese.header("Content-Disposition")!!
            assertTrue(disposition.contains("filename*=UTF-8''%E7%85%A7%E7%89%87.png"))
            assertFalse(disposition.contains("\r"))
            assertFalse(disposition.contains("\n"))
        }
    }

    // ------------------------------------------------------------ 错误页

    @Test
    fun `读取失败返回可读错误页且保留 403 边界`() {
        val missingVfs = MemoryTreeVfs().apply { entries = listOf(file("ok.txt")) }
        withServer(missingVfs) { base ->
            val missing = get(base + "missing.txt")
            assertEquals(404, missing.code)
            assertTrue(missing.header("Content-Type")!!.startsWith("text/html"))
            assertTrue(missing.body.contains("无法打开此位置"))
            assertTrue(missing.body.contains("missing.txt"))
            assertTrue(missing.body.contains("返回共享根目录"))
            assertFalse(missing.body.contains("VfsException"))
        }

        val listFailVfs = MemoryTreeVfs().apply { entries = listOf(file("a.txt")); failList = true }
        withServer(listFailVfs) { base ->
            val failed = get(base)
            assertEquals(500, failed.code)
            assertTrue(failed.body.contains("读取目录失败"))
        }

        val openFailVfs = MemoryTreeVfs().apply { entries = listOf(file("a.txt")); failOpen = true }
        withServer(openFailVfs) { base ->
            val failed = get(base + "a.txt")
            assertEquals(500, failed.code)
            assertTrue(failed.body.contains("无法读取文件"))
        }

        // 权限拒绝：403 错误页，且不把异常原文带给浏览器。
        val deniedVfs = MemoryTreeVfs().apply {
            entries = listOf(file("secret.txt"))
            deniedNames = setOf("secret.txt")
        }
        withServer(deniedVfs) { base ->
            val denied = get(base + "secret.txt")
            assertEquals(403, denied.code)
            assertTrue(denied.body.contains("没有权限访问"))
            assertFalse(denied.body.contains("VfsException"))
        }

        // 保留命名空间中的未知资源：404 且不触碰 VFS。
        val reservedVfs = MemoryTreeVfs()
        withServer(reservedVfs) { base ->
            val reserved = get(base + "__panelfm/unknown.css")
            assertEquals(404, reserved.code)
            assertEquals(0, reservedVfs.statCalls.get())
            assertEquals(0, reservedVfs.listCalls.get())
        }

        // 直接访问符号链接被边界检查拒绝，且不返回文件内容。
        val symlinkVfs = MemoryTreeVfs().apply { entries = listOf(file("link.txt", symlink = true)) }
        withServer(symlinkVfs) { base ->
            val link = get(base + "link.txt")
            assertNotEquals(200, link.code)
            assertFalse(link.body.contains("content:link.txt"))
        }
    }

    // ------------------------------------------------------------ 安全辅助函数

    @Test
    fun `转义与响应头辅助函数保持注入防护`() {
        assertEquals("&lt;a href=&quot;x&quot;&gt;&amp;&#39;", escapeHtml("<a href=\"x\">&'"))
        val encoded = urlEncodePath("/a b/中文")
        assertTrue(encoded.startsWith("/a%20b/"))
        assertTrue(encoded.contains("%E4%B8%AD%E6%96%87"))
        assertFalse(encoded.contains(" "))

        assertNull(previewContentType("x.html"))
        assertNull(previewContentType("x.svg"))
        assertNull(previewContentType("x.js"))
        assertNull(previewContentType("x.xml"))
        assertEquals("image/png", previewContentType("A.PNG"))
        assertEquals("text/plain; charset=utf-8", previewContentType("notes.md"))
        assertEquals("application/pdf", previewContentType("book.PDF"))

        val disposition = remoteContentDisposition("a\r\nSet-Cookie: x=1.txt", inline = false)
        assertFalse(disposition.contains("\r"))
        assertFalse(disposition.contains("\n"))
        assertTrue(disposition.startsWith("attachment"))
        assertTrue(disposition.contains("filename*=UTF-8''"))

        assertEquals("", formatRemoteTime(0))
        assertTrue(Regex("\\d{2}-\\d{2}-\\d{2} \\d{2}:\\d{2}").matches(formatRemoteTime(1_700_000_000_000)))

        val desc = parseRemoteSort("sort=size&order=desc")
        assertEquals(RemoteSortKey.SIZE, desc.key)
        assertTrue(desc.descending)
        val fallback = parseRemoteSort("sort=huge&order=x")
        assertEquals(RemoteSortKey.NAME, fallback.key)
        assertFalse(fallback.descending)
        assertTrue(hasRemoteDownloadFlag("x=1&download=1"))
        assertTrue(hasRemoteDownloadFlag("download"))
        assertFalse(hasRemoteDownloadFlag("downloads=1"))
        assertFalse(hasRemoteDownloadFlag(null))
    }

    @Test
    fun `目录优先、数字自然排序与超大目录截断提示`() {
        val items = listOf(file("file10.txt"), file("file2.txt"), dir("b"), dir("a"))
        assertEquals(
            listOf("a", "b", "file2.txt", "file10.txt"),
            sortRemoteEntries(items, RemoteSort()).map { it.name },
        )
        assertEquals(
            listOf("b", "a", "file10.txt", "file2.txt"),
            sortRemoteEntries(items, RemoteSort(RemoteSortKey.NAME, descending = true)).map { it.name },
        )

        // 未知大小/时间始终排在最后，不受升降序影响。
        val unknown = listOf(file("u.bin", size = -1), file("k.bin", size = 5), dir("d"))
        assertEquals(
            listOf("d", "k.bin", "u.bin"),
            sortRemoteEntries(unknown, RemoteSort(RemoteSortKey.SIZE)).map { it.name },
        )
        assertEquals(
            listOf("d", "k.bin", "u.bin"),
            sortRemoteEntries(unknown, RemoteSort(RemoteSortKey.SIZE, descending = true)).map { it.name },
        )

        val page = RemoteUi.directoryPage("tok", "/", items, 9000, RemoteSort())
        assertTrue(page.contains("仅显示前 4 项"))
        assertTrue(page.contains("共 9000 项"))

        val many = (0 until RemoteUi.MAX_DIRECTORY_ROWS + 1).map { file("f%05d.bin".format(it)) }
        assertEquals(RemoteUi.MAX_DIRECTORY_ROWS, remoteDirectoryRows(many, RemoteSort()).size)

        // 名称长度预算：异常超长文件名同样不能让单页响应体无界增长。
        val hugeNames = (0 until 5).map { file("x".repeat(300_000) + ".bin") }
        val budgetCapped = remoteDirectoryRows(hugeNames, RemoteSort())
        assertTrue(budgetCapped.isNotEmpty())
        assertTrue(budgetCapped.size < hugeNames.size)
    }
}
