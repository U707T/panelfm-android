package com.u707t.panelfm.core.vfs.s3

import com.u707t.panelfm.core.common.toHex
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * AWS Signature V4 签名（S3）。
 *  - 可测试：对官方测试向量（Example: GET Object）逐字节一致
 *  - 支持 path-style 与 virtual-host style，支持 UNSIGNED-PAYLOAD（流式上传）
 */
object SigV4 {

    const val ALGORITHM = "AWS4-HMAC-SHA256"
    const val EMPTY_SHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    const val UNSIGNED_PAYLOAD = "UNSIGNED-PAYLOAD"

    data class Signed(
        val authorization: String,
        val amzDate: String,
        val contentSha256: String,
        val signedHeaders: String,
    )

    private val amzDateFmt = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
    private val dateFmt = DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC)

    fun hex(data: ByteArray): String = data.toHex()

    fun sha256Hex(data: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(data))

    private fun hmac(key: ByteArray, data: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data.toByteArray(Charsets.UTF_8))
    }

    private fun signingKey(secret: String, date: String, region: String, service: String = "s3"): ByteArray {
        val kDate = hmac(("AWS4" + secret).toByteArray(Charsets.UTF_8), date)
        val kRegion = hmac(kDate, region)
        val kService = hmac(kRegion, service)
        return hmac(kService, "aws4_request")
    }

    /** RFC3986 编码（'+' 用 %20，空格用 %20，'/' 保留） */
    fun uriEncode(value: String, encodeSlash: Boolean = true): String {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val sb = StringBuilder(bytes.size)
        for (byte in bytes) {
            val b = byte.toInt() and 0xff
            when {
                b in 'A'.code..'Z'.code || b in 'a'.code..'z'.code || b in '0'.code..'9'.code ||
                    b == '-'.code || b == '_'.code || b == '.'.code || b == '~'.code -> sb.append(b.toChar())
                b == '/'.code && !encodeSlash -> sb.append('/')
                else -> sb.append('%').append("0123456789ABCDEF"[b ushr 4]).append("0123456789ABCDEF"[b and 0x0f])
            }
        }
        return sb.toString()
    }

    /**
     * canonical URI：逐段 RFC3986 编码（`'/'` 作为分隔符保留）。
     *
     * 单独抽出来是为了能测：`S3Client` 必须把「真实发送的编码路径」还原成未编码形式再交给它，
     * 两者必须能相互还原（见 `S3SigningPathTest`）。
     */
    fun canonicalUri(path: String): String =
        if (path.isEmpty()) "/" else "/" + path.trimStart('/').split('/').joinToString("/") { uriEncode(it) }

    /**
     * canonical query：按编码后的 key / value 排序后拼接。
     *
     * 与 [canonicalUri] 同一口径（一律 RFC3986），并且**必须**是发送侧的唯一来源：
     * `S3Client` 用同一个排序 + 同一个 [uriEncode] 生成真实 query 串（见 `S3SigningQueryTest`）。
     *
     * 旧实现两侧各自编码：发送侧走 OkHttp 的 `addQueryParameter`。实测（OkHttp 4.12 / 5.4）它的
     * query 编码集与本函数有两处不同 —— `*` 原样保留（canonical 要 `%2A`）、`~` 被编码成 `%7E`
     * （在 canonical 里是未保留字符）；而且发送顺序是插入序，canonical 是排序序。
     * 任一处不同，服务器算出的签名都对不上 → 403 `SignatureDoesNotMatch`：
     * 含 `*` / `~` 的 prefix、或带这类字符的 continuation-token，都会永远列不出来。
     */
    fun canonicalQuery(query: Map<String, String?>): String = canonicalQueryPairs(query)
        .joinToString("&") { (k, v) -> "$k=$v" }

    /** 排序 + 编码后的 query 参数（发送侧与签名侧共用，保证逐字节一致）。 */
    fun canonicalQueryPairs(query: Map<String, String?>): List<Pair<String, String>> = query.entries
        .sortedWith(compareBy({ uriEncode(it.key) }, { uriEncode(it.value ?: "") }))
        .map { uriEncode(it.key) to uriEncode(it.value ?: "") }

    /**
     * @param method GET/PUT/POST/DELETE/HEAD
     * @param path 已经解码的路径（内部会做 canonical 编码）
     * @param query 参数对（值可为空）
     */
    fun sign(
        method: String,
        host: String,               // 含端口（若有）
        path: String,
        query: Map<String, String?>,
        headers: Map<String, String>,
        payloadHash: String,
        accessKey: String,
        secretKey: String,
        region: String,
        now: Instant = Instant.now(),
    ): Signed {
        val amzDate = amzDateFmt.format(now)
        val date = dateFmt.format(now)

        val canonicalUri = canonicalUri(path)
        val canonicalQuery = canonicalQuery(query)

        val allHeaders = headers.toMutableMap()
        allHeaders["host"] = host
        allHeaders["x-amz-date"] = amzDate
        allHeaders["x-amz-content-sha256"] = payloadHash

        val sortedNames = allHeaders.keys.map { it.lowercase() }.distinct().sorted()
        val canonicalHeaders = sortedNames.joinToString("") { name ->
            "$name:${(allHeaders.entries.first { it.key.lowercase() == name }.value).trim()}\n"
        }
        val signedHeaders = sortedNames.joinToString(";")

        val canonicalRequest = listOf(
            method,
            canonicalUri,
            canonicalQuery,
            canonicalHeaders,
            signedHeaders,
            payloadHash,
        ).joinToString("\n")

        val scope = "$date/$region/s3/aws4_request"
        val stringToSign = listOf(ALGORITHM, amzDate, scope, sha256Hex(canonicalRequest.toByteArray())).joinToString("\n")

        val signature = hex(hmac(signingKey(secretKey, date, region), stringToSign))
        // 注意格式：AWS 规范里逗号后没有空格（服务器虽宽容，但按规范最稳）
        val authorization = "$ALGORITHM Credential=$accessKey/$scope,SignedHeaders=$signedHeaders,Signature=$signature"

        return Signed(authorization, amzDate, payloadHash, signedHeaders)
    }
}
