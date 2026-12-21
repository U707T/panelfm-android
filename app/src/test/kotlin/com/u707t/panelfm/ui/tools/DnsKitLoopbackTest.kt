package com.u707t.panelfm.ui.tools

import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * DnsKit 的 UDP 传输层（回环假 DNS 服务端，`DatagramSocket(0)` 取空闲端口，不碰真实 DNS）。
 *
 * 锁住「应答到底该不该采信」的两条判据：
 *  - [DnsKit.query] 会 `connect(服务器, 端口)`，异源端口的 UDP 不会被当成应答；
 *  - 应答 id 与请求 id 不一致必须抛 [DnsKit.DnsException] 且带「应答 ID 不匹配」文案。
 *
 * 只依赖 JDK 的回环 UDP，不需要 Android SDK / 网络访问；`port` 参数就是为这条路径加的。
 */
class DnsKitLoopbackTest {

    private val loop: InetAddress = InetAddress.getByName("127.0.0.1")

    /** 一次收到的请求（字节 + 回信目标） */
    private class Received(val bytes: ByteArray, val address: InetAddress, val port: Int)

    private fun receive(socket: DatagramSocket): Received {
        val buf = ByteArray(4096)
        val packet = DatagramPacket(buf, buf.size)
        socket.receive(packet)
        return Received(buf.copyOfRange(packet.offset, packet.offset + packet.length), packet.address, packet.port)
    }

    private fun idOf(request: ByteArray): Int =
        ((request[0].toInt() and 0xFF) shl 8) or (request[1].toInt() and 0xFF)

    /** 造应答：原样回显 question，附一条 A 记录 [ip]；[id] 可故意写错。 */
    private fun reply(request: ByteArray, id: Int, ip: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        fun u16(v: Int) {
            out.write((v ushr 8) and 0xFF)
            out.write(v and 0xFF)
        }
        u16(id)
        u16(0x8180) // QR=1 / RD=1 / RA=1 / RCODE=0
        u16(1) // QDCOUNT
        u16(1) // ANCOUNT
        u16(0)
        u16(0)
        out.write(request.copyOfRange(12, request.size))
        // 名字用压缩指针指回 question（偏移 12）
        out.write(
            byteArrayOf(
                0xC0.toByte(), 0x0C, 0x00, 0x01, 0x00, 0x01,
                0x00, 0x00, 0x00, 0x3C, 0x00, 0x04,
            ),
        )
        out.write(ip)
        return out.toByteArray()
    }

    @Test(timeout = 10_000)
    fun `id 一致的应答被解析成 A 记录`() {
        DatagramSocket(0, loop).use { server ->
            val port = server.localPort
            val worker = thread(isDaemon = true) {
                val request = receive(server)
                val bytes = reply(request.bytes, idOf(request.bytes), byteArrayOf(1, 2, 3, 4))
                server.send(DatagramPacket(bytes, bytes.size, request.address, request.port))
            }
            val reply = DnsKit.query("127.0.0.1", "example.com", DnsKit.RType.A, timeoutMs = 3000, port = port)
            worker.join(3000)

            assertTrue(reply.ok)
            assertEquals(1, reply.answers.size)
            assertEquals("A", reply.answers[0].type)
            assertEquals("1.2.3.4", reply.answers[0].value)
        }
    }

    @Test(timeout = 10_000)
    fun `id 不一致的应答必须抛 DnsException`() {
        DatagramSocket(0, loop).use { server ->
            val port = server.localPort
            val worker = thread(isDaemon = true) {
                val request = receive(server)
                // 正确 id +1：旧实现不比对 id，会把这条串台报文当答案
                val bytes = reply(request.bytes, (idOf(request.bytes) + 1) and 0xFFFF, byteArrayOf(1, 2, 3, 4))
                server.send(DatagramPacket(bytes, bytes.size, request.address, request.port))
            }
            try {
                DnsKit.query("127.0.0.1", "example.com", DnsKit.RType.A, timeoutMs = 3000, port = port)
                fail("id 不匹配的应答不能被采信")
            } catch (e: DnsKit.DnsException) {
                assertTrue(e.message.orEmpty(), e.message.orEmpty().contains("应答 ID 不匹配"))
            }
            worker.join(3000)
        }
    }

    @Test(timeout = 10_000)
    fun `异源端口的应答被 connect 丢弃`() {
        DatagramSocket(0, loop).use { server ->
            DatagramSocket(0, loop).use { attacker ->
                val port = server.localPort
                val worker = thread(isDaemon = true) {
                    val request = receive(server)
                    // 先让「另一个端口」发一份 id 正确、内容却是 9.9.9.9 的应答：
                    // 没有 connect 时它会被内核排到同一个 socket 的收包队列里，成为「答案」
                    val bogus = reply(request.bytes, idOf(request.bytes), byteArrayOf(9, 9, 9, 9))
                    attacker.send(DatagramPacket(bogus, bogus.size, request.address, request.port))
                    Thread.sleep(BOGUS_LEAD_MS)
                    val real = reply(request.bytes, idOf(request.bytes), byteArrayOf(1, 2, 3, 4))
                    server.send(DatagramPacket(real, real.size, request.address, request.port))
                }
                val reply = DnsKit.query("127.0.0.1", "example.com", DnsKit.RType.A, timeoutMs = 3000, port = port)
                worker.join(3000)

                // 拿到的必须是真服务端（1.2.3.4）而不是异源端口的 9.9.9.9
                assertEquals(1, reply.answers.size)
                assertEquals("1.2.3.4", reply.answers[0].value)
            }
        }
    }

    private companion object {
        /** 让异源报文先于真应答到达（回环上 100ms 足够；丢不了的是「被 connect 丢弃」本身） */
        const val BOGUS_LEAD_MS = 100L
    }
}
