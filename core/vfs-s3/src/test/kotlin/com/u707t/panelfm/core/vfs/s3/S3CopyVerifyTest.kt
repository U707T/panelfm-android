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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.kxml2.io.KXmlParser
import org.xmlpull.v1.XmlPullParser
import java.nio.file.Files

/**
 * S3「200 也可能是失败」与「删源只删已复制清单」的守卫。
 *
 * 两个真实的数据丢失路径：
 *
 *  1. `CopyObject` / `DeleteObjects` 的 200 响应体**读到一半断链**时，旧实现用
 *     `runCatching { body.string() }.getOrDefault("")` 把异常折成空串，随后 `contains("<Error>")`
 *     为假 → 判定成功 → `S3Vfs.rename` 立刻删掉源对象：响应体没读到、复制没确认、源却没了。
 *  2. 删源时旧实现**重新枚举整个源前缀**再全删：`copyRecursive` 枚举完到删除之间，另一个客户端
 *     写进源前缀的新对象会被一起删掉（目标里没有、源里也没了）。
 *
 * 现在：复制结果按 `200 + <CopyObjectResult>`（或 HEAD 复核）确认，删源只按「本次已确认复制
 * 成功的 key 清单」分批删除；任何一步读不到结果都按失败处理并保留源文件。
 */
class S3CopyVerifyTest {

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
        S3Config(endpoint, "endpoint", "AK", "SK", "us-east-1", true, null, null, 3_000)

    private fun environment() = VfsEnv(
        AppDirs(Files.createTempDirectory("s3files").toString(), Files.createTempDirectory("s3cache").toString()),
        PanelDispatchers(Dispatchers.IO, Dispatchers.IO, Dispatchers.Default, Dispatchers.Default),
    )

    /** 「200 但响应体中断」→ 复制未确认 → 改名必须失败，且**源文件一个都不能少**。 */
    @Test
    fun `200但复制响应体中断时改名失败并保留源`() = runBlocking {
        MockWebServer().use { server ->
            val fake = S3FakeServer().apply {
                seed("photos/a.jpg")
                truncatedCopyBodyFor = "photos-copy/a.jpg"
            }
            server.dispatcher = fake
            server.start()
            val vfs = S3Vfs(config(server.url("/").toString()), environment())
            try {
                val error = runCatching {
                    vfs.rename(
                        VfsUri.of("s3", "bucket", "/photos/a.jpg"),
                        VfsUri.of("s3", "bucket", "/photos-copy/a.jpg"),
                    )
                }.exceptionOrNull()
                assertTrue("响应体断链必须如实失败：$error", error is VfsException)
                assertTrue(
                    "文案要说明响应体读取失败：${error?.message}",
                    error?.message.orEmpty().contains("响应体读取失败"),
                )
                assertTrue("源文件必须还在：${fake.objects.keys}", fake.objects.containsKey("photos/a.jpg"))
                assertFalse("绝不能删源：${fake.deletedKeys}", fake.deletedKeys.contains("photos/a.jpg"))
            } finally {
                vfs.close()
            }
        }
    }

    /** 200 + `<Error>` 根元素：复制失败，源必须保留（不能因为状态码 200 就当成功）。 */
    @Test
    fun `200但响应体是Error时判定失败并保留源`() = runBlocking {
        MockWebServer().use { server ->
            val fake = S3FakeServer().apply {
                seed("photos/a.jpg")
                errorBodyCopyFor = "photos-copy/a.jpg"
            }
            server.dispatcher = fake
            server.start()
            val vfs = S3Vfs(config(server.url("/").toString()), environment())
            try {
                val error = runCatching {
                    vfs.rename(
                        VfsUri.of("s3", "bucket", "/photos/a.jpg"),
                        VfsUri.of("s3", "bucket", "/photos-copy/a.jpg"),
                    )
                }.exceptionOrNull()
                assertTrue("必须失败：$error", error is VfsException)
                val message = error?.message.orEmpty()
                assertTrue("文案要指出 CopyObject 失败：$message", message.contains("CopyObject 失败"))
                assertTrue("要带服务端错误码：$message", message.contains("InternalError"))
                assertTrue("源文件必须还在：${fake.objects.keys}", fake.objects.containsKey("photos/a.jpg"))
                assertFalse("绝不能删源：${fake.deletedKeys}", fake.deletedKeys.contains("photos/a.jpg"))
            } finally {
                vfs.close()
            }
        }
    }

