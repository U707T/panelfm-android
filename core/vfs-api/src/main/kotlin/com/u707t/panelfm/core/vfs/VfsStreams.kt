package com.u707t.panelfm.core.vfs

import com.u707t.panelfm.core.model.SortSpec

/** 进度回调：total 未知时为 -1。引擎层负责节流（~5Hz）。 */
fun interface ProgressCallback {
    fun onProgress(done: Long, total: Long)
}

object NoProgress : ProgressCallback {
    override fun onProgress(done: Long, total: Long) = Unit
}

/**
 * 「未提交写入」的落地名：`.<名字>.panelfm.part`。
 *
 * **引擎与各协议实现必须用同一个名字**：`TransferTask` 的断点续传要按这个名字去 `stat`
 * 临时文件的大小（`partSize >= entry.offset` 才敢从断点续写）。这个名字以前在 4 处各写一遍
 * 字符串字面量（本地 / SFTP / SMB 写侧 + 传输引擎），任何一处改动都会让续传悄悄失效。
 */
const val PART_SUFFIX = ".panelfm.part"

/**
 * 单个文件名的上限（ext4 / NTFS / SMB 共享都是 255）——按**字节**算，不是字符。
 *
 * 一个汉字在 UTF-8 里占 3 字节：`.` + 80 个汉字的原名 + `.panelfm.part` 就有 254 字节，
 * 原名再长一点，本地落盘（`ENAMETOOLONG`）/ 远端创建临时件就直接失败，
 * 而用户看到的只是「上传失败」，完全想不到是名字长度问题。
 */
const val MAX_FILE_NAME_BYTES = 255

/**
 * 「未提交写入」的落地名（隐藏档）：`.名字.panelfm.part`。
 *
 * 原名过长时**截断主体 + 补原名摘要**，把可用名字长度还给用户：
 * 旧实现无脑拼接，等于把可写文件名区间从 255 压到 241 字节（汉字只剩 80 个）。
 * 摘要必须参与命名 —— 临时名仍是原名的纯函数（续传 / 清理要靠它反查），
 * 同时保证「前缀相同的两个超长名」不会共用同一份 `.part` 而互相踩踏。
 */
fun partNameOf(name: String): String = withPartSuffix(".", name, PART_SUFFIX)

/** 不带前导点的临时名（`名字.panelfm.part`）：服务器屏蔽点开头文件时的降级档。 */
fun plainPartNameOf(name: String): String = withPartSuffix("", name, PART_SUFFIX)

/**
 * 原子写临时名：`.<名字>.<unique>.part`（[unique] 由调用方给随机后缀，避免并发互覆）。
 *
 * 与 [partNameOf] 同一套长度保护：超长时截断主体并保留 [unique] 与原名摘要。
 */
fun atomicTempNameOf(name: String, unique: String): String = withPartSuffix(".", name, ".$unique.part")

/** 拼临时名；放不下时截断主体（按 UTF-8 字节、不切断代理对）并补摘要保证唯一。 */
private fun withPartSuffix(prefix: String, name: String, suffix: String): String {
    val full = prefix + name + suffix
    if (full.toByteArray(Charsets.UTF_8).size <= MAX_FILE_NAME_BYTES) return full
    val tail = "-${shortDigest(name)}$suffix"
    val keep = MAX_FILE_NAME_BYTES - prefix.toByteArray(Charsets.UTF_8).size - tail.toByteArray(Charsets.UTF_8).size
    return prefix + truncateUtf8(name, keep.coerceAtLeast(1)) + tail
}

/** 原名摘要（4 字节 → 8 个十六进制字符）：占位小，又能把碰撞概率压到可忽略。 */
private fun shortDigest(value: String): String =
    java.security.MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .take(4)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

/** 按 UTF-8 字节数截断（整码点保留）；[maxBytes] 为负时返回空串。 */
private fun truncateUtf8(value: String, maxBytes: Int): String {
    if (maxBytes <= 0) return ""
    val out = StringBuilder()
    var bytes = 0
    var index = 0
    while (index < value.length) {
        val codePoint = value.codePointAt(index)
        val text = String(Character.toChars(codePoint))
        val size = text.toByteArray(Charsets.UTF_8).size
        if (bytes + size > maxBytes) break
        out.append(text)
        bytes += size
        index += Character.charCount(codePoint)
    }
    return out.toString()
}

/** Never infer ownership from a legacy fixed name: only persist and reuse an explicitly allocated ID. */
fun newResumePart(target: VfsUri): VfsUri =
    (target.parent ?: throw VfsException.IllegalArgument("不能写入根目录"))
        .child(".panelfm-resume-${java.util.UUID.randomUUID()}.part")

fun isOwnedResumePart(target: VfsUri, part: VfsUri?): Boolean =
    part != null && part.parent == target.parent && part != target &&
        Regex("""\.panelfm-resume-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\.part""").matches(part.name)

data class SpaceInfo(val total: Long, val free: Long)

data class ListOptions(
    val sort: SortSpec = SortSpec(),
    val showHidden: Boolean = true,
    val filter: String? = null,
)

/**
 * 随机访问读：所有协议一套接口 —— 上有进度/续传/流媒体，下有 Range/seek/块读取。
 */
interface VfsReader : AutoCloseable {
    val size: Long?
    val supportsSeek: Boolean
    val etag: String? get() = null
    val lastModified: Long get() = -1L
    val position: Long

    suspend fun seek(position: Long)
    suspend fun read(buffer: ByteArray, offset: Int = 0, length: Int = buffer.size): Int

    /**
     * 从 [position] 起读取最多 [length] 字节（不足 = 读到文件尾）。
     * **不得移动共享读指针** —— 实现必须走位置读，避免与顺序 [read] 混用时把后续位置带偏。
     */
    suspend fun readFullyAt(position: Long, length: Int): ByteArray
    override fun close()
}

/** 随机访问写：commit 前的内容对最终用户不可见（临时文件 / 分片上传）。 */
interface VfsWriter : AutoCloseable {
    val writtenBytes: Long
    val resumable: Resumability get() = Resumability.NONE

    suspend fun write(buffer: ByteArray, offset: Int, length: Int)
    suspend fun flush()
    suspend fun commit()
    suspend fun abort()

    override fun close() = Unit
}

/** 便于单测/小文件的内存 Reader。 */
class ByteArrayReader(private val data: ByteArray) : VfsReader {
    private var pos = 0L
    override val size: Long get() = data.size.toLong()
    override val supportsSeek: Boolean get() = true
    override val position: Long get() = pos

    override suspend fun seek(position: Long) {
        pos = position.coerceIn(0, data.size.toLong())
    }

    override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (pos >= data.size) return -1
        val n = minOf(length.toLong(), data.size - pos).toInt()
        System.arraycopy(data, pos.toInt(), buffer, offset, n)
        pos += n
        return n
    }

    override suspend fun readFullyAt(position: Long, length: Int): ByteArray {
        val start = position.toInt().coerceIn(0, data.size)
        val end = (start + length).coerceAtMost(data.size)
        return data.copyOfRange(start, end)
    }

    override fun close() = Unit
}
