package com.u707t.panelfm.core.vfs.s3

import com.u707t.panelfm.core.common.AppDirs
import com.u707t.panelfm.core.common.PanelDispatchers
import com.u707t.panelfm.core.vfs.BulkProgressSink
import com.u707t.panelfm.core.vfs.VfsEnv
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.kxml2.io.KXmlParser
import org.xmlpull.v1.XmlPullParser
import java.nio.file.Files

/**
 * S3 批量复制 / 改名的进度回调与「自身子树」保护（审计 🔵）。
 *
 * - 进度：`VirtualFileSystem.rename/serverSideCopy` 的签名不能改（多后端共用），
 *   所以进度走 [VirtualFileSystem.setBulkProgress]（会话级共享，注册返回撤销句柄）；`total` 取首轮枚举数，多页时给 `-1`；每复制完
 *   一个对象回调一次 `(done, total)`。
 * - 自身子树：`rename("a", "a/b")` 时列 `"a/"` 会把新写的 `"a/b/..."` 也列进来 → 越复制越多。
 *   入口直接抛 [VfsException.IllegalArgument]，且**一个 CopyObject 都不发**。
 *
 * **单测环境 `android.util.Xml` 是桩（`newPullParser()` 返回 null），必须通过
 * [S3Client.parserFactory] 换成 kxml2**，否则 ListBucketResult 解析直接 NPE。
 */
class S3BulkProgressTest {

    private lateinit var originalParserFactory: () -> XmlPullParser

    @Before
    fun setUp() {
        originalParserFactory = S3Client.parserFactory
        S3Client.parserFactory = { KXmlParser() }
    }

    @After
    fun tearDown() {
        S3Client.parserFactory = originalParserFactory
    }

    private fun config(endpoint: String) =
        S3Config(endpoint, "endpoint", "AK", "SK", "us-east-1", true, null, null, 2_000)

    private fun environment() = VfsEnv(
        AppDirs(Files.createTempDirectory("s3files").toString(), Files.createTempDirectory("s3cache").toString()),
        PanelDispatchers(Dispatchers.IO, Dispatchers.IO, Dispatchers.Default, Dispatchers.Default),
    )

    private fun fake(vararg keys: String) = S3FakeServer().apply { seed(*keys) }

    @Test
    fun `三个对象按123回调进度`() = runBlocking {
        MockWebServer().use { server ->
            val fake = fake("photos/a.jpg", "photos/b.jpg", "photos/c.jpg")
            server.dispatcher = fake
            server.start()
            val vfs = S3Vfs(config(server.url("/").toString()), environment())
            val events = mutableListOf<Pair<Int, Int>>()
            var handle: com.u707t.panelfm.core.vfs.BulkProgressHandle? = null
            handle = vfs.setBulkProgress { done, total -> events += done to total }
            try {
                assertTrue(vfs.rename(VfsUri.of("s3", "bucket", "/photos"), VfsUri.of("s3", "bucket", "/photos-copy")))
                assertEquals("每个对象回调一次，total 为首轮枚举数", listOf(1 to 3, 2 to 3, 3 to 3), events)
            } finally {
                handle?.close()
                vfs.close()
            }
        }
    }

