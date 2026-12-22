package com.u707t.panelfm.core.vfs

import kotlinx.coroutines.flow.StateFlow

/**
 * 统一虚拟文件系统：上层 UI 与传输引擎完全不感知「本地 / 网络」差异。
 * 实现必须：① 如实声明 [capabilities]；② 所有阻塞操作在自己的调度器上执行；③ 支持取消。
 */
interface VirtualFileSystem : AutoCloseable {

    /** 会话标识（连接配置派生） */
    val id: String

    val scheme: String

    /** 展示名，如 "NAS-SFTP" */
    val label: String

    val capabilities: VfsCapabilities

    val state: StateFlow<VfsState>

    /** 幂等懒连接（多窗格并发调用只连一次） */
    suspend fun connect()

    suspend fun list(uri: VfsUri, options: ListOptions = ListOptions()): List<FileMetadata>

    suspend fun stat(uri: VfsUri): FileMetadata

    suspend fun exists(uri: VfsUri): Boolean = runCatching { stat(uri) }.isSuccess

    suspend fun mkdir(uri: VfsUri, parents: Boolean = true)

    /** Create a new empty file. Existing resources must be preserved and reported as conflicts. */
    suspend fun touch(uri: VfsUri) {
        throw VfsException.Unsupported("$scheme 不支持创建空文件")
    }

    suspend fun delete(uris: List<VfsUri>, onProgress: ProgressCallback? = null)

    /** 重命名 / 同协议移动；返回是否成功 */
    suspend fun rename(from: VfsUri, to: VfsUri): Boolean

    /** 服务端复制；不支持返回 false（引擎降级为流式泵） */
    suspend fun serverSideCopy(from: VfsUri, to: VfsUri): Boolean = false

    /**
     * 注册服务端批量操作（目录 `rename` / `serverSideCopy`）的进度汇。
     *
     * @return 撤销句柄；`null` = 后端不支持（调用方无需收尾）。**必须支持多份并存**：
     *   `VirtualFileSystem` 是会话级共享的，同一连接上可能同时有多个任务在跑快路径，
     *   句柄只撤销自己注册的那一份（见 [BulkProgressHandle]）。
     *
     * 默认空实现（不支持的后端直接忽略）。后端只在自身 dispatcher 上回调；调用方负责节流。
     */
    fun setBulkProgress(sink: BulkProgressSink): BulkProgressHandle? = null

    fun openRead(uri: VfsUri, offset: Long = 0L, length: Long = -1L): VfsReader

    suspend fun openWrite(uri: VfsUri, size: Long?, offset: Long = 0L): VfsWriter

    /** Resume-capable backends write only to the caller-owned sibling, committing to [uri] at the end. */
    suspend fun openWriteStaged(uri: VfsUri, size: Long?, offset: Long, tempUri: VfsUri): VfsWriter {
        throw VfsException.Unsupported("$scheme 不支持独立断点文件")
    }

    suspend fun space(uri: VfsUri): SpaceInfo? = null

    suspend fun setPermissions(uri: VfsUri, mode: Int) {
        throw VfsException.Unsupported("$scheme 不支持修改权限")
    }

    /**
     * 设置文件修改时间（MT 的「保留文件时间」）。
     *
     * 传输 / 解压 / 下载完成后调用，让目标文件保留源文件的 mtime；
     * 不支持时抛 [VfsException.Unsupported]，由调用方静默忽略（不应中断传输）。
     */
    suspend fun setModified(uri: VfsUri, epochMillis: Long) {
        throw VfsException.Unsupported("$scheme 不支持设置修改时间")
    }

    override fun close() {}
}

/**
 * 批量删除的逐项容错执行（v2.7.6，审计 🟡5）。
 *
 * 旧实现 6 个 VFS 的 `delete(uris)` 都是 `for (u in uris) { 删除 }`：任意一项抛异常就
 * 跳出循环 —— 勾选 20 项删到第 3 项失败（权限/占用/网络抖动）时，后 17 项完全没处理，
 * UI 也只报一句「删除失败」，用户无法知道哪些没删。这里把「逐项继续 + 结束汇总」
 * 收敛到一处：单项失败只记录并继续，全部跑完后抛 [VfsException.PartialFailure]，
 * 让调用方能提示「成功 N / 失败 M（首个原因）」并刷新列表。
 *
 * 取消是唯一会中断整批的异常：用户的取消意图优先于「把剩下的删完」。
 *
 * @param deleteOne 单次删除（应包含各协议自己的递归删除目录语义）
 * @param onProgress 每处理完一项回调一次（成功与失败都算「已处理」）
 */
suspend fun deleteTolerant(
    uris: List<VfsUri>,
    onProgress: ProgressCallback? = null,
    deleteOne: suspend (VfsUri) -> Unit,
) {
    var succeeded = 0
    var failed = 0
    var firstName: String? = null
    var firstReason: String? = null
    for (uri in uris) {
        try {
            deleteOne(uri)
            succeeded++
        } catch (e: VfsException.Cancelled) {
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            failed++
            if (firstReason == null) {
                firstName = uri.name
                firstReason = (e as? VfsException)?.userMessage ?: e.message ?: "未知错误"
            }
        }
        onProgress?.onProgress((succeeded + failed).toLong(), uris.size.toLong())
    }
    if (failed > 0) throw VfsException.PartialFailure(succeeded, failed, firstName, firstReason)
}
