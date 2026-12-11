package com.u707t.panelfm.core.vfs.webdav

import com.u707t.panelfm.core.common.AppDirs
import com.u707t.panelfm.core.common.PanelDispatchers
import com.u707t.panelfm.core.vfs.VfsEnv
import com.u707t.panelfm.core.vfs.VfsUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Test
import java.io.InputStream
import java.nio.file.Files

class DavProtocolRegressionTest {
    @Test fun touchUsesExclusiveConditionAndReportsConflict() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(412))
            val vfs = WebDavVfs(config(server.port), environment())
            try {
                val error = runCatching { vfs.touch(VfsUri.of("dav", "host", "/existing")) }.exceptionOrNull()
                assertTrue(error is com.u707t.panelfm.core.vfs.VfsException.Conflict)
                assertEquals("*", server.takeRequest().getHeader("If-None-Match"))
                assertEquals(1, server.requestCount)
            } finally { vfs.close() }
        }
    }
    private fun config(port: Int) = DavConfig("127.0.0.1", port, false, "/", "", null, "test", false, 1_000)
    private fun environment() = VfsEnv(
        AppDirs(Files.createTempDirectory("davfiles").toString(), Files.createTempDirectory("davcache").toString()),
        PanelDispatchers(Dispatchers.IO, Dispatchers.IO, Dispatchers.Default, Dispatchers.Default),
    )

    @Test fun probeUsesUniqueConditionalPathAndDeletesOnlyItsOwnCreatedResource() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val vfs = WebDavVfs(config(server.port), environment())
            try {
                server.enqueue(MockResponse().setResponseCode(201).setHeader("ETag", "\"probe-v1\"")) // conditional probe PUT
                server.enqueue(MockResponse().setResponseCode(204)) // delete only this probe
                vfs.openWrite(VfsUri.of("dav", "127.0.0.1:${server.port}", "/dir/file.bin"), size = 1L)
                    .abort()
                val put = server.takeRequest()
                val delete = server.takeRequest()
                assertEquals("PUT", put.method)
                assertEquals("*", put.getHeader("If-None-Match"))
                assertTrue(put.path!!.matches(Regex("/dir/\\.panelfm-probe-[0-9a-f]{32}\\.tmp\\.panelfm\\.part")))
                assertEquals("DELETE", delete.method)
                assertEquals(put.path, delete.path)
                assertEquals("\"probe-v1\"", delete.getHeader("If-Match"))
            } finally { vfs.close() }
        }
    }

    @Test fun writeSurfacesRealUploadFailureInsteadOfPipeClosed() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setResponseCode(201).setHeader("ETag", "\"probe-v1\"")) // 临时名探测 PUT
            server.enqueue(MockResponse().setResponseCode(204))                                    // 探测件清理 DELETE
            // 真正上传的 PUT：服务器在请求体中途断开 → PUT 协程带着真实 IOException 失败，
            // OkHttp 随即关掉请求体管道，write() 下一次才会看到「Pipe closed」。
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_DURING_REQUEST_BODY))
            val vfs = WebDavVfs(config(server.port), environment())
            val writer = vfs.openWrite(
                VfsUri.of("dav", "127.0.0.1:${server.port}", "/dir/up.bin"),
                size = 8L * 1024 * 1024,
            )
            try {
                val chunk = ByteArray(256 * 1024)
                var failure: Throwable? = null
                for (i in 0 until 128) {
                    val error = runCatching { writer.write(chunk, 0, chunk.size) }.exceptionOrNull()
                    if (error != null) { failure = error; break }
                }
                assertNotNull("PUT 断链后 write 必须失败，而不是一直写进黑洞", failure)
                assertTrue("失败应是 VfsException：${failure?.javaClass?.name}", failure is com.u707t.panelfm.core.vfs.VfsException)
                // 回归点：真实原因（断网 / 连接被重置）不能被「Pipe closed」覆盖掉
                assertFalse(
                    "错误文案不能只说 Pipe closed：${failure?.message}",
                    failure?.message.orEmpty().contains("Pipe closed"),
                )
                assertNotNull("必须保留真实原因（cause）", failure?.cause)
                assertFalse(
                    "cause 也不能是管道错误：${failure?.cause?.message}",
                    failure?.cause?.message.orEmpty().contains("Pipe closed"),
                )
            } finally {
                runCatching { writer.abort() }
                vfs.close()
            }
        }
    }

    @Test fun probePreconditionFailuresRetryWithoutDeletingCollidingResource() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val vfs = WebDavVfs(config(server.port), environment())
            try {
                repeat(3) { server.enqueue(MockResponse().setResponseCode(412)) }
                val failure = runCatching {
                    vfs.openWrite(VfsUri.of("dav", "127.0.0.1:${server.port}", "/dir/file.bin"), size = 1L)
                }.exceptionOrNull()
                assertTrue(failure is com.u707t.panelfm.core.vfs.VfsException.ProtocolError)
                val requests = List(3) { server.takeRequest() }
                assertTrue(requests.all { it.method == "PUT" && it.getHeader("If-None-Match") == "*" })
                assertEquals(3, requests.map { it.path }.toSet().size)
                assertTrue(requests.none { it.method == "DELETE" })
            } finally { vfs.close() }
        }
    }

    @Test fun rangeMetadataValidatesStartLengthAndStatus() {
        validateDavRangeResponse(206, "bytes 10-13/20", 10, 4)
        validateDavRangeResponse(206, "bytes 10-11/12", 10, 4)
        validateDavRangeResponse(200, null, 0, 4)
        for (case in listOf(Triple(200, null, 10L), Triple(206, "bytes 0-3/20", 10L), Triple(206, "bytes 10-14/20", 10L), Triple(206, null, 10L))) {
            assertTrue(runCatching { validateDavRangeResponse(case.first, case.second, case.third, 4) }.isFailure)
        }
    }

    @Test fun boundedStreamReadsOnlyRequestedWindowAndShortEof() {
        var reads = 0
        val endless = object : InputStream() { override fun read(): Int { reads++; return 42 } }
        assertEquals(17, readDavBounded(endless, 17).size)
        assertEquals(17, reads)
        assertArrayEquals(byteArrayOf(1, 2), readDavBounded(byteArrayOf(1, 2).inputStream(), 10))
        assertTrue(runCatching { readDavBounded(object : InputStream() {
            override fun read() = 0
            override fun read(b: ByteArray, off: Int, len: Int) = 0
        }, 10) }.isFailure)
    }

    @Test fun ignoredRangeCannotReturnUnboundedBodyOrWrongOffset() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val vfs = WebDavVfs(config(server.port), environment())
            val reader = vfs.openRead(VfsUri.of("dav", "127.0.0.1:${server.port}", "/file"))
            try {
                server.enqueue(MockResponse().setBody("0123456789"))
                assertEquals("0123", reader.readFullyAt(0, 4).decodeToString())
                server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 4-5/6").setBody("45"))
                assertEquals("45", reader.readFullyAt(4, 4).decodeToString())
                server.enqueue(MockResponse().setBody("0123456789"))
                assertTrue(runCatching { reader.readFullyAt(4, 4) }.isFailure)
            } finally { reader.close(); vfs.close() }
        }
    }

    @Test fun idleTimeoutsAreFiniteButCallDurationUnlimited() {
        val http = DavHttp.client(config(1))
        assertTrue(http.readTimeoutMillis > 0)
        assertTrue(http.writeTimeoutMillis > 0)
        assertEquals(0, http.callTimeoutMillis)
    }

    @Test fun cancellationClosesHeaderWaitCall() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val http = DavHttp.client(config(1))
            val call = http.newCall(Request.Builder().url(server.url("/stall")).build())
            assertNull(withTimeoutOrNull(300) { call.awaitDavResponse().use { it.code } })
            assertTrue(call.isCanceled())
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
    }
    @Test fun cancellingBodyReadClosesResponseBeforeIdleTimeout() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setBody("0123456789").setBodyDelay(5, java.util.concurrent.TimeUnit.SECONDS))
            val vfs = WebDavVfs(config(server.port), environment())
            val reader = vfs.openRead(VfsUri.of("dav", "127.0.0.1:${server.port}", "/file"))
            try {
                assertNull(withTimeoutOrNull(300) { reader.readFullyAt(0, 4) })
            } finally { reader.close(); vfs.close() }
        }
    }
}
