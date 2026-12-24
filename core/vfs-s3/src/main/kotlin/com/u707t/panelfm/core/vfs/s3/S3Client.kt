package com.u707t.panelfm.core.vfs.s3

import android.util.Xml
import com.u707t.panelfm.core.common.Logx
import com.u707t.panelfm.core.vfs.VfsException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import org.xmlpull.v1.XmlPullParser
import java.io.IOException
import java.io.InputStream
import java.io.ByteArrayOutputStream
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * 自研 S3 客户端（OkHttp + SigV4）。
 *  - path-style / virtual-host style 都支持；R2 / COS / OSS / MinIO / 七牛 兼容
 *  - 列表分页（continuation-token）、Range 读、Multipart 上传（边传边分片）
 *  - 自定义下载域名：下载与播放可直接走它（不签名）
 */
class S3Client(private val cfg: S3Config) {

    data class Entry(
        val key: String,
        val size: Long,
        val lastModified: Long,
        val etag: String?,
        val isPrefix: Boolean,
    )

    data class ListResult(val entries: List<Entry>, val nextToken: String?, val truncated: Boolean)

    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(cfg.timeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(cfg.timeoutMs.coerceAtLeast(30_000L), TimeUnit.MILLISECONDS)
        .writeTimeout(cfg.timeoutMs.coerceAtLeast(30_000L), TimeUnit.MILLISECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .apply {
            // 自签 HTTPS（自建 MinIO / 私有 S3 网关）必须显式放开校验。
            // 旧实现这里完全没有 TLS 配置，导致「信任自签证书」开关对 S3 静默无效、
            // 连接必然握手失败。仅当用户对该连接开启该选项时才生效。
            if (cfg.secure && cfg.trustSelfSigned) {
                sslSocketFactory(
                    com.u707t.panelfm.core.vfs.TlsTrust.socketFactory,
                    com.u707t.panelfm.core.vfs.TlsTrust.trustManager,
                )
                hostnameVerifier { _, _ -> true }
            }
        }
        .build()

    // ------------------------------------------------------------------ URL 构造

    private fun baseUrl(bucket: String?): HttpUrl {
        val base = cfg.endpoint.toHttpUrlOrNull() ?: throw VfsException.ProtocolError("非法的端点：${cfg.endpoint}")
        val useVirtualHost = !cfg.pathStyle && bucket != null
        return if (useVirtualHost) {
            base.newBuilder().host("$bucket.${base.host}").build()
        } else {
            base
        }
    }

    /** 请求 URL 构造。`internal` 是为了让 `S3SigningPathTest` 能断言「发送路径 == 签名路径」。 */
    internal fun url(bucket: String?, key: String?, query: Map<String, String?> = emptyMap()): HttpUrl {
        val builder = baseUrl(bucket).newBuilder()
        if (cfg.pathStyle && bucket != null) builder.addPathSegment(bucket)
        // key 必须**逐段预编码**后交给 addEncodedPathSegment：
        //  - `addPathSegment` 会把 `+` 当普通字符**原样留在路径里**（OkHttp 认为它安全），
        //    而 SigV4 的 canonical URI 要求 `+` → `%2B`。两边不一致 → SignatureDoesNotMatch。
        //  - 用我们的 `uriEncode` 先编码（只保留 unreserved：A-Za-z0-9-._~），
        //    路径就与签名用的 canonical URI **逐字节一致**（AWS SDK 也是这么发的）。
        key?.takeIf { it.isNotEmpty() }?.split('/')?.forEach { builder.addEncodedPathSegment(SigV4.uriEncode(it)) }
        // query 与签名同口径：[SigV4.canonicalQueryPairs] 的排序 + 编码结果逐字节发送。
        // 旧实现用 OkHttp 的 addQueryParameter 让第三方编码器决定 query 字节：实测它与
        // canonical 编码差在 `*`（原样保留 vs `%2A`）、`~`（`%7E` vs 原样）和参数顺序上，
        // 任一处不同都 → 403 SignatureDoesNotMatch（含这些字符的 prefix / continuation-token
        // 永远列不出来，而 403 文案还会把人引向改 AK/SK）。
        SigV4.canonicalQueryPairs(query).forEach { (k, v) -> builder.addEncodedQueryParameter(k, v) }
        return builder.build()
    }

    private fun hostHeader(bucket: String?): String {
        val base = cfg.endpoint.toHttpUrlOrNull() ?: throw VfsException.ProtocolError("非法的端点")
        val host = if (!cfg.pathStyle && bucket != null) "$bucket.${base.host}" else base.host
        return if (base.port != HttpUrl.defaultPort(base.scheme)) "$host:${base.port}" else host
    }

    // ------------------------------------------------------------------ 请求发送

    private suspend fun execute(
        method: String,
        bucket: String?,
        key: String?,
        query: Map<String, String?> = emptyMap(),
        extraHeaders: Map<String, String> = emptyMap(),
        body: RequestBody? = null,
        payloadHash: String = SigV4.EMPTY_SHA256,
    ): Response = withContext(Dispatchers.IO) {
        val target = url(bucket, key, query)
        // 签名用「未编码」路径：SigV4 内部会自己逐段编码，避免二次编码。
        val signed = SigV4.sign(
            method = method,
            host = hostHeader(bucket),
            path = signingPathOf(target.encodedPath),
            query = query,
            headers = extraHeaders,
            payloadHash = payloadHash,
            accessKey = cfg.accessKey,
            secretKey = cfg.secretKey,
            region = cfg.region,
        )
        val builder = Request.Builder().url(target)
            .header("Authorization", signed.authorization)
            .header("x-amz-date", signed.amzDate)
            .header("x-amz-content-sha256", payloadHash)
        extraHeaders.forEach { (k, v) -> builder.header(k, v) }
        when (method) {
            "GET" -> builder.get()
            "HEAD" -> builder.head()
            "DELETE" -> builder.delete()
            else -> builder.method(method, body)
        }
        try {
            http.newCall(builder.build()).awaitS3Response()
        } catch (e: UnknownHostException) {
            throw VfsException.Network(VfsException.Network.Kind.DNS, "域名解析失败：${target.host}", e)
        } catch (e: SocketTimeoutException) {
            throw VfsException.Network(VfsException.Network.Kind.TIMEOUT, "连接超时：${target.host}", e)
        } catch (e: IOException) {
            throw VfsException.Network(VfsException.Network.Kind.UNREACHABLE, e.message ?: "网络错误", e)
        }
    }

    private fun check(r: Response, bucket: String?, key: String?): Response {
        if (r.isSuccessful) return r
        val code = r.code
        val msg = runCatching { r.body.string() }.getOrDefault("").take(600)
        r.close()
        throw when (code) {
            403 -> VfsException.Auth(forbiddenMessage(s3Uri(bucket, key), msg), 403)
            404 -> VfsException.NotFound(s3Uri(bucket, key))
            301, 307 -> VfsException.ProtocolError("区域/端点不匹配（$code）：请在连接设置里填写正确的 Region")
            // 桶级请求（key 为空）的 409 基本都是「桶非空 / 桶操作被拒」，
            // 用 Conflict（文案固定为「同名项」）会丢掉 bucket / key 上下文。
            409 -> if (key.isNullOrEmpty()) {
                VfsException.ProtocolError(
                    "S3 冲突（409）：${s3Uri(bucket, key)} 上的桶级操作被拒绝（桶非空或不允许该操作）" +
                        serverCodeOf(msg)?.let { "，服务端 Code=$it" }.orEmpty(),
                )
            } else {
                VfsException.Conflict(s3Uri(bucket, key))
            }
            else -> VfsException.ProtocolError("S3 HTTP $code：$msg")
        }
    }

    /**
     * 403 的真正原因在服务端 `<Code>` 里：`RequestTimeTooSkewed`（设备时间不准）、
     * `SignatureDoesNotMatch`（区域 / 编码）、`AccessDenied`（权限）是三件完全不同的事，
     * 旧实现统一回「检查 AK/SK、桶权限与区域」，用户改凭据改到崩也修不好时钟偏移。
     */
    private fun forbiddenMessage(uri: com.u707t.panelfm.core.vfs.VfsUri, body: String): String {
        val serverCode = serverCodeOf(body)
        val hint = when (serverCode) {
            "RequestTimeTooSkewed", "RequestExpired" -> "设备时间与服务器相差过大：请校准系统时间"
            "SignatureDoesNotMatch" -> "签名不匹配：多为 Region / 端点风格（path-style）或编码不一致"
            "AccessDenied", "Forbidden" -> "该 AK/SK 没有此操作的权限（检查桶策略）"
            "InvalidAccessKeyId" -> "AccessKeyId 无效：请检查 AK"
            "ExpiredToken", "InvalidToken" -> "临时凭证已过期：请重新获取"
            "AuthorizationHeaderMalformed" -> "区域与桶所在区域不一致：请核对 Region"
            else -> "检查 AK/SK、桶权限与区域"
        }
        val suffix = serverCode?.let { "（服务端 Code=$it）" }.orEmpty()
        return "S3 拒绝访问（403）$uri：$hint$suffix"
    }

    /** 从 S3 错误 XML 里取 `<Code>`；HEAD 等无响应体的请求返回 null。 */
    private fun serverCodeOf(body: String): String? =
        Regex("<Code>([^<]+)</Code>").find(body)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }

    /** 错误信息里的 URI：始终带上真实的 bucket / key（旧实现把 key 为空写成 `s3://unknown/`）。 */
    private fun s3Uri(bucket: String?, key: String?): com.u707t.panelfm.core.vfs.VfsUri =
        com.u707t.panelfm.core.vfs.VfsUri.of(
            "s3",
            bucket?.takeIf { it.isNotBlank() } ?: "_",
            key?.takeIf { it.isNotEmpty() }?.let { "/$it" } ?: "/",
        )

    // ------------------------------------------------------------------ 「HTTP 200 也可能失败」的结果体

    /**
     * 200 响应体的解析结果（`CopyObject` / `CompleteMultipartUpload` / `DeleteObjects` 共用）。
     *
     * S3 的这三类写操作都是「状态码 200 也可能是失败」：
     *  - 复制 / 合并出错时错误放在响应体根 `<Error>` 里；
     *  - `DeleteObjects` 的部分失败放在 `<DeleteResult>` 的子 `<Error>` 里。
     *
     * 旧实现只做 `text.contains("<Error>")` 字面匹配，并且把响应体**读取异常**用
     * `runCatching { … }.getOrDefault("")` 折成空串 —— 响应体读到一半断链时 `<Error>` 自然
     * 不存在，于是被判成功，`S3Vfs.rename` 紧接着删掉源对象（数据丢失）。
     */
    private data class ResultBody(
        /** 根元素本地名（小写、去命名空间前缀）；空响应体 / 解析失败 → `null` */
        val root: String?,
        val errorCode: String?,
        val errorMessage: String?,
    ) {
        val hasError: Boolean get() = errorCode != null || root == "error"

        /** 错误摘要（`Code` / `Message`），供文案引用 */
        val detail: String
            get() = listOfNotNull(errorCode, errorMessage).joinToString(" / ").ifEmpty { "服务端未给出错误码" }

        /** 「没拿到预期结果」时的自述，供复核失败文案引用 */
        val summary: String
            get() = if (root == null) "响应体为空或无法解析" else "根元素 <$root>"
    }

    /**
     * 解析 200 结果体：根元素 + `<Error>` 节点（容忍命名空间前缀、缩进、空响应体）。
     *
     * 解析器来自 [parserFactory]（生产 = Android 内置实现，单测 = kxml2）；取不到解析器或解析
     * 中途失败时返回 `root = null`，由调用方按「未确认」处理 —— **绝不把解析不了当成成功**。
     */
    private fun parseResultBody(text: String): ResultBody {
        if (text.isBlank()) return ResultBody(null, null, null)
        var root: String? = null
        var errorCode: String? = null
        var errorMessage: String? = null
        var depth = 0
        var inError = false
        var capture: String? = null
        val captured = StringBuilder()
        try {
            val parser = parserFactory().apply {
                setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                setInput(java.io.StringReader(text))
            }
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        depth++
                        val name = localXmlName(parser.name)
                        if (depth == 1) root = name
                        if (name == "error") inError = true
                        if (inError && (name == "code" || name == "message")) {
                            capture = name
                            captured.setLength(0)
                        }
                    }
                    XmlPullParser.TEXT -> if (capture != null) captured.append(parser.text)
                    XmlPullParser.END_TAG -> {
                        val name = localXmlName(parser.name)
                        if (capture != null && capture == name) {
                            val value = captured.toString().trim()
                            when (name) {
                                "code" -> if (errorCode == null) errorCode = value
                                "message" -> if (errorMessage == null) errorMessage = value
                            }
                            capture = null
                        }
                        if (name == "error") inError = false
                        if (depth > 0) depth--
                    }
                }
                event = parser.next()
            }
        } catch (e: Exception) {
            // 解析器的实现差异只影响「能否解析」，不影响「是否成功」：解析不出就交给调用方复核。
            if (e is kotlinx.coroutines.CancellationException) throw e
            return ResultBody(null, errorCode, errorMessage)
        }
        return ResultBody(root, errorCode, errorMessage)
    }

    private fun localXmlName(raw: String?): String =
        (raw ?: "").substringAfterLast(':').trim().lowercase()

    /**
     * 读 200 响应体。
     *
     * **读取失败一律抛**：读不到响应体就无法确认服务端结果，绝不能折成空串（「没有 `<Error>`
     * 所以成功」）。抛 [VfsException.ProtocolError] 让上层（`S3Vfs`）保留源文件。
     */
    private fun readResultBody(resp: Response, what: String, bucket: String?, key: String?): ResultBody {
        val text = try {
            resp.body.string()
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            val reason = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
            throw VfsException.ProtocolError(
                "$what 响应体读取失败（$reason）：无法确认 ${s3Uri(bucket, key)} 的服务端结果，按失败处理",
                e,
            )
        }
        return parseResultBody(text)
    }

    /**
     * 「200 但不是预期结果」时的兜底复核：HEAD 目标 key 是否真实存在。
     *
     * 部分兼容实现复制成功却不返回 `<CopyObjectResult>`（空体 / 别的根元素）；此时既不能只凭
     * 状态码当成成功，也不该一律判失败 —— 用一次 HEAD 让服务端给答案。不存在 / 查不了 → 抛。
     */
    private suspend fun requireObjectExists(bucket: String, key: String, what: String, result: ResultBody) {
        val exists = try {
            head(bucket, key) != null
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            val reason = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
            throw VfsException.ProtocolError(
                "$what 结果无法确认（${result.summary}）：复核 ${s3Uri(bucket, key)} 失败（$reason），按失败处理",
                e,
            )
        }
        if (!exists) {
            throw VfsException.ProtocolError(
                "$what 返回 200 但结果不是预期的（${result.summary}），且 ${s3Uri(bucket, key)} 不存在：按失败处理",
            )
        }
    }

    // ------------------------------------------------------------------ 操作

    suspend fun listBuckets(): List<String> {
        val resp = execute("GET", null, null)
        return resp.use { r ->
            check(r, null, null)
            val names = ArrayList<String>()
            val parser = newParser(r.body.byteStream())
            var event = parser.eventType
            var currentTag: String? = null
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> currentTag = parser.name.lowercase()
                    XmlPullParser.TEXT -> if (currentTag == "name") names.add(parser.text.trim())
                    XmlPullParser.END_TAG -> if (parser.name.lowercase() == "bucket") currentTag = null
                }
                event = parser.next()
            }
            names.filter { it.isNotEmpty() }
        }
    }

    suspend fun listObjects(
        bucket: String,
        prefix: String,
        delimiter: String? = "/",
        continuationToken: String? = null,
        maxKeys: Int = 1000,
    ): ListResult {
        val query = mutableMapOf<String, String?>(
            "list-type" to "2",
            "max-keys" to maxKeys.toString(),
        )
        if (prefix.isNotEmpty()) query["prefix"] = prefix
        if (delimiter != null) query["delimiter"] = delimiter
        continuationToken?.let { query["continuation-token"] = it }

        val resp = execute("GET", bucket, null, query)
        return resp.use { r ->
            check(r, bucket, prefix)
            parseListResult(newParser(r.body.byteStream()))
        }
    }

    suspend fun head(bucket: String, key: String): Entry? {
        val resp = execute("HEAD", bucket, key)
        resp.use { r ->
            if (r.code == 404) return null
            check(r, bucket, key)
            return Entry(
                key = key,
                size = r.header("Content-Length")?.toLongOrNull() ?: -1L,
                lastModified = r.header("Last-Modified")?.let { gm ->
                    runCatching { java.time.ZonedDateTime.parse(gm, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrDefault(-1L)
                } ?: -1L,
                etag = r.header("ETag")?.trim('"'),
                isPrefix = false,
            )
        }
    }

    /**
     * 打开 GET 响应流（顺序读 / 续读）。
     *
     * @param offset 起始偏移（>0 时发 `Range: bytes=<offset>-`）
     * @param ifMatch 条件续读：首读拿到的 ETag（`If-Match`）。命中失败时服务端回 412 ——
     *   说明对象在两代 GET 之间被改写，**绝不能再把新内容接在旧内容后面**
     * @param ifUnmodifiedSince 没有 ETag 时的退路：首读的 `Last-Modified`（`If-Unmodified-Since`）
     * @param preconditionFailedMessage 412 时给用户的文案（续读专用）
     */
    suspend fun openGet(
        bucket: String,
        key: String,
        offset: Long = 0L,
        ifMatch: String? = null,
        ifUnmodifiedSince: String? = null,
        preconditionFailedMessage: String? = null,
    ): Response {
        require(offset >= 0L)
        val headers = buildMap {
            if (offset > 0) put("Range", "bytes=$offset-")
            ifMatch?.let { put("If-Match", it) }
            ifUnmodifiedSince?.let { put("If-Unmodified-Since", it) }
        }
        val conditional = ifMatch != null || ifUnmodifiedSince != null
        val r = execute("GET", bucket, key, extraHeaders = headers)
        try {
            // 条件未命中：不是「读失败」，而是「对象换了」——按可执行的文案明确报错
            if (conditional && r.code == 412) {
                r.close()
                throw VfsException.ProtocolError(
                    preconditionFailedMessage ?: "对象已在服务端变化，请重新打开",
                )
            }
            check(r, bucket, key)
            if (offset > 0L) validateS3RangeResponse(r.code, r.header("Content-Range"), offset, Long.MAX_VALUE)
            return r
        } catch (e: Exception) {
            r.close()
            throw e
        }
    }

    suspend fun getBytes(bucket: String, key: String, offset: Long = 0L, length: Long): ByteArray {
        require(offset >= 0L && length >= 0L && length <= Int.MAX_VALUE.toLong()) { "Range bounds invalid" }
        if (length == 0L) return ByteArray(0)
        require(offset <= Long.MAX_VALUE - length + 1L) { "Range overflow" }
        val headers = when {
            offset > 0 && length > 0 -> mapOf("Range" to "bytes=$offset-${offset + length - 1}")
            offset > 0 -> mapOf("Range" to "bytes=$offset-")
            length > 0 -> mapOf("Range" to "bytes=0-${length - 1}")
            else -> emptyMap()
        }
        val r = execute("GET", bucket, key, extraHeaders = headers)
        return r.use { resp ->
            check(resp, bucket, key)
            validateS3RangeResponse(resp.code, resp.header("Content-Range"), offset, length)
            readS3Cancellable({ resp.close() }) { readBounded(resp.body.byteStream(), length) }
        }
    }

    suspend fun putBytes(bucket: String, key: String, bytes: ByteArray, contentType: String, createOnly: Boolean = false) {
        val body = bytes.toRequestBody(contentType.toMediaType())
        val r = execute(
            "PUT", bucket, key,
            extraHeaders = mapOf("Content-Type" to contentType) + if (createOnly) mapOf("If-None-Match" to "*") else emptyMap(),
            body = body,
            payloadHash = SigV4.sha256Hex(bytes),
        )
        r.use {
            if (createOnly && it.code == 412) throw VfsException.Conflict(s3Uri(bucket, key))
            check(it, bucket, key)
        }
    }

    suspend fun deleteObject(bucket: String, key: String) {
        val r = execute("DELETE", bucket, key)
        r.use { resp ->
            if (resp.code != 404) check(resp, bucket, key)
        }
    }

    suspend fun copyObject(bucket: String, fromKey: String, toKey: String) {
        val r = execute(
            "PUT", bucket, toKey,
            extraHeaders = mapOf("x-amz-copy-source" to "/$bucket/${SigV4.uriEncode(fromKey, encodeSlash = false)}"),
            body = ByteArray(0).toRequestBody(null),
        )
        r.use { resp ->
            check(resp, bucket, toKey)
            // 响应体读不到 / 根元素是 <Error> → 失败（调用方据此**不删源**）；
            // 只有拿到 <CopyObjectResult>（或 HEAD 复核通过）才算复制成功。
            val result = readResultBody(resp, "CopyObject", bucket, toKey)
            if (result.hasError) {
                throw VfsException.ProtocolError("CopyObject 失败：${s3Uri(bucket, toKey)}（服务端 ${result.detail}）")
            }
            if (result.root != "copyobjectresult") requireObjectExists(bucket, toKey, "CopyObject", result)
        }
    }

    /**
     * 批量删除（POST `?delete`，S3 原生每批最多 1000 个 key）。
     * 大目录删除从「每对象 1 个请求」压到「每 1000 个 1 个请求」。
     */
    suspend fun deleteObjects(bucket: String, keys: List<String>) {
        if (keys.isEmpty()) return
        require(keys.size <= 1000) { "DeleteObjects 单批最多 1000 个 key" }
        val xml = buildString {
            append("<Delete><Quiet>true</Quiet>")
            keys.forEach { k -> append("<Object><Key>").append(xmlEscape(k)).append("</Key></Object>") }
            append("</Delete>")
        }
        val bytes = xml.toByteArray(Charsets.UTF_8)
        // AWS 要求 DeleteObjects 带 Content-MD5（同时也是请求签名的一部分）
        val md5 = java.util.Base64.getEncoder()
            .encodeToString(java.security.MessageDigest.getInstance("MD5").digest(bytes))
        val r = execute(
            "POST", bucket, null,
            query = mapOf("delete" to null),
            extraHeaders = mapOf("Content-MD5" to md5),
            body = bytes.toRequestBody("application/xml".toMediaType()),
            payloadHash = SigV4.sha256Hex(bytes),
        )
        r.use { resp ->
            check(resp, bucket, null)
            // Quiet 模式下正常响应是空 <DeleteResult/>；出现 <Error> 即部分删除失败。
            // 响应体读取失败一律抛：删源的结果确认不了就不能报成功（旧实现折成空串 = 静默成功）。
            val result = readResultBody(resp, "DeleteObjects", bucket, null)
            if (result.hasError) {
                throw VfsException.ProtocolError("批量删除失败：服务端 ${result.detail}（${keys.size} 个 key）")
            }
            if (result.root != "deleteresult" && head(bucket, keys.first()) != null) {
                throw VfsException.ProtocolError(
                    "批量删除结果无法确认（${result.summary}），${s3Uri(bucket, keys.first())} 仍存在：按失败处理",
                )
            }
        }
    }

    // ---- Multipart

    suspend fun createMultipart(bucket: String, key: String, contentType: String): String {
        val r = execute(
            "POST", bucket, key,
            query = mapOf("uploads" to null),
            extraHeaders = mapOf("Content-Type" to contentType),
            body = ByteArray(0).toRequestBody(null),
        )
        return r.use { resp ->
            check(resp, bucket, key)
            val text = resp.body.string()
            Regex("<UploadId>([^<]+)</UploadId>").find(text)?.groupValues?.get(1)
                ?: throw VfsException.ProtocolError("无法解析 UploadId：${text.take(200)}")
        }
    }

    suspend fun uploadPart(bucket: String, key: String, uploadId: String, partNumber: Int, bytes: ByteArray): String {
        val r = execute(
            "PUT", bucket, key,
            query = mapOf("partNumber" to partNumber.toString(), "uploadId" to uploadId),
            body = bytes.toRequestBody("application/octet-stream".toMediaType()),
            payloadHash = SigV4.sha256Hex(bytes),
        )
        return r.use { resp ->
            check(resp, bucket, key)
            resp.header("ETag")?.trim('"') ?: throw VfsException.ProtocolError("分片上传缺少 ETag（part $partNumber）")
        }
    }

    suspend fun completeMultipart(bucket: String, key: String, uploadId: String, parts: List<Pair<Int, String>>) {
        val xml = buildString {
            append("<CompleteMultipartUpload>")
            parts.forEach { (n, etag) ->
                append("<Part><PartNumber>").append(n).append("</PartNumber><ETag>\"").append(etag).append("\"</ETag></Part>")
            }
            append("</CompleteMultipartUpload>")
        }
        val bytes = xml.toByteArray(Charsets.UTF_8)
        val body = bytes.toRequestBody("application/xml".toMediaType())
        val r = execute(
            "POST", bucket, key,
            query = mapOf("uploadId" to uploadId),
            body = body,
            payloadHash = SigV4.sha256Hex(bytes),
        )
        r.use { resp ->
            check(resp, bucket, key)
            // 合并分片同样可能「200 + <Error>」（AWS 明确允许这种响应）；空体 / 非预期根元素时
            // HEAD 复核目标对象，确认不了就按失败处理，不能把「读不到」当成功。
            val result = readResultBody(resp, "CompleteMultipartUpload", bucket, key)
            if (result.hasError) {
                throw VfsException.ProtocolError("合并分片失败：${s3Uri(bucket, key)}（服务端 ${result.detail}）")
            }
            if (result.root != "completemultipartuploadresult") {
                requireObjectExists(bucket, key, "CompleteMultipartUpload", result)
            }
        }
    }

    suspend fun abortMultipart(bucket: String, key: String, uploadId: String) {
        runCatching {
            val r = execute("DELETE", bucket, key, query = mapOf("uploadId" to uploadId))
            r.use { check(it, bucket, key) }
        }.onFailure { e ->
            // 静默失败会让远端残留分片一直计费，且用户完全不知道有东西没清掉。
            // 只记 bucket / key / uploadId（不含任何凭据），便于按 uploadId 手动清理。
            Logx.w("S3Client", "abortMultipart 失败 s3://$bucket/$key uploadId=$uploadId：${e.message}", e)
        }
    }

    fun close() {
        runCatching { http.dispatcher.cancelAll() }
        runCatching { http.dispatcher.executorService.shutdown() }
        runCatching { http.connectionPool.evictAll() }
    }

    private fun newParser(input: java.io.InputStream) = parserFactory().apply {
        setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        setInput(input, null)
    }

    /** DeleteObjects 请求体的 XML 转义（key 可能含 & < > " '）。 */
    private fun xmlEscape(value: String): String = buildString(value.length) {
        for (c in value) when (c) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&apos;")
            else -> append(c)
        }
    }

    companion object {
        /**
         * XmlPullParser 工厂：生产环境用 Android 内置实现（`Xml.newPullParser()`）；
         * 单测环境它是桩、返回 null（解析层历史上因此没有测试），解析测试替换为同源的 kxml2。
         */
        internal var parserFactory: () -> XmlPullParser = { Xml.newPullParser() }

        fun mediaTypeOf(contentType: String): MediaType? = runCatching { contentType.toMediaType() }.getOrNull()

        /**
         * 由「真实发送的编码路径」反推签名用的**未编码**路径（[SigV4] 会重新逐段编码）。
         *
         * 每段必须先把手写的 `+` 换成 `%2B` 再解码：`URLDecoder` 是表单（`x-www-form-urlencoded`）
         * 语义，默认把 `'+'` 当成空格 —— 含 `+` 的对象 key（`a+b.txt`）会被解成 `a b.txt`，
         * 于是 canonical URI 与真实请求不同，服务器回 `SignatureDoesNotMatch`。
         * 同样的写法在 WebDAV 侧已有先例（`DavXml.normalizeHref`）。
         */
        internal fun signingPathOf(encodedPath: String): String =
            "/" + encodedPath.trimStart('/').split('/')
                .joinToString("/") { java.net.URLDecoder.decode(it.replace("+", "%2B"), "UTF-8") }

        /** 自定义下载域名优先：播放/下载走它（不签名） */
        fun downloadUrl(cfg: S3Config, bucket: String, key: String): String {
            val domain = cfg.downloadDomain ?: return ""
            val base = if (domain.startsWith("http")) domain else "https://$domain"
            return base.trimEnd('/') + "/" + bucket + "/" + key.split('/').joinToString("/") { SigV4.uriEncode(it) }
        }
    }
}

