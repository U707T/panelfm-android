package com.u707t.panelfm.core.transfer

import com.u707t.panelfm.core.model.*
import com.u707t.panelfm.core.vfs.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class AuditRecoveryTest {
    @Test fun cancellingAndWorkerCompletionCannotLeaveCancellingState() = runBlocking {
        repeat(100) {
            val src = FakeVfs().file("/a", 10)
            val dst = FakeVfs().dir("/dest")
            val gate = CompletableDeferred<Unit>()
            src.readGate = gate
            val job = task(TransferRequest(listOf(uri("src", "/a")), uri("dst", "/dest"),
                TransferOp.COPY, ConflictPolicy.OVERWRITE), src, dst)
            val worker = launch(Dispatchers.Default) { job.run() }
            withTimeout(3000) { while (src.readsStarted.get() == 0) yield() }
            job.cancel()
            gate.complete(Unit)
            withTimeout(3000) { worker.join() }
            assertEquals(TaskState.Cancelled, job.state.value)
        }
    }
    private fun uri(authority: String, path: String) = VfsUri.of("fake", authority, path)
    private fun task(request: TransferRequest, src: VirtualFileSystem, dst: VirtualFileSystem, store: ResumeStore = InMemoryResumeStore()): TransferTask {
        val locator = FakeLocator(mapOf("src" to src, "dst" to dst))
        return TransferTask(request, FileOperationPlanner(locator), locator, store)
    }

    @Test fun keepBothDirectoryRetainsDestinationAcrossPause() = runBlocking {
        val src = FakeVfs().dir("/folder").file("/folder/a", 10).file("/folder/b", 20)
        val dst = FakeVfs().dir("/dest").dir("/dest/folder")
        val job = task(TransferRequest(listOf(uri("src", "/folder")), uri("dst", "/dest"),
            TransferOp.COPY, ConflictPolicy.KEEP_BOTH, VerifyMode.SIZE), src, dst)
        dst.afterCommit = { dst.afterCommit = null; job.pause() }
        job.run()
        assertEquals(TaskState.Paused, job.state.value)
        job.resume()
        job.run()
        assertEquals(0, (job.state.value as TaskState.Done).failed)
        assertTrue(dst.nodes.containsKey("/dest/folder (1)/a"))
        assertTrue(dst.nodes.containsKey("/dest/folder (1)/b"))
        assertFalse(dst.nodes.containsKey("/dest/folder (2)"))
    }

    @Test fun differentSourcesNeverResumeEachOthersPartialFile() = runBlocking {
        val src = FakeVfs().dir("/A").dir("/B").file("/A/same", 700_000).file("/B/same", 700_000)
        src.nodes.getValue("/B/same").content.apply { reset(); write(ByteArray(700_000) { 99 }) }
        val stable = object : VirtualFileSystem by src {
            override suspend fun stat(uri: VfsUri) = src.stat(uri).copy(lastModified = 1234L)
        }
        val dst = FakeVfs().dir("/dest")
        val store = InMemoryResumeStore()
        fun request(path: String) = TransferRequest(listOf(uri("src", path)), uri("dst", "/dest"),
            TransferOp.COPY, ConflictPolicy.OVERWRITE, VerifyMode.SIZE)
        suspend fun interrupt(path: String) {
            val job = task(request(path), stable, dst, store)
            var reads = 0
            src.onRead = { if (++reads == 2) job.pause() }
            job.run()
            assertEquals(TaskState.Paused, job.state.value)
            src.onRead = null
        }
        interrupt("/A/same")
        interrupt("/B/same")
        val records = store.list()
        assertEquals(2, records.size)
        assertEquals(2, records.map { it.tempUri }.toSet().size)
        val resumed = task(request("/A/same"), stable, dst, store)
        resumed.run()
        assertEquals(0, (resumed.state.value as TaskState.Done).failed)
        assertArrayEquals(src.nodes.getValue("/A/same").content.toByteArray(), dst.nodes.getValue("/dest/same").content.toByteArray())
    }

    @Test fun unknownSizeUsesActualTransferredLength() = runBlocking {
        val src = FakeVfs().file("/a", 37)
        val unknown = object : VirtualFileSystem by src {
            override suspend fun stat(uri: VfsUri) = src.stat(uri).copy(size = -1)
        }
        val dst = FakeVfs().dir("/dest")
        val job = task(TransferRequest(listOf(uri("src", "/a")), uri("dst", "/dest"),
            TransferOp.COPY, ConflictPolicy.OVERWRITE, VerifyMode.SIZE), unknown, dst)
        job.run()
        assertEquals(0, (job.state.value as TaskState.Done).failed)
        assertEquals(37L, dst.nodes.getValue("/dest/a").size)
    }

    @Test fun retryKeepsNestedAndRenamedDestination() = runBlocking {
        val src = FakeVfs().file("/a", 19)
        val dst = FakeVfs().dir("/dest")
        val source = uri("src", "/a")
        val target = uri("dst", "/dest/folder (1)/sub/a (1)")
        val job = task(TransferRequest(listOf(source), uri("dst", "/dest"), TransferOp.COPY,
            ConflictPolicy.OVERWRITE, destinations = mapOf(source to target)), src, dst)
        job.run()
        assertEquals(0, (job.state.value as TaskState.Done).failed)
        assertEquals(19L, dst.nodes.getValue(target.path).size)
        assertFalse(dst.nodes.containsKey("/dest/a"))
    }

    @Test fun networkGateFollowsArchiveHost() {
        val local = VfsUri.of("local", "emulated", "/a.zip")
        val remote = VfsUri.of("dav", "nas", "/a.zip", "c=2")
        fun req(source: VfsUri) = TransferRequest(listOf(source), local.parent!!, TransferOp.COPY)
        assertFalse(requiresNetwork(req(local)))
        assertFalse(requiresNetwork(req(VfsUri.archive(local, "x"))))
        assertTrue(requiresNetwork(req(VfsUri.archive(remote, "x"))))
    }
}
