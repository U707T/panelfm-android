package com.u707t.panelfm.core.vfs.s3

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「实际发送的 query 字符串」与「参与签名的 canonical query」必须逐字节一致。
 *
 * 回归背景（与 [S3SigningPathTest] 同一类问题，path 侧已修、query 侧漏了）：
 * 发送侧原用 `HttpUrl.Builder.addQueryParameter`，由 OkHttp 的 query 编码集决定字节，
 * 与 SigV4 的 canonical query 有两处实测差异（OkHttp 4.12 / 5.4 相同）：
 *  - `*` 原样留在 query 里，而 canonical 要 `%2A`；
 *  - `~` 被编码成 `%7E`，而 canonical 把它当未保留字符；
 *  - 发送顺序是插入序，canonical 是「按编码后 key/value 排序」。
 * 任一处不同 → `SignatureDoesNotMatch`：含这类字符的 `prefix` / `continuation-token`
 * 永远列不出来（翻页必失败），而 403 文案又把人引向「改 AK/SK」，越改越错。
 *
 * 现在两侧共用 [SigV4.canonicalQueryPairs]（同一排序 + 同一 [SigV4.uriEncode]），
 * 这里用**生产代码**的 `url()` 断言三个不变量：
 *  ① `url().encodedQuery` == `SigV4.canonicalQuery(query)`（含顺序）；
 *  ② 契约字符确实被编码（`*` → `%2A`、`+` → `%2B`、`/` → `%2F`、`~` 保留）；
 *  ③ 真实发出的请求行也带同一个 query（MockWebServer 抓包）。
 */
class S3SigningQueryTest {

    private fun client(pathStyle: Boolean = true) = S3Client(
        S3Config(
            endpoint = "https://s3.example.com",
            uriAuthority = "s3.example.com:443",
            accessKey = "AK",
            secretKey = "SK",
            region = "us-east-1",
            pathStyle = pathStyle,
            downloadDomain = null,
            bucket = null,
            timeoutMs = 5_000L,
        )
    )

    private fun wireQuery(url: HttpUrl): String = url.encodedQuery.orEmpty()

    private fun assertSigningMatchesWire(query: Map<String, String?>, bucket: String? = "photos", key: String? = null) {
        val url = client().url(bucket, key, query)
        assertEquals(
            "发送的 query 必须与 canonical query 一致：$query",
            SigV4.canonicalQuery(query),
            wireQuery(url),
        )
    }

    @Test
    fun `星号与波浪号按 canonical 口径编码`() {
        // 这两处才是 OkHttp 与 canonical 真正分叉的字符（实测 4.12 / 5.4 一致）：
        //  `*` 被 OkHttp 原样保留 → 签名侧要 %2A
        //  `~` 被 OkHttp 编成 %7E → 签名侧是未保留字符
        val star = client().url("photos", key = null, query = mapOf("prefix" to "a*b/"))
        assertEquals("prefix=a%2Ab%2F", wireQuery(star))
        val tilde = client().url("photos", key = null, query = mapOf("prefix" to "a~b"))
        assertEquals("prefix=a~b", wireQuery(tilde))
        assertSigningMatchesWire(mapOf("prefix" to "a*b/"))
        assertSigningMatchesWire(mapOf("prefix" to "a~b"))
        assertSigningMatchesWire(mapOf("continuation-token" to "1*2~3+/="))
    }

    @Test
    fun `加号 斜杠 等号 都被编码且两侧一致`() {
        val url = client().url("photos", key = null, query = mapOf("prefix" to "a+b/"))
        assertEquals("prefix=a%2Bb%2F", wireQuery(url))
        assertSigningMatchesWire(mapOf("prefix" to "a+b/"))

        // continuation-token 是 base64：`+` `/` `=` 是常态，旧实现三种都会签错
        val token = "1+2/3=4"
        val tokenUrl = client().url("photos", key = null, query = mapOf("continuation-token" to token))
        assertEquals("continuation-token=1%2B2%2F3%3D4", wireQuery(tokenUrl))
        assertSigningMatchesWire(mapOf("continuation-token" to token))
    }

