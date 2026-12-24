package com.u707t.panelfm.core.vfs.s3

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import java.net.URLDecoder

/**
 * 极简内存 S3（只实现测试用到的动词：HEAD / ListObjectsV2 / CopyObject / DeleteObjects / DELETE）。
 *
 * 抽成共享测试设施是为了让「改名回滚」「批量进度」「自身子树」等用例复用同一份假服务端，
 * 避免各测试各写一份、行为逐渐不一致。
 *
 * 注意：使用它的测试必须把 `S3Client.parserFactory` 换成 kxml2（单测环境 `android.util.Xml` 是桩）。
 */
internal class S3FakeServer : Dispatcher() {

    val objects = linkedMapOf<String, ByteArray>()
    val copyTargets = mutableListOf<String>()
    val deletedKeys = mutableListOf<String>()

    /** 目标 key 命中即回 500（模拟限流 / 5xx）。 */
    var failCopyTarget: String? = null

    /** DeleteObjects 里出现这些 key 就回 500（模拟回滚 / 删源失败）。 */
    var failDeleteKeys: Set<String> = emptySet()

    /** 所有批量删除都回 500（模拟回滚整体失败）。 */
    var failDeleteAll = false

    /** 单页最多返回多少个对象（模拟多页：`IsTruncated=true` + `NextContinuationToken`）。 */
    var pageSize: Int = 1000

    /** 目标 key 命中：服务端**已完成复制**，但 200 响应体只写一半就断链（模拟响应体读取中断）。 */
    var truncatedCopyBodyFor: String? = null

    /** 目标 key 命中：状态码 200，但响应体是 `<Error>`（S3 复制失败的另一种表现）。 */
    var errorBodyCopyFor: String? = null

    /** 目标 key 命中：状态码 200 + **空**响应体（一些兼容实现不返回 `<CopyObjectResult>`）。 */
    var emptyCopyBodyFor: String? = null

    /** 所有批量删除都回 200，但响应体只写一半就断链（模拟删源结果读不到）。 */
    var truncatedDeleteBody = false

    /** CopyObject 落盘后的钩子（模拟「复制期间另一个客户端往源前缀写入新对象」）。 */
    var onCopy: (targetKey: String) -> Unit = {}

    fun seed(vararg keys: String) {
        keys.forEach { objects[it] = ByteArray(1) }
    }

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

            request.method == "GET" && key.isEmpty() -> listResponse(bucket, param("prefix") ?: "", param("continuation-token"))

            request.method == "PUT" && request.getHeader("x-amz-copy-source") != null -> {
                copyTargets += key
                if (key == failCopyTarget) {
                    MockResponse().setResponseCode(500).setBody("<Error><Code>InternalError</Code></Error>")
                } else if (key == errorBodyCopyFor) {
                    MockResponse().setResponseCode(200)
                        .setBody("<Error><Code>InternalError</Code><Message>copy failed</Message></Error>")
                } else if (key == truncatedCopyBodyFor) {
                    // 服务端其实写成功了，但响应体在传输中断开：客户端读 body 会抛 IOException。
                    val source = copySourceOf(request)
                    objects[key] = objects[source] ?: ByteArray(0)
                    MockResponse().setResponseCode(200)
                        .setBody("<CopyObjectResult><ETag>\"e\"</ETag></CopyObjectResult>")
                        .setHeader("Content-Length", "4096")
                        .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
                } else if (key == emptyCopyBodyFor) {
                    val source = copySourceOf(request)
                    objects[key] = objects[source] ?: ByteArray(0)
                    MockResponse().setResponseCode(200).setBody("")
                } else {
                    val source = copySourceOf(request)
                    objects[key] = objects[source] ?: ByteArray(0)
                    onCopy(key)
                    MockResponse().setBody("<CopyObjectResult><ETag>\"e\"</ETag></CopyObjectResult>")
                }
            }

            request.method == "POST" && query.contains("delete") -> {
                val body = request.body.readUtf8()
                val keys = Regex("<Key>(.*?)</Key>").findAll(body).map { it.groupValues[1] }.toList()
                if (failDeleteAll || keys.any { it in failDeleteKeys }) {
                    MockResponse().setResponseCode(500).setBody("<Error><Code>InternalError</Code></Error>")
                } else if (truncatedDeleteBody) {
                    keys.forEach { deleted ->
                        objects.remove(deleted)
                        deletedKeys += deleted
                    }
                    MockResponse().setResponseCode(200)
                        .setBody("<DeleteResult></DeleteResult>")
                        .setHeader("Content-Length", "4096")
                        .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
                } else {
                    keys.forEach { deleted ->
                        objects.remove(deleted)
                        deletedKeys += deleted
                    }
                    MockResponse().setBody("<DeleteResult></DeleteResult>")
                }
            }

            request.method == "DELETE" -> {
                objects.remove(key)
                deletedKeys += key
                MockResponse().setResponseCode(204)
            }

            else -> MockResponse().setResponseCode(404)
        }
    }

    private fun copySourceOf(request: RecordedRequest): String = URLDecoder.decode(
        request.getHeader("x-amz-copy-source")!!.trimStart('/').substringAfter('/', ""),
        "UTF-8",
    )

    private fun listResponse(bucket: String, prefix: String, token: String?): MockResponse {
        val all = objects.keys.filter { it.startsWith(prefix) }.sorted()
        val start = token?.toIntOrNull() ?: 0
        val page = all.drop(start).take(pageSize)
        val next = start + page.size
        val truncated = next < all.size
        val contents = page.joinToString("") { k ->
            "<Contents><Key>$k</Key><LastModified>2026-10-01T10:00:00.000Z</LastModified>" +
                "<ETag>\"e\"</ETag><Size>${objects.getValue(k).size}</Size></Contents>"
        }
        return MockResponse().setBody(
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" +
                "<ListBucketResult xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">" +
                "<Name>$bucket</Name><Prefix>$prefix</Prefix><KeyCount>${page.size}</KeyCount>" +
                "<MaxKeys>$pageSize</MaxKeys><IsTruncated>$truncated</IsTruncated>" +
                (if (truncated) "<NextContinuationToken>$next</NextContinuationToken>" else "") +
                contents + "</ListBucketResult>",
        )
    }
}
