package com.u707t.panelfm.core.vfs.ftp

import com.u707t.panelfm.core.common.*
import com.u707t.panelfm.core.vfs.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPFile
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream

class FtpTransferIsolationTest {
    private class Client : FTPClient() {
        var connected = false
        var stores = 0
        override fun connect(hostname: String, port: Int) { connected = true }
        override fun isConnected() = connected
        override fun getReplyCode() = 226
        override fun login(username: String, password: String) = true
        override fun setFileType(fileType: Int) = true
        override fun disconnect() { connected = false }
        override fun logout() = true
        override fun mlistFile(path: String) = FTPFile().apply { size = 3 }
        override fun mlistDir(path: String) = arrayOf(FTPFile().apply { name = "existing"; type = FTPFile.FILE_TYPE })
        override fun retrieveFileStream(path: String) = ByteArrayInputStream(byteArrayOf(1, 2, 3))
        override fun storeFileStream(path: String): java.io.OutputStream { stores++; return ByteArrayOutputStream() }
        override fun storeFile(path: String, input: InputStream): Boolean { stores++; return true }
        override fun completePendingCommand() = true
        override fun rename(from: String, to: String) = true
    }

    @Test(timeout = 5000) fun sourceReaderDoesNotHoldDestinationControlLock() = runBlocking {
        val clients = mutableListOf<Client>()
        val env = VfsEnv(AppDirs(".", "."), PanelDispatchers(Dispatchers.IO, Dispatchers.IO, Dispatchers.Default, Dispatchers.Default))
        val cfg = FtpConfig("test", 21, "test", null, "/", false, false, true, false, "UTF-8")
        val vfs = FtpVfs(cfg, env, clientFactory = { Client().also { clients += it } })
        try {
            vfs.connect()
            val reader = vfs.openRead(VfsUri.of("ftp", "test", "/source"))
            try {
                val bytes = ByteArray(3)
                assertEquals(3, reader.read(bytes))
                val writer = vfs.openWrite(VfsUri.of("ftp", "test", "/destination"), 3)
                writer.write(bytes, 0, bytes.size)
                writer.commit()
                assertEquals(2, clients.size)
                assertEquals(1, clients.first().stores)
                assertEquals(0, clients.last().stores)
            } finally { reader.close() }
            assertTrue(runCatching { vfs.touch(VfsUri.of("ftp", "test", "/existing")) }.exceptionOrNull() is VfsException.Conflict)
            assertEquals(1, clients.first().stores)
        } finally { vfs.close() }
    }
}