    /**
     * 复制期间另一个客户端往源前缀写入新对象：改名完成后它必须**留在源里**。
     *
     * 旧实现删源时重新枚举 `photos/`，会把这个新对象一起删掉 —— 目标里没有、源里也没了。
     */
    @Test
    fun `改名只删已复制清单_复制期间新增的源对象必须留下`() = runBlocking {
        MockWebServer().use { server ->
            val lateKey = "photos/late.jpg"
            val fake = S3FakeServer().apply {
                seed("photos/a.jpg", "photos/b.jpg")
                onCopy = { target ->
                    // 复制第一个对象的过程中，另一个客户端写入 photos/late.jpg
                    if (target == "photos-copy/a.jpg") objects[lateKey] = ByteArray(2)
                }
            }
            server.dispatcher = fake
            server.start()
            val vfs = S3Vfs(config(server.url("/").toString()), environment())
            try {
                assertEquals(
                    true,
                    vfs.rename(VfsUri.of("s3", "bucket", "/photos"), VfsUri.of("s3", "bucket", "/photos-copy")),
                )
                assertTrue("目标要完整：${fake.objects.keys}", fake.objects.keys.containsAll(listOf("photos-copy/a.jpg", "photos-copy/b.jpg")))
                assertTrue(
                    "已复制成功的源对象要删掉：${fake.objects.keys}",
                    fake.objects.keys.none { it == "photos/a.jpg" || it == "photos/b.jpg" },
                )
                assertTrue(
                    "复制期间新写入的源对象不能被删（否则目标里没有、源里也没了）：${fake.objects.keys} / deleted=${fake.deletedKeys}",
                    fake.objects.containsKey(lateKey),
                )
                assertFalse("新对象不能被删：${fake.deletedKeys}", fake.deletedKeys.contains(lateKey))
            } finally {
                vfs.close()
            }
        }
    }

    /** 兼容实现返回 200 + 空响应体：用 HEAD 向服务端复核，确认目标存在才算成功。 */
    @Test
    fun `复制返回空响应体时用HEAD复核确认成功`() = runBlocking {
        MockWebServer().use { server ->
            val fake = S3FakeServer().apply {
                seed("photos/a.jpg")
                emptyCopyBodyFor = "photos-copy/a.jpg"
            }
            server.dispatcher = fake
            server.start()
            val vfs = S3Vfs(config(server.url("/").toString()), environment())
            try {
                assertEquals(
                    true,
                    vfs.rename(
                        VfsUri.of("s3", "bucket", "/photos/a.jpg"),
                        VfsUri.of("s3", "bucket", "/photos-copy/a.jpg"),
                    ),
                )
                assertTrue("目标应存在：${fake.objects.keys}", fake.objects.containsKey("photos-copy/a.jpg"))
                assertFalse("复核通过后源应删除：${fake.objects.keys}", fake.objects.containsKey("photos/a.jpg"))
            } finally {
                vfs.close()
            }
        }
    }

    /** 删源时 200 响应体中断 → 不能报成功（SourceCleanupFailed，而不是悄悄返回 true）。 */
    @Test
    fun `删源响应体中断时不报成功`() = runBlocking {
        MockWebServer().use { server ->
            val fake = S3FakeServer().apply {
                seed("photos/a.jpg")
                truncatedDeleteBody = true
            }
            server.dispatcher = fake
            server.start()
            val vfs = S3Vfs(config(server.url("/").toString()), environment())
            try {
                val error = runCatching {
                    vfs.rename(VfsUri.of("s3", "bucket", "/photos"), VfsUri.of("s3", "bucket", "/photos-copy"))
                }.exceptionOrNull()
                assertTrue("必须是 SourceCleanupFailed：$error", error is VfsException.SourceCleanupFailed)
                val message = error?.message.orEmpty()
                assertTrue("文案要带已复制数量：$message", message.contains("已复制 1 个对象"))
                assertTrue("文案要说清删除源失败：$message", message.contains("删除源失败"))
                assertTrue("文案要指出响应体无法确认：$message", message.contains("响应体读取失败"))
            } finally {
                vfs.close()
            }
        }
    }
}
