package com.u707t.panelfm.core.vfs.s3

import com.u707t.panelfm.core.common.AppDirs
import com.u707t.panelfm.core.common.PanelDispatchers
import com.u707t.panelfm.core.vfs.VfsEnv
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.kxml2.io.KXmlParser
import org.xmlpull.v1.XmlPullParser
import java.net.URLDecoder
import java.nio.file.Files

/**
 * S3 目录改名 / 复制的中途失败（审计 🟡）。
 *
 * 旧实现 `copyRecursive` 逐 key `CopyObject`，第 N 个失败就直接抛：源完好，**目标里留下半份**；
 * 用户重试时 `rename` 第一件事 `stat(to)` 把半份当目录 → 裸 `Conflict`，只能手工去删。
 * 现在：失败先按已写入的 key 回滚，并把「目标前缀 + 已写入数量 + 回滚结果」拼进错误。
 *
 * 用带内存状态的 [Dispatcher] 假 S3（HEAD / ListV2 / CopyObject / DeleteObjects / DELETE），
 * 因此能连续跑两次 rename 验证「重试不再撞 Conflict」。
 *
 * **单测环境 `android.util.Xml` 是桩（`newPullParser()` 返回 null），必须通过
 * [S3Client.parserFactory] 换成 kxml2**，否则 ListBucketResult 解析直接 NPE。
 */
class S3RenameRollbackTest {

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

    /** 极简内存 S3：只实现本用例用到的动词。 */
    private class FakeS3 : Dispatcher() {
        val objects = linkedMapOf<String, ByteArray>()
        val copyTargets = mutableListOf<String>()
        val deletedKeys = mutableListOf<String>()

        /** 目标 key 命中即回 500（模拟限流 / 5xx）。 */
        var failCopyTarget: String? = null

        /** DeleteObjects 里出现这些 key 就回 500（模拟回滚 / 删源失败）。 */
        var failDeleteKeys: Set<String> = emptySet()

        /** 所有批量删除都回 500（模拟回滚整体失败）。 */
        var failDeleteAll = false

        override fun dispatch(request: RecordedRequest): MockResponse {
            val rawPath = request.path ?: "/"
            val query = rawPath.substringAfter('?', "")
            val path = rawPath.substringBefore('?').trim('/')
            val bucket = path.substringBefore('/')
            val key = path.substringAfter('/', "")

            fun param(name: String): String? = query.split('&')
                .firstOrNull { it.startsWith("$name=") }
                ?.substringAfter('=')
                ?.let { URLDecoder.decode(it, "UTF-8") }

            return when {
                request.method == "HEAD" && key.isNotEmpty() ->
                    if (objects.containsKey(key)) {
                        MockResponse().setResponseCode(200)
                            .setHeader("Content-Length", objects.getValue(key).size)
                    } else {
                        MockResponse().setResponseCode(404)
                    }

                request.method == "GET" && key.isEmpty() -> listResponse(bucket, param("prefix") ?: "")

                request.method == "PUT" && request.getHeader("x-amz-copy-source") != null -> {
                    copyTargets += key
                    if (key == failCopyTarget) {
                        MockResponse().setResponseCode(500).setBody("<Error><Code>InternalError</Code></Error>")
                    } else {
                        val source = URLDecoder.decode(
                            request.getHeader("x-amz-copy-source")!!.trimStart('/').substringAfter('/', ""),
                            "UTF-8",
                        )
                        objects[key] = objects[source] ?: ByteArray(0)
                        MockResponse().setBody("<CopyObjectResult><ETag>\"e\"</ETag></CopyObjectResult>")
                    }
                }

                request.method == "POST" && query.contains("delete") -> {
                    val body = request.body.readUtf8()
                    val keys = Regex("<Key>(.*?)</Key>").findAll(body).map { it.groupValues[1] }.toList()
                    if (failDeleteAll || keys.any { it in failDeleteKeys }) {
                        return MockResponse().setResponseCode(500)
                            .setBody("<Error><Code>InternalError</Code></Error>")
                    }
                    keys.forEach { deleted ->
                        objects.remove(deleted)
                        deletedKeys += deleted
                    }
                    MockResponse().setBody("<DeleteResult></DeleteResult>")
                }

                request.method == "DELETE" -> {
                    objects.remove(key)
                    deletedKeys += key
                    MockResponse().setResponseCode(204)
                }

                else -> MockResponse().setResponseCode(404)
            }
        }

