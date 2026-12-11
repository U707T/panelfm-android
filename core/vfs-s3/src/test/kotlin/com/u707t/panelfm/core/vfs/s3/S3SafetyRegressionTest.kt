package com.u707t.panelfm.core.vfs.s3

import com.u707t.panelfm.core.common.AppDirs
import com.u707t.panelfm.core.common.PanelDispatchers
import com.u707t.panelfm.core.vfs.VfsEnv
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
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
 * S3 破坏性操作 / 错误映射的守卫（审计 🟡）：
 *
 *  - **桶根删除 = DeleteBucket**：连接根把每个 Bucket 列成目录，用户在「Bucket 文件夹」上点删除时，
 *    旧实现 `bucketOf(u)` 非空即进 `deleteRecursive(bucket, "")`；`isDir`（`key.isNotEmpty()`）恒 false，
 *    于是走 `deleteObject(bucket, "")`。`S3Client.url()` 对空 key 不追加路径段 →
 *    真实请求是 `DELETE /<bucket>` —— 删掉整个桶（连桶策略 / 生命周期 / 版本化 / tag），
 *    非空桶回 409 还被映射成 `Conflict(s3://unknown/)`。
 *  - 403 丢弃服务端 `<Code>`：`RequestTimeTooSkewed` / `SignatureDoesNotMatch` / `AccessDenied`
 *    得到同一句「检查 AK/SK」，用户改凭据改到崩也修不好时钟偏移。
 *  - 分页游标不前进时 `do/while` 原地无限翻页 → 条目列表无界增长（OOM）。
 *
 * 这里用 MockWebServer 数请求数：桶根删除必须**一个请求都不发**。
 */
class S3SafetyRegressionTest {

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

    private fun config(endpoint: String, authority: String = "endpoint") =
        S3Config(endpoint, authority, "AK", "SK", "us-east-1", true, null, null, 5_000L)

    private fun environment() = VfsEnv(
        AppDirs(Files.createTempDirectory("s3files").toString(), Files.createTempDirectory("s3cache").toString()),
        PanelDispatchers(Dispatchers.IO, Dispatchers.IO, Dispatchers.Default, Dispatchers.Default),
    )

    @Test
    fun `对桶根删除抛 Unsupported 且一个请求都不发`() = runBlocking {
        MockWebServer().use { server ->
            val vfs = S3Vfs(config(server.url("/").toString()), environment())
            try {
                for (bucketRoot in listOf("/", "")) {
                    val error = runCatching {
                        vfs.delete(listOf(VfsUri.of("s3", "photos", bucketRoot)))
                    }.exceptionOrNull()
                    assertTrue(
                        "桶根删除必须是 Unsupported，实际=${error?.javaClass?.name}: ${error?.message}",
                        error is VfsException.Unsupported,
                    )
                    assertTrue(
                        "文案要告诉用户怎么做：${error?.message}",
                        error?.message?.contains("Bucket 内部") == true,
                    )
                }
                assertEquals("桶根删除绝不能发出 DeleteBucket 请求", 0, server.requestCount)
            } finally {
                vfs.close()
            }
        }
    }

    @Test
    fun `桶内对象删除照旧发出 HEAD 与 DELETE`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Length", "3"))
            server.enqueue(MockResponse().setResponseCode(204))
            val vfs = S3Vfs(config(server.url("/").toString()), environment())
            try {
                vfs.delete(listOf(VfsUri.of("s3", "photos", "/dir/a.txt")))
                val head = server.takeRequest()
                val delete = server.takeRequest()
                assertEquals("HEAD", head.method)
                assertEquals("/photos/dir/a.txt", head.path)
                assertEquals("DELETE", delete.method)
                assertEquals("/photos/dir/a.txt", delete.path)
            } finally {
                vfs.close()
            }
        }
    }

    @Test
    fun `403 按服务端 Code 给区分提示并带上 bucket 与 key`() = runBlocking {
        MockWebServer().use { server ->
            val client = S3Client(config(server.url("/").toString()))
            try {
                server.enqueue(
                    MockResponse().setResponseCode(403)
                        .setBody("<Error><Code>RequestTimeTooSkewed</Code><Message>clock</Message></Error>")
                )
                val skew = runCatching { client.getBytes("photos", "a+b.txt", 0, 4) }.exceptionOrNull()
                assertTrue("403 必须是 Auth：${skew?.javaClass?.name}", skew is VfsException.Auth)
                assertTrue("要提示校准时间：${skew?.message}", skew?.message?.contains("校准系统时间") == true)
                assertTrue("要带 bucket/key 上下文：${skew?.message}", skew?.message?.contains("s3://photos/a+b.txt") == true)
                assertTrue("要带上服务端 Code：${skew?.message}", skew?.message?.contains("RequestTimeTooSkewed") == true)

                server.enqueue(
                    MockResponse().setResponseCode(403)
                        .setBody("<Error><Code>SignatureDoesNotMatch</Code></Error>")
                )
                val sign = runCatching { client.getBytes("photos", "a+b.txt", 0, 4) }.exceptionOrNull()
                assertTrue(
                    "签名错要指向 Region/编码而不是 AK/SK：${sign?.message}",
                    sign?.message?.contains("签名不匹配") == true,
                )
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun `桶级 409 不再落成 s3 协议里的 unknown`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setResponseCode(409)
                    .setBody("<Error><Code>BucketNotEmpty</Code></Error>")
            )
            val client = S3Client(config(server.url("/").toString()))
            try {
                val error = runCatching { client.deleteObject("photos", "") }.exceptionOrNull()
                assertTrue("桶级 409 应是协议错误（带上下文）：${error?.javaClass?.name}", error is VfsException.ProtocolError)
                assertTrue("必须带 bucket：${error?.message}", error?.message?.contains("s3://photos/") == true)
                assertTrue("必须带服务端 Code：${error?.message}", error?.message?.contains("BucketNotEmpty") == true)
                assertTrue("不能出现 unknown：${error?.message}", error?.message?.contains("unknown") != true)
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun `分页游标不前进时报协议错误而不是无限翻页`() = runBlocking {
        val page = """<?xml version="1.0" encoding="UTF-8"?>""" +
            """<ListBucketResult xmlns="http://s3.amazonaws.com/doc/2006-03-01/">""" +
            """<Prefix>dir/</Prefix><IsTruncated>true</IsTruncated>""" +
            """<NextContinuationToken>tok-same</NextContinuationToken>""" +
            """<Contents><Key>dir/f.txt</Key><Size>1</Size></Contents>""" +
            """</ListBucketResult>"""
        MockWebServer().use { server ->
            repeat(3) { server.enqueue(MockResponse().setBody(page)) }
            val vfs = S3Vfs(config(server.url("/").toString()), environment())
            try {
                val error = runCatching { vfs.list(VfsUri.of("s3", "photos", "/dir")) }.exceptionOrNull()
                assertTrue("同 token 必须报协议错误：${error?.javaClass?.name}: ${error?.message}", error is VfsException.ProtocolError)
                assertTrue("文案要说明游标未前进：${error?.message}", error?.message?.contains("分页游标未前进") == true)
                // 第一页 + 第二页（同 token 即停）：绝不能把预置的 3 页全拉完
                assertEquals(2, server.requestCount)
            } finally {
                vfs.close()
            }
        }
    }
}
