package com.u707t.panelfm.ui.browser

import com.u707t.panelfm.core.vfs.VfsReader
import java.io.IOException

/**
 * 「连续空读」上限：一次有效读返回 0 字节却没有前进，视为**无进展**（审计 15-🟡1）。
 *
 * 为什么必须有：`VfsReader.read` 的 KDoc 目前没有规定「返回 0」的含义，而远端实现
 * （FTP/SFTP/SMB/WebDAV 在断流、窗口为 0、服务端异常时会给出 0 字节的非 EOF 读）
 * 确实会返回 0。旧实现里 `if (n == 0) continue` 的循环既不计次数也没有出口：
 * 协程永不返回、`VfsReader`（远端句柄）不释放、`Dispatchers.IO` 线程被长期占用。
 *
 * 3 次这个数字沿用本仓已有的同一口径（`open/IncomingFileReceiver.kt`、
 * `tools/RemoteHttpServer.kt`、`ui/browser/BrowserControllerSelect.kt` 都是「连续 3 次空读即失败」）。
 */
internal const val MAX_EMPTY_READS = 3

/**
 * 逐块读取 [reader]，直到 EOF 或用满 [limit]，每块交给 [onChunk]。
 *
 * @param limit 最多读取的字节数；`<= 0` 表示不限制（与 MT「超过 X 大小的图片不加载缩略图」的 0 = 不限制一致）。
 * @return 实际读到的总字节数。
 * @throws IOException 连续 [MAX_EMPTY_READS] 次空读（无进展）时抛出，避免调用方永久空转；
 *   其它异常（网络、读失败）原样上抛，由调用方决定提示方式。
 *
 * 调用方负责关闭 [reader]：这里不接管句柄的生命周期，异常路径也不会替调用方 close。
 */
internal suspend fun readVfsChunks(
    reader: VfsReader,
    limit: Long = -1L,
    buffer: ByteArray = ByteArray(64 * 1024),
    onChunk: suspend (ByteArray, Int) -> Unit,
): Long {
    var total = 0L
    var emptyReads = 0
    while (true) {
        val want = if (limit <= 0) buffer.size else (limit - total).coerceAtMost(buffer.size.toLong()).toInt()
        if (want <= 0) break
        val n = reader.read(buffer, 0, want)
        if (n < 0) break
        if (n == 0) {
            if (++emptyReads >= MAX_EMPTY_READS) {
                throw IOException("读取无进展：连续 $MAX_EMPTY_READS 次空读（远端返回 0 字节且未前进）")
            }
            continue
        }
        emptyReads = 0
        onChunk(buffer, n)
        total += n
    }
    return total
}
