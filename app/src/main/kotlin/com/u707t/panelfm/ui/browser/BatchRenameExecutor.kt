package com.u707t.panelfm.ui.browser

import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.core.vfs.VirtualFileSystem
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Rollback must not overwrite a name already occupied by an earlier successful rename. */
internal suspend fun restoreParkedName(vfs: VirtualFileSystem, temp: VfsUri, original: VfsUri): Boolean =
    withContext(NonCancellable) {
        try {
            try {
                vfs.stat(original)
                return@withContext false
            } catch (_: VfsException.NotFound) { }
            vfs.rename(temp, original)
        } catch (_: Exception) { false }
    }
