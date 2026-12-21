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
 *  - rename 不支持时（少数 WebDAV 服务器 / 网关）退回 COPY + 删临时件；COPY 前先确认
 *    目标不存在，绝不覆盖已有文件；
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
    // 临时名同样受 255 字节限制：超长目标名要截断主体 + 保留唯一后缀，否则导出会因为
    // 「临时名太长」在真正创建文件时就失败（正式名本来还写得下）。
    val temp = parent.child(atomicTempNameOf(target.name, suffix))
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
        val moved = try {
            rename(temp, target)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
        if (!moved) {
            // 少数 WebDAV 服务器 / 反向代理不实现 MOVE（或拒绝 Overwrite: F），但支持 COPY。
            // 退回「确认目标不存在 → COPY → 删临时件」，避免把本来能导出的目录直接判死。
            // 目标已存在时宁可报冲突，也绝不用 COPY 覆盖用户文件。
            val targetExists = try {
                stat(target)
                true
            } catch (e: VfsException.NotFound) {
                false
            }
            if (targetExists) throw VfsException.Conflict(target)
            // COPY 抛异常时**必须**把真实原因带出来（审计 R1）。旧实现把它压成 false，
            // 于是 401 / 507 / 断网 全变成「服务器不支持 MOVE/COPY」——和刚修的 WebDAV
            // 落位段完全同型：用户被指向改服务器，而真因是没权限 / 空间满了 / 网络断了。
            var copied = false
            val copyFailure = try {
                copied = serverSideCopy(temp, target)
                null
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                e
            }
            if (copyFailure != null) {
                throw VfsException.Io(
                    "无法把临时文件改名为「${target.name}」：服务器不支持 MOVE，改用 COPY 也失败" +
                        "（${copyFailure.userText()}）",
                    copyFailure,
                )
            }
            // COPY 正常返回 false：没有任何异常信息可用，才允许沿用「不支持」的口径。
            if (!copied) {
                throw VfsException.Io("无法把临时文件改名为「${target.name}」（服务器不支持 MOVE/COPY）")
            }
            runCatching { delete(listOf(temp)) }
        }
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

/**
 * 取「一句话真实原因」，用于把底层失败拼进上层文案（不要吞成笼统结论）。
 *
 * 优先 [Throwable.getMessage]：VfsException 的具体原因都在那里（`服务器空间不足（507）`、
 * `认证失败（401）`、`连接超时：host:port`）；[VfsException.userMessage] 只作兜底 ——
 * 它对 Network 是笼统的「无法访问该地址」，会把「超时 / 断了」的细节抹掉。
 */
private fun Throwable.userText(): String =
    message?.takeIf { it.isNotBlank() }
        ?: (this as? VfsException)?.userMessage?.takeIf { it.isNotBlank() }
        ?: javaClass.simpleName
