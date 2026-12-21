package com.u707t.panelfm.core.vfs.local

import android.content.Context
import android.os.Build
import com.u707t.panelfm.core.common.AppDirs
import com.u707t.panelfm.core.vfs.VfsUri
import java.io.File

/** 本机可浏览的卷（authority 标识 → 真实绝对路径）。 */
data class LocalVolume(val authority: String, val label: String, val path: String)

object LocalVolumes {

    const val AUTHORITY_ROOT = "root"
    const val AUTHORITY_EMULATED = "emulated"
    const val AUTHORITY_APP = "app"

    /**
     * 「接收文件」卷：`cacheDir/incoming`。
     *
     * 只把接收目录暴露给用户，不把 `cache/thumbs`、`cache/logs`、`cache/tmp` 一并摊开。
     * 它会出现在主页「本地」列表与侧栏。
     */
    const val AUTHORITY_INCOMING = "incoming"

    /**
     * 拒绝写入「接收文件」卷时的统一文案（2026-12-22 审计复核 🟡1）。
     *
     * 这一卷是 **cache**：`IncomingCache`（7 天 / 512 MB）、每次冷启动与系统清缓存都会删它，
     * 而 `docs/OPEN-WITH.md` 只承诺「收到的副本」受这些约束。用户往里粘贴/新建/另存的文件
     * 会被无声删掉，所以本地写入口显式拒绝，并告诉用户该往哪放。
     *
     * 编辑器同样走这条路径：在「接收文件」卷里打开文本再保存，最终也是
     * `LocalVfs.openWrite(接收卷 uri)`（见 `ui/editor/EditorFileIo`），所以「原地保存收到的副本」
     * 也会被这条文案挡住，用户应改用「保存到当前窗格 / 另存」落到内部存储。
     */
    const val INCOMING_WRITE_DENIED = "接收文件是缓存目录，请保存到内部存储"

    /** 内部存储绝对路径 */
    val emulatedPath: String = "/storage/emulated/0"

    fun volumes(context: Context): List<LocalVolume> {
        val list = mutableListOf<LocalVolume>()
        list += LocalVolume(AUTHORITY_EMULATED, "内部存储", emulatedPath)
        list += LocalVolume(AUTHORITY_APP, "应用私有目录", context.filesDir.absolutePath)
        // 「用其他应用打开」的落盘目录：用户能在双窗格/侧栏找到并再次打开、复制。
        list += LocalVolume(AUTHORITY_INCOMING, "接收文件", File(context.cacheDir, AppDirs.INCOMING_SUBDIR).absolutePath)
        // 外置卡：从 getExternalFilesDirs 反推卷根
        val dirs = runCatching { context.getExternalFilesDirs(null) }.getOrNull() ?: emptyArray()
        dirs.filterNotNull().forEach { dir ->
            val root = extractVolumeRoot(dir.absolutePath)
            if (root != null && root != emulatedPath && File(root).canRead() && list.none { it.path == root }) {
                list += LocalVolume("vol:" + root.trim('/').replace('/', '_'), "外置存储 ${File(root).name}", root)
            }
        }
        if (Build.VERSION.SDK_INT < 30 || File("/").canRead()) {
            list += LocalVolume(AUTHORITY_ROOT, "根目录 /", "/")
        }
        return list
    }

    private fun extractVolumeRoot(absolute: String): String? {
        // /storage/XXXX-XXXX/Android/data/<pkg>/files → /storage/XXXX-XXXX
        val marker = "/Android/"
        val idx = absolute.indexOf(marker)
        return if (idx > 0) absolute.substring(0, idx) else null
    }

    fun uri(volume: LocalVolume, path: String = "/"): VfsUri =
        VfsUri.of("local", volume.authority, path)
}