    /** R7③：源分多页时 `total` 未知（-1），但每条回调的 `done` 仍必须递增。 */
    @Test
    fun `多页源时total为负一且done递增`() = runBlocking {
        MockWebServer().use { server ->
            val fake = fake("photos/a.jpg", "photos/b.jpg", "photos/c.jpg").apply { pageSize = 2 }
            server.dispatcher = fake
            server.start()
            val vfs = S3Vfs(config(server.url("/").toString()), environment())
            val events = mutableListOf<Pair<Int, Int>>()
            var handle: com.u707t.panelfm.core.vfs.BulkProgressHandle? = null
            handle = vfs.setBulkProgress { done, total -> events += done to total }
            try {
                assertTrue(vfs.rename(VfsUri.of("s3", "bucket", "/photos"), VfsUri.of("s3", "bucket", "/photos-copy")))
                assertEquals(
                    "多页时 total 未知用 -1，done 逐条递增",
                    listOf(1 to -1, 2 to -1, 3 to -1),
                    events,
                )
                assertTrue(
                    "目标应完整（两页都复制了）：${fake.objects.keys}",
                    fake.objects.keys.containsAll(listOf("photos-copy/a.jpg", "photos-copy/b.jpg", "photos-copy/c.jpg")),
                )
            } finally {
                handle?.close()
                vfs.close()
            }
        }
    }
    @Test
    fun `serverSideCopy同样回调进度`() = runBlocking {
        MockWebServer().use { server ->
            val fake = fake("photos/a.jpg", "photos/b.jpg")
            server.dispatcher = fake
            server.start()
            val vfs = S3Vfs(config(server.url("/").toString()), environment())
            val events = mutableListOf<Pair<Int, Int>>()
            var handle: com.u707t.panelfm.core.vfs.BulkProgressHandle? = null
            handle = vfs.setBulkProgress { done, total -> events += done to total }
            try {
                assertTrue(vfs.serverSideCopy(VfsUri.of("s3", "bucket", "/photos"), VfsUri.of("s3", "bucket", "/backup")))
                assertEquals(listOf(1 to 2, 2 to 2), events)
            } finally {
                handle?.close()
                vfs.close()
            }
        }
    }

    @Test
    fun `失败时最后一个回调的done等于实际写入数`() = runBlocking {
        MockWebServer().use { server ->
            val fake = fake("photos/a.jpg", "photos/b.jpg", "photos/c.jpg").apply {
                failCopyTarget = "photos-copy/b.jpg"
            }
            server.dispatcher = fake
            server.start()
            val vfs = S3Vfs(config(server.url("/").toString()), environment())
            val events = mutableListOf<Pair<Int, Int>>()
            var handle: com.u707t.panelfm.core.vfs.BulkProgressHandle? = null
            handle = vfs.setBulkProgress { done, total -> events += done to total }
            try {
                val error = runCatching {
                    vfs.rename(VfsUri.of("s3", "bucket", "/photos"), VfsUri.of("s3", "bucket", "/photos-copy"))
                }.exceptionOrNull()
                assertTrue("必须失败：$error", error is VfsException)
                assertEquals("只应报告成功写入的那一个", listOf(1 to 3), events)
                assertEquals("最后一次回调的 done 必须等于实际写入数", 1, events.last().first)
                assertTrue("错误文案里的数量要与进度一致：${error?.message}", error?.message.orEmpty().contains("已写入 1 个对象"))
            } finally {
                handle?.close()
                vfs.close()
            }
        }
    }

    @Test
    fun `单对象复制回调一次且total为1`() = runBlocking {
        MockWebServer().use { server ->
            val fake = fake("a.bin")
            server.dispatcher = fake
            server.start()
            val vfs = S3Vfs(config(server.url("/").toString()), environment())
            val events = mutableListOf<Pair<Int, Int>>()
            var handle: com.u707t.panelfm.core.vfs.BulkProgressHandle? = null
            handle = vfs.setBulkProgress { done, total -> events += done to total }
            try {
                assertTrue(vfs.serverSideCopy(VfsUri.of("s3", "bucket", "/a.bin"), VfsUri.of("s3", "bucket", "/b.bin")))
                assertEquals(listOf(1 to 1), events)
            } finally {
                handle?.close()
                vfs.close()
            }
        }
    }
    /**
     * 跨模块接线路径：`setBulkProgress` 必须把汇接到底层；撤销句柄关闭后不再回调
     * （否则会持续往已结束的任务里写进度）。
     */
    @Test
    fun `通过接口接线进度汇且可撤销`() = runBlocking {
        MockWebServer().use { server ->
            val fake = fake("photos/a.jpg", "photos/b.jpg")
            server.dispatcher = fake
            server.start()
            val vfs = S3Vfs(config(server.url("/").toString()), environment())
            val events = mutableListOf<Pair<Int, Int>>()
            val handle = vfs.setBulkProgress { done, total -> events += done to total }
            try {
                assertTrue("支持批量进度的后端必须返回撤销句柄", handle != null)
                assertTrue(vfs.serverSideCopy(VfsUri.of("s3", "bucket", "/photos"), VfsUri.of("s3", "bucket", "/backup")))
                assertEquals("接口接上的汇必须收到逐对象进度", listOf(1 to 2, 2 to 2), events)

                events.clear()
                handle!!.close()
                assertTrue(vfs.serverSideCopy(VfsUri.of("s3", "bucket", "/photos"), VfsUri.of("s3", "bucket", "/backup2")))
                assertEquals("撤销后不该再有回调", emptyList<Pair<Int, Int>>(), events)
            } finally {
                handle?.close()
                vfs.close()
            }
        }
    }