/**
 * ListObjectsV2 响应解析（第 6 批 🔴1 重写；`internal` 供单测用 kxml2 直接驱动）。
 *
 * 旧实现把「回显的请求 prefix」和「上一条 Contents 的 Key」残留在同一个变量里，
 * 导致列子目录时第一个 `<CommonPrefixes>` 被顶替（丢子目录 / 凭空多出同名假目录），
 * 且对缩进响应的空白文本零防护（会污染 key / size 并覆盖 IsTruncated）。
 *
 * 现为「父元素感知」状态机：值只在对应元素的 END_TAG 时从完整文本提交，
 * 回显 prefix 不进入任何条目，元素间的空白文本天然被忽略。
 */
internal fun parseListResult(parser: XmlPullParser): S3Client.ListResult {
    val entries = ArrayList<S3Client.Entry>()
    var nextToken: String? = null
    var truncated = false

    val stack = ArrayList<String>(8)
    var captured = StringBuilder()
    var capturing = false

    var key = ""
    var size = 0L
    var modified = -1L
    var etag: String? = null
    var commonPrefix: String? = null

    var event = parser.eventType
    while (event != XmlPullParser.END_DOCUMENT) {
        when (event) {
            XmlPullParser.START_TAG -> {
                val name = parser.name.lowercase()
                val parent = stack.lastOrNull()
                stack.add(name)
                captured = StringBuilder()
                capturing = when (parent) {
                    "contents" -> name == "key" || name == "size" || name == "lastmodified" || name == "etag"
                    "commonprefixes" -> name == "prefix"
                    "listbucketresult" -> name == "istruncated" || name == "nextcontinuationtoken"
                    else -> false
                }
                if (name == "contents" && parent == "listbucketresult") {
                    key = ""; size = 0L; modified = -1L; etag = null
                } else if (name == "commonprefixes" && parent == "listbucketresult") {
                    commonPrefix = null
                }
            }

            XmlPullParser.TEXT -> if (capturing) captured.append(parser.text)

            XmlPullParser.END_TAG -> {
                val name = parser.name.lowercase()
                if (stack.isNotEmpty() && stack.last() == name) stack.removeAt(stack.size - 1)
                val parent = stack.lastOrNull()
                if (capturing) {
                    val text = captured.toString()
                    when {
                        name == "key" && parent == "contents" -> key = text
                        name == "size" && parent == "contents" -> size = text.trim().toLongOrNull() ?: 0L
                        name == "lastmodified" && parent == "contents" ->
                            modified = runCatching { Instant.parse(text.trim()).toEpochMilli() }.getOrDefault(-1L)
                        name == "etag" && parent == "contents" -> etag = text.trim().trim('"')
                        name == "prefix" && parent == "commonprefixes" -> commonPrefix = text
                        name == "nextcontinuationtoken" && parent == "listbucketresult" -> nextToken = text.trim()
                        name == "istruncated" && parent == "listbucketresult" ->
                            truncated = text.trim().equals("true", ignoreCase = true)
                    }
                    capturing = false
                }
                when {
                    name == "contents" && parent == "listbucketresult" ->
                        if (key.isNotEmpty()) entries.add(S3Client.Entry(key, size, modified, etag, isPrefix = false))
                    name == "commonprefixes" && parent == "listbucketresult" -> {
                        commonPrefix?.takeIf { it.isNotEmpty() }
                            ?.let { entries.add(S3Client.Entry(it, -1, -1, null, isPrefix = true)) }
                        commonPrefix = null
                    }
                }
            }
        }
        event = parser.next()
    }
    return S3Client.ListResult(entries, nextToken, truncated)
}
