package com.u707t.panelfm.ui.browser

import com.u707t.panelfm.core.common.*
import com.u707t.panelfm.core.vfs.*
import com.u707t.panelfm.core.vfs.local.LocalVfs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.io.File

class BatchRenameExecutorTest {
    @Test fun rollbackNeverOverwritesAnEarlierPublishedName() = runBlocking {
        val root = Files.createTempDirectory("rename-rollback").toFile()
        try {
            val original = File(root, "b").apply { writeText("already renamed A") }
            val parked = File(root, ".temp").apply { writeText("B") }
            val local = LocalVfs(VfsEnv(AppDirs(root.path, root.path),
                PanelDispatchers(Dispatchers.IO, Dispatchers.IO, Dispatchers.Default, Dispatchers.Unconfined)))
            val source = VfsUri.of("local", "root", parked.absolutePath)
            val target = VfsUri.of("local", "root", original.absolutePath)
            assertFalse(restoreParkedName(local, source, target))
            assertEquals("already renamed A", original.readText())
            assertEquals("B", parked.readText())
            original.delete()
            assertTrue(restoreParkedName(local, source, target))
            assertEquals("B", original.readText())
        } finally { root.deleteRecursively() }
    }
}