        private fun listResponse(bucket: String, prefix: String): MockResponse {
            val keys = objects.keys.filter { it.startsWith(prefix) }.sorted()
            val contents = keys.joinToString("") { k ->
                "<Contents><Key>$k</Key><LastModified>2026-10-01T10:00:00.000Z</LastModified>" +
                    "<ETag>\"e\"</ETag><Size>${objects.getValue(k).size}</Size></Contents>"
            }
            return MockResponse().setBody(
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" +
                    "<ListBucketResult xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">" +
                    "<Name>$bucket</Name><Prefix>$prefix</Prefix><KeyCount>${keys.size}</KeyCount>" +
                    "<MaxKeys>1000</MaxKeys><IsTruncated>false</IsTruncated>$contents</ListBucketResult>",
            )
        }
    }

    private fun config(endpoint: String) =
        S3Config(endpoint, "endpoint", "AK", "SK", "us-east-1", true, null, null, 2_000)

    private fun environment() = VfsEnv(
        AppDirs(Files.createTempDirectory("s3files").toString(), Files.createTempDirectory("s3cache").toString()),
        PanelDispatchers(Dispatchers.IO, Dispatchers.IO, Dispatchers.Default, Dispatchers.Default),
    )

    private fun fake(): FakeS3 = FakeS3().apply {
        objects["photos/a.jpg"] = ByteArray(3)
        objects["photos/b.jpg"] = ByteArray(4)
        objects["photos/c.jpg"] = ByteArray(5)
    }

    @Test
    fun `第2个对象复制失败要带出目标前缀与数量并回滚`() = runBlocking {
        MockWebServer().use { server ->
            val fake = fake().apply { failCopyTarget = "photos-copy/b.jpg" }
            server.dispatcher = fake
            server.start()
            val vfs = S3Vfs(config(server.url("/").toString()), environment())
            try {
                val error = runCatching {
                    vfs.rename(VfsUri.of("s3", "bucket", "/photos"), VfsUri.of("s3", "bucket", "/photos-copy"))
                }.exceptionOrNull()
                assertTrue("必须如实失败：$error", error is VfsException)
                val message = error?.message.orEmpty()
                assertTrue("文案要带目标前缀：$message", message.contains("s3://bucket/photos-copy/"))
                assertTrue("文案要带已写入数量：$message", message.contains("已写入 1 个对象"))
                assertTrue("要说明回滚结果：$message", message.contains("已回滚本次新建的 1 个对象"))
                assertTrue("要保留原始原因：$message", message.contains("500"))
                assertEquals("失败发生在第 2 个对象", 2, fake.copyTargets.size)
                assertTrue(
                    "必须按已写入的 key 回滚，目标里不能留半份：${fake.objects.keys}",
                    fake.objects.keys.none { it.startsWith("photos-copy/") },
                )
                assertTrue("源必须完好无损：${fake.objects.keys}", fake.objects.keys.containsAll(listOf("photos/a.jpg", "photos/b.jpg", "photos/c.jpg")))
                assertEquals("回滚删掉的正是已复制的那个 key", listOf("photos-copy/a.jpg"), fake.deletedKeys)
            } finally {
                vfs.close()
            }
        }
    }