    @Test
    fun `中文 空格 百分号 与 delimiter 两侧一致`() {
        listOf(
            mapOf("prefix" to "中文 目录/"),
            mapOf("prefix" to "100%/a b"),
            mapOf("delimiter" to "/"),
            mapOf("prefix" to "a&b=c?d#e"),
            mapOf("prefix" to "a+b/", "continuation-token" to "x/y+z="),
        ).forEach { assertSigningMatchesWire(it) }
    }

    @Test
    fun `无值参数与多参数顺序一致`() {
        // DeleteObjects 的 `?delete`：值为空，签名与发送都必须是 `delete=`
        val url = client().url("photos", key = null, query = mapOf("delete" to null))
        assertEquals("delete=", wireQuery(url))
        assertSigningMatchesWire(mapOf("delete" to null))

        // 参数按编码后的 key 排序：delimiter < list-type < max-keys < prefix
        val listQuery = mapOf(
            "list-type" to "2",
            "max-keys" to "1000",
            "prefix" to "a+b/",
            "delimiter" to "/",
        )
        assertEquals(
            "delimiter=%2F&list-type=2&max-keys=1000&prefix=a%2Bb%2F",
            wireQuery(client().url("photos", key = null, query = listQuery)),
        )
        assertSigningMatchesWire(listQuery)
    }

    @Test
    fun `虚拟主机形态与大写十六进制一致`() {
        val q = mapOf("prefix" to "a+b/", "continuation-token" to "AAA+/=")
        val pathStyle = client().url("photos", key = null, query = q)
        val virtualHost = client(pathStyle = false).url("photos", key = null, query = q)
        assertEquals(SigV4.canonicalQuery(q), wireQuery(pathStyle))
        assertEquals(SigV4.canonicalQuery(q), wireQuery(virtualHost))
        // 编码必须是大写十六进制（AWS 的契约；小写会被判签名不匹配）
        val encoded = wireQuery(pathStyle)
        assertTrue("必须是大写十六进制：$encoded", encoded.contains("%2B") && !encoded.contains("%2b"))
    }

    @Test
    fun `真实请求行的 query 与 canonical query 一致`() = runBlocking {
        val originalParserFactory = S3Client.parserFactory
        S3Client.parserFactory = { org.kxml2.io.KXmlParser() }
        try {
            MockWebServer().use { server ->
                server.enqueue(MockResponse().setBody("<ListBucketResult></ListBucketResult>"))
                val client = S3Client(
                    S3Config(server.url("/").toString(), "endpoint", "AK", "SK", "us-east-1", true, null, null, 5_000L)
                )
                try {
                    val query = mapOf(
                        "list-type" to "2",
                        "max-keys" to "1000",
                        "prefix" to "a+b/中文/",
                        "delimiter" to "/",
                    )
                    client.listObjects("photos", "a+b/中文/", delimiter = "/")
                    val recorded = server.takeRequest()
                    // 请求行：`/photos?<query>`（path-style）
                    assertEquals("/photos?${SigV4.canonicalQuery(query)}", recorded.path)
                    // 签名头本身仍按 SigV4 规范（amzDate 每次不同，只核对结构与凭证范围）
                    val auth = recorded.getHeader("Authorization").orEmpty()
                    assertTrue("缺少 Authorization：$auth", auth.startsWith("AWS4-HMAC-SHA256 Credential=AK/"))
                    assertTrue(
                        "签名头列表应只含 host / amz 头：$auth",
                        auth.contains("SignedHeaders=host;x-amz-content-sha256;x-amz-date,"),
                    )
                } finally {
                    client.close()
                }
            }
        } finally {
            S3Client.parserFactory = originalParserFactory
        }
    }
}
