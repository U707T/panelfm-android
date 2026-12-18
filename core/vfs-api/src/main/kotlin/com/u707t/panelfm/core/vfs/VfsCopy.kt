package com.u707t.panelfm.core.vfs

import java.io.IOException
import java.io.OutputStream
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * 把 VFS 文件整段写进本地输出流（「物化落盘」的唯一实现）。
 *
 * ## 为什么必须收成一处
 *
 * 「打开 → 循环 read → 写 OutputStream」在本仓有 9 处手写副本（APK / PDF / 字体预览、
 * 压缩包挂载、编辑器、导出、内置 HTTP 服务…）。它们有三个共同要求，手抄时最容易漏：
 *
 *  1. **可取消**：每块 `ensureActive()`，用户关掉页面 / 取消任务要立刻停；
 *  2. **0 字节读不能空转**：远端偶发 0 读是正常的，连续 3 次就是源没进展，抛错而不是死循环；
 *  3. **不吞 EOF**：`read` 返回负数才是读完，不能把「读满缓冲」当结束（那会截断文件）。
 *
 * @param onProgress 每块回调一次，参数是**累计**字节数（节流由调用方负责）
 * @return 总字节数
 */
suspend fun VfsReader.copyTo(
    output: OutputStream,
    bufferSize: Int = 128 * 1024,
    onProgress: ((bytes: Long) -> Unit)? = null,
): Long {
    require(bufferSize > 0) { "bufferSize 必须为正数" }
    val buf = ByteArray(bufferSize)
    var total = 0L
    var emptyReads = 0
    while (true) {
        coroutineContext.ensureActive()
        val n = read(buf, 0, buf.size)
        if (n < 0) break
        if (n == 0) {
            if (++emptyReads >= 3) throw IOException("读取无进展：源已停止响应（已读 $total 字节）")
            continue
        }
        emptyReads = 0
        output.write(buf, 0, n)
        total += n
        onProgress?.invoke(total)
    }
    return total
}

/**
 * 原子写入 VFS 文件：内容先落到同目录的隐藏临时名，提交成功后再 rename 成正式名。
 *
 * ## 为什么需要
 *
 * 「提取安装包 / 转换 APK」这类产物动辄几十 MB，目标可能是远端目录。旧实现直接往正式名
 * 顺序写：写到一半断网、取消、目标卷满，都会在用户眼前留下一个**名字看起来正常、内容却
 * 残缺**的 APK —— 安装器只会报「解析失败」，而用户很难判断是包坏了还是导出没完成。
 * 写成临时名再改名后，失败只会留下被清掉的临时文件，正式名要么不存在、要么是上一次的完整文件。
 *
 * ## 约定
 *
 *  - 临时名带随机后缀，避免两个并发导出互相覆盖；名字以 `.` 开头，列目录时默认隐藏；
 *  - [write] 只负责写内容；提交、大小校验、改名、失败清理都在这里做；
 *  - 已知期望大小时校验实际写入字节数，避免「commit 成功但内容不完整」的静默损坏；
 *  - 任一步失败都会 abort / 删除临时文件，并把原始异常抛给调用方；
 *  - 目标已存在时 rename 可能返回 false 或抛 Conflict —— 调用方应先用
 *    `AppContainer.uniqueChild` 之类的方式取不冲突的名字，失败时提示重试。
 *
 * @param size 期望写入的字节数；`null` 或负数表示未知（跳过大小校验）
 * @return 正式目标 URI（与 [target] 相同）
 */
suspend fun VirtualFileSystem.writeFileAtomically(
    target: VfsUri,
    size: Long?,
    write: suspend (VfsWriter) -> Unit,
): VfsUri {
    val parent = target.parent ?: throw VfsException.IllegalArgument("不能写入根目录")
    val suffix = java.util.UUID.randomUUID().toString().replace("-", "").take(12)
    val temp = parent.child(".${target.name}.$suffix.part")
    val writer = try {
        openWrite(temp, size, 0L)
    } catch (e: Exception) {
        throw e.asWriteFailure(target)
    }
    var committed = false
    try {
        write(writer)
        writer.commit()
        committed = true
        if (size != null && size >= 0 && writer.writtenBytes != size) {
            throw VfsException.Io(
                "写入字节数不符（应为 $size，实际 ${writer.writtenBytes}）：${target.name}",
            )
        }
        val renamed = try {
            rename(temp, target)
        } catch (e: Exception) {
            throw e.asWriteFailure(target)
        }
        if (!renamed) throw VfsException.Conflict(target)
        return target
    } catch (e: Throwable) {
        withContext(NonCancellable) {
            if (!committed) runCatching { writer.abort() }
            runCatching { delete(listOf(temp)) }
        }
        throw e
    } finally {
        runCatching { writer.close() }
    }
}

/** 写入前的失败（openWrite / rename）补上目标名，避免用户只看到「连接失败」。 */
private fun Exception.asWriteFailure(target: VfsUri): Exception = when (this) {
    is VfsException -> this
    else -> VfsException.Io("写入 ${target.name} 失败：${message ?: javaClass.simpleName}", this)
}