    @Test
    fun `重试时失败原因不是裸Conflict`() = runBlocking {
        MockWebServer().use { server ->
            val fake = fake().apply { failCopyTarget = "photos-copy/b.jpg" }
            server.dispatcher = fake
            server.start()
            val vfs = S3Vfs(config(server.url("/").toString()), environment())
            try {
                val from = VfsUri.of("s3", "bucket", "/photos")
                val to = VfsUri.of("s3", "bucket", "/photos-copy")
                val first = runCatching { vfs.rename(from, to) }.exceptionOrNull()
                assertTrue("首次必须失败：$first", first is VfsException)
                // 回滚后目标已空：第二次不该再被「目标已存在」挡住
                val second = runCatching { vfs.rename(from, to) }.exceptionOrNull()
                assertTrue("第二次必须失败（同一个 5xx）：$second", second is VfsException)
                assertFalse(
                    "重试的失败原因不能是裸 Conflict（用户会被要求手工删目录）：$second",
                    second is VfsException.Conflict,
                )
                assertTrue(
                    "第二次的文案仍要指向目标前缀：${second?.message}",
                    second?.message.orEmpty().contains("s3://bucket/photos-copy/"),
                )
            } finally {
                vfs.close()
            }
        }
    }

    @Test
    fun `全部复制成功时改名完成并删除源`() = runBlocking {
        MockWebServer().use { server ->
            val fake = fake()
            server.dispatcher = fake
            server.start()
            val vfs = S3Vfs(config(server.url("/").toString()), environment())
            try {
                assertEquals(true, vfs.rename(VfsUri.of("s3", "bucket", "/photos"), VfsUri.of("s3", "bucket", "/photos-copy")))
                assertTrue(
                    "目标应完整：${fake.objects.keys}",
                    fake.objects.keys.containsAll(listOf("photos-copy/a.jpg", "photos-copy/b.jpg", "photos-copy/c.jpg")),
                )
                assertTrue("源应已删除：${fake.objects.keys}", fake.objects.keys.none { it.startsWith("photos/") })
            } finally {
                vfs.close()
            }
        }
    }

    @Test
    fun `源不存在时报NotFound而不是空复制成功`() = runBlocking {
        MockWebServer().use { server ->
            val fake = FakeS3()   // 空桶
            server.dispatcher = fake
            server.start()
            val vfs = S3Vfs(config(server.url("/").toString()), environment())
            try {
                val error = runCatching {
                    vfs.rename(VfsUri.of("s3", "bucket", "/missing"), VfsUri.of("s3", "bucket", "/copy"))
                }.exceptionOrNull()
                assertTrue("源不存在必须报 NotFound：$error", error is VfsException.NotFound)
                assertTrue("不能复制出任何对象：${fake.copyTargets}", fake.copyTargets.isEmpty())
            } finally {
                vfs.close()
            }
        }
    }

    @Test
    fun `serverSideCopy中途失败同样回滚并带数量`() = runBlocking {
        MockWebServer().use { server ->
            val fake = fake().apply { failCopyTarget = "backup/b.jpg" }
            server.dispatcher = fake
            server.start()
            val vfs = S3Vfs(config(server.url("/").toString()), environment())
            try {
                val error = runCatching {
                    vfs.serverSideCopy(VfsUri.of("s3", "bucket", "/photos"), VfsUri.of("s3", "bucket", "/backup"))
                }.exceptionOrNull()
                assertTrue("服务端复制失败要如实抛：$error", error is VfsException)
                assertTrue("文案带目标前缀：${error?.message}", error?.message.orEmpty().contains("s3://bucket/backup/"))
                assertTrue("目标不能留半份：${fake.objects.keys}", fake.objects.keys.none { it.startsWith("backup/") })
            } finally {
                vfs.close()
            }
        }
    }