    /**
     * 审计 P1：**会话级共享 VFS 上两个任务并发** —— 一个先结束撤销自己的句柄，
     * 不能影响另一个任务的进度（旧实现是单一槽位，先结束者置 null 会把别人清掉）。
     */
    @Test
    fun `两个汇并存时撤销其一不影响另一个`() = runBlocking {
        MockWebServer().use { server ->
            val fake = fake("photos/a.jpg", "photos/b.jpg", "photos/c.jpg")
            server.dispatcher = fake
            server.start()
            val vfs = S3Vfs(config(server.url("/").toString()), environment())
            val eventsA = mutableListOf<Pair<Int, Int>>()
            val eventsB = mutableListOf<Pair<Int, Int>>()
            var handleA: com.u707t.panelfm.core.vfs.BulkProgressHandle? = null
            // A 收到第一条回调就撤销自己（模拟「先结束的任务」）
            handleA = vfs.setBulkProgress { done, total ->
                eventsA += done to total
                handleA?.close()
            }
            val handleB = vfs.setBulkProgress { done, total -> eventsB += done to total }
            try {
                assertTrue(vfs.serverSideCopy(VfsUri.of("s3", "bucket", "/photos"), VfsUri.of("s3", "bucket", "/backup")))
                assertEquals("A 撤销后不该再收到回调", listOf(1 to 3), eventsA)
                assertEquals("B 必须完整收到三条进度", listOf(1 to 3, 2 to 3, 3 to 3), eventsB)
                assertTrue(
                    "两个任务的对象都复制完整：${fake.objects.keys}",
                    fake.objects.keys.containsAll(listOf("backup/a.jpg", "backup/b.jpg", "backup/c.jpg")),
                )
            } finally {
                handleA?.close()
                handleB?.close()
                vfs.close()
            }
        }
    }

    @Test
    fun `未设置钩子时复制照常成功`() = runBlocking {
        MockWebServer().use { server ->
            val fake = fake("photos/a.jpg", "photos/b.jpg")
            server.dispatcher = fake
            server.start()
            val vfs = S3Vfs(config(server.url("/").toString()), environment())
            try {
                assertTrue(vfs.rename(VfsUri.of("s3", "bucket", "/photos"), VfsUri.of("s3", "bucket", "/photos-copy")))
            } finally {
                vfs.close()
            }
        }
    }

    @Test
    fun `进度回调抛异常不影响复制`() = runBlocking {
        MockWebServer().use { server ->
            val fake = fake("photos/a.jpg", "photos/b.jpg")
            server.dispatcher = fake
            server.start()
            val vfs = S3Vfs(config(server.url("/").toString()), environment())
            val squeaky = vfs.setBulkProgress { _, _ -> error("进度回调炸了") }
            try {
                assertTrue(
                    "回调异常必须被吞掉：复制本身不能受影响",
                    vfs.rename(VfsUri.of("s3", "bucket", "/photos"), VfsUri.of("s3", "bucket", "/photos-copy")),
                )
                assertTrue("目标应完整", fake.objects.keys.containsAll(listOf("photos-copy/a.jpg", "photos-copy/b.jpg")))
            } finally {
                squeaky?.close()
                vfs.close()
            }
        }
    }
}
