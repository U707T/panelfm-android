package com.u707t.panelfm.core.vfs.s3

import com.u707t.panelfm.core.common.AppDirs
import com.u707t.panelfm.core.common.PanelDispatchers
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
 *   所以进度走 [S3Vfs.bulkProgress] 这个内部接缝；`total` 取首轮枚举数，多页时给 `-1`；每复制完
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
            vfs.bulkProgress = { done, total -> events += done to total }
            try {
                assertTrue(vfs.rename(VfsUri.of("s3", "bucket", "/photos"), VfsUri.of("s3", "bucket", "/photos-copy")))
                assertEquals("每个对象回调一次，total 为首轮枚举数", listOf(1 to 3, 2 to 3, 3 to 3), events)
            } finally {
                vfs.bulkProgress = null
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
            vfs.bulkProgress = { done, total -> events += done to total }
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
                vfs.bulkProgress = null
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
            vfs.bulkProgress = { done, total -> events += done to total }
            try {
                assertTrue(vfs.serverSideCopy(VfsUri.of("s3", "bucket", "/photos"), VfsUri.of("s3", "bucket", "/backup")))
                assertEquals(listOf(1 to 2, 2 to 2), events)
            } finally {
                vfs.bulkProgress = null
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
            vfs.bulkProgress = { done, total -> events += done to total }
            try {
                val error = runCatching {
                    vfs.rename(VfsUri.of("s3", "bucket", "/photos"), VfsUri.of("s3", "bucket", "/photos-copy"))
                }.exceptionOrNull()
                assertTrue("必须失败：$error", error is VfsException)
                assertEquals("只应报告成功写入的那一个", listOf(1 to 3), events)
                assertEquals("最后一次回调的 done 必须等于实际写入数", 1, events.last().first)
                assertTrue("错误文案里的数量要与进度一致：${error?.message}", error?.message.orEmpty().contains("已写入 1 个对象"))
            } finally {
                vfs.bulkProgress = null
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
            vfs.bulkProgress = { done, total -> events += done to total }
            try {
                assertTrue(vfs.serverSideCopy(VfsUri.of("s3", "bucket", "/a.bin"), VfsUri.of("s3", "bucket", "/b.bin")))
                assertEquals(listOf(1 to 1), events)
            } finally {
                vfs.bulkProgress = null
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
            vfs.bulkProgress = { _, _ -> error("进度回调炸了") }
            try {
                assertTrue(
                    "回调异常必须被吞掉：复制本身不能受影响",
                    vfs.rename(VfsUri.of("s3", "bucket", "/photos"), VfsUri.of("s3", "bucket", "/photos-copy")),
                )
                assertTrue("目标应完整", fake.objects.keys.containsAll(listOf("photos-copy/a.jpg", "photos-copy/b.jpg")))
            } finally {
                vfs.bulkProgress = null
                vfs.close()
            }
        }
    }

    // ------------------------------------------------------------------ 自身子树保护

    @Test
    fun `不能把目录移动到自己的子目录`() = runBlocking {
        MockWebServer().use { server ->
            val fake = fake("photos/a.jpg")
            server.dispatcher = fake
            server.start()
            val vfs = S3Vfs(config(server.url("/").toString()), environment())
            try {
                val error = runCatching {
                    vfs.rename(VfsUri.of("s3", "bucket", "/photos"), VfsUri.of("s3", "bucket", "/photos/inner"))
                }.exceptionOrNull()
                assertTrue("必须抛 IllegalArgument：$error", error is VfsException.IllegalArgument)
                assertTrue(
                    "文案要指出是自身子目录：${error?.message}",
                    error?.message.orEmpty().contains("s3://bucket/photos"),
                )
                assertTrue("一个 CopyObject 都不能发：${fake.copyTargets}", fake.copyTargets.isEmpty())
            } finally {
                vfs.close()
            }
        }
    }

    @Test
    fun `不能把目录复制到它自身`() = runBlocking {
        MockWebServer().use { server ->
            val fake = fake("photos/a.jpg")
            server.dispatcher = fake
            server.start()
            val vfs = S3Vfs(config(server.url("/").toString()), environment())
            try {
                val error = runCatching {
                    vfs.serverSideCopy(VfsUri.of("s3", "bucket", "/photos"), VfsUri.of("s3", "bucket", "/photos"))
                }.exceptionOrNull()
                assertTrue("同名目标必须直接拒绝：$error", error is VfsException.IllegalArgument)
                assertTrue("一个 CopyObject 都不能发：${fake.copyTargets}", fake.copyTargets.isEmpty())
            } finally {
                vfs.close()
            }
        }
    }

    @Test
    fun `兄弟目录前缀相同但不在子树内时允许复制`() = runBlocking {
        MockWebServer().use { server ->
            // photos 与 photos2 只是字符串前缀相同，不是子树关系
            val fake = fake("photos/a.jpg")
            server.dispatcher = fake
            server.start()
            val vfs = S3Vfs(config(server.url("/").toString()), environment())
            try {
                assertTrue(
                    vfs.serverSideCopy(VfsUri.of("s3", "bucket", "/photos"), VfsUri.of("s3", "bucket", "/photos2")),
                )
                assertTrue("应正常复制", fake.objects.containsKey("photos2/a.jpg"))
            } finally {
                vfs.close()
            }
        }
    }
}