    /** R-A3 ①：回滚本身失败时，必须如实报残留数量与前缀（不能静默当作已清理）。 */
    @Test
    fun `回滚失败时如实报残留数量与前缀`() = runBlocking {
        MockWebServer().use { server ->
            val fake = fake().apply {
                failCopyTarget = "photos-copy/b.jpg"
                failDeleteAll = true      // DeleteObjects 全 500
            }
            server.dispatcher = fake
            server.start()
            val vfs = S3Vfs(config(server.url("/").toString()), environment())
            try {
                val error = runCatching {
                    vfs.rename(VfsUri.of("s3", "bucket", "/photos"), VfsUri.of("s3", "bucket", "/photos-copy"))
                }.exceptionOrNull()
                assertTrue("必须失败：$error", error is VfsException)
                val message = error?.message.orEmpty()
                assertTrue("要说明回滚失败：$message", message.contains("回滚失败"))
                assertTrue("要给残留数量：$message", message.contains("目标仍残留 1 个对象"))
                assertTrue("要给目标前缀：$message", message.contains("s3://bucket/photos-copy/"))
                assertTrue(
                    "残留对象确实还在（文案没骗人）：${fake.objects.keys}",
                    fake.objects.containsKey("photos-copy/a.jpg"),
                )
            } finally {
                vfs.close()
            }
        }
    }

    /** R-A3 ②：复制成功但删源失败 → SourceCleanupFailed（MOVE 快路径靠它标记 sourceCopied）。 */
    @Test
    fun `删源失败抛SourceCleanupFailed且保留数量与前缀`() = runBlocking {
        MockWebServer().use { server ->
            val fake = fake().apply { failDeleteKeys = setOf("photos/a.jpg") }
            server.dispatcher = fake
            server.start()
            val vfs = S3Vfs(config(server.url("/").toString()), environment())
            try {
                val from = VfsUri.of("s3", "bucket", "/photos")
                val to = VfsUri.of("s3", "bucket", "/photos-copy")
                val error = runCatching { vfs.rename(from, to) }.exceptionOrNull()
                assertTrue("必须是 SourceCleanupFailed（不是 Io）：$error", error is VfsException.SourceCleanupFailed)
                val cleanup = error as VfsException.SourceCleanupFailed
                assertEquals("source 要指向源", from, cleanup.source)
                assertEquals("target 要指向已完整写入的目标", to, cleanup.target)
                val message = cleanup.message.orEmpty()
                assertTrue("文案要带复制数量与前缀：$message", message.contains("已复制 3 个对象到 s3://bucket/photos-copy/"))
                assertTrue("文案要说明源还在、可手动删除：$message", message.contains("源仍在 /photos"))
                assertTrue(
                    "目标侧必须是完整的一份：${fake.objects.keys}",
                    fake.objects.keys.containsAll(listOf("photos-copy/a.jpg", "photos-copy/b.jpg", "photos-copy/c.jpg")),
                )
            } finally {
                vfs.close()
            }
        }
    }

    /** R-A2：目标侧原本就有的 key 被覆盖后，**回滚不能删**（否则用户原有数据消失）。 */
    @Test
    fun `目标已有同名对象时回滚不删除用户原有数据`() = runBlocking {
        MockWebServer().use { server ->
            val fake = fake().apply {
                objects["backup/a.jpg"] = ByteArray(99)      // 目标侧用户原有对象
                failCopyTarget = "backup/b.jpg"
            }
            server.dispatcher = fake
            server.start()
            val vfs = S3Vfs(config(server.url("/").toString()), environment())
            try {
                val error = runCatching {
                    vfs.serverSideCopy(VfsUri.of("s3", "bucket", "/photos"), VfsUri.of("s3", "bucket", "/backup"))
                }.exceptionOrNull()
                assertTrue("必须失败：$error", error is VfsException)
                val message = error?.message.orEmpty()
                assertTrue(
                    "文案要指出「原本已存在、内容已被覆盖、未删除」：$message",
                    message.contains("1 个目标原本已存在、内容已被覆盖，未删除"),
                )
                assertTrue(
                    "用户原有的 backup/a.jpg 不能被回滚删掉：${fake.deletedKeys}",
                    "backup/a.jpg" !in fake.deletedKeys,
                )
                assertTrue("它还必须留在目标里：${fake.objects.keys}", fake.objects.containsKey("backup/a.jpg"))
                assertFalse("本次新建的 backup/... 不应残留（除被覆盖的那一个）",
                    fake.objects.keys.any { it.startsWith("backup/") && it != "backup/a.jpg" })
            } finally {
                vfs.close()
            }
        }
    }
}
