package com.u707t.panelfm.core.apk

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

// ================================================================================================
// 畸形输入的统一出口
//
// AXML 是「别人给的字节」：偏移与计数全是 u32，用 Int 直接算会回绕，用下标直接读会抛裸的
// ArrayIndexOutOfBoundsException，按 count 直接建列表会 OOM（后者的 message 还是 null，
// 对话框只能显示「转换失败：null」）。解析失败一律抛
// IllegalArgumentException("清单结构异常：…")，把「哪一块、偏移多少」带出去。
// ================================================================================================

private fun badAxml(detail: String): Nothing =
    throw IllegalArgumentException("清单结构异常：$detail")

/** 读 [o, o+len) 之前先确认落在 `[0, size)` 内（用 Long：`4 * count` 与 `stringsStart + rel` 都可能溢出 Int） */
private fun needRange(b: ByteArray, o: Long, len: Long, what: String) {
    if (o < 0L || len < 0L || o + len > b.size.toLong()) {
        badAxml("$what 越界：偏移 $o 长度 $len 块大小 ${b.size}")
    }
}

private fun readU8(b: ByteArray, o: Long, what: String): Int {
    needRange(b, o, 1, what)
    return u8(b, o.toInt())
}

private fun readU16(b: ByteArray, o: Long, what: String): Int {
    needRange(b, o, 2, what)
    return u16(b, o.toInt())
}

private fun readU32u(b: ByteArray, o: Long, what: String): Long {
    needRange(b, o, 4, what)
    return u32u(b, o.toInt())
}

/**
 * AXML（Android 二进制 XML）的最小实现 —— 只为「APKS / XAPK 转 APK」服务，**不是**通用 AXML 编辑器：
 *
 *  - 能读：元素树（名字 + 属性 + 类型化值），够解析 `AndroidManifest.xml`；
 *  - 能改：① 布尔属性改值（`isSplitRequired`）；② 字符串属性置空（`requiredSplitTypes` / `splitTypes`）；
 *          ③ 元素改名（`uses-split` → 不认识的标签，等于删掉这条声明）；
 *  - **不能**增删元素、改元素顺序、动资源表。
 *
 * 结构（frameworks/base/libs/androidfw/include/androidfw/ResourceTypes.h）：
 * ```
 * ResXMLTree_header { type=0x0003, headerSize=8, size }
 * ResStringPool      { 0x0001 }  ← 唯一会被重建的块（改名要把新名字追加进池）
 * ResXMLTree_resourceMap { 0x0180 }  ← 原样保留
 * 节点块 0x0100 命名空间 / 0x0102 开始元素 / 0x0103 结束元素 / 0x0104 CDATA ← 原样保留（属性就地改）
 * ```
 * 块内偏移都是「相对本块起点」，所以重建字符串池（变长）不影响后面的块 ——
 * 只需要更新外层 XML 头的 size。这是这里敢做变长改动的前提。
 */
internal class AxmlFile private constructor(
    private val strings: MutableList<String>,
    private var utf8Pool: Boolean,
    private var poolChunk: ByteArray,
    private var poolDirty: Boolean,
    private val resourceMapChunk: ByteArray?,
    private val nodes: List<ByteArray>,
    private val styleCount: Int,
) {

    companion object {
        private const val TYPE_XML = 0x0003
        private const val TYPE_STRING_POOL = 0x0001
        private const val TYPE_RESOURCE_MAP = 0x0180
        private const val TYPE_START_ELEMENT = 0x0102
        private const val TYPE_END_ELEMENT = 0x0103

        private const val TYPE_STRING = 0x03
        private const val TYPE_INT_BOOLEAN = 0x12
        private const val TYPE_NULL = 0x00

        private const val NO_INDEX = -1

        fun parse(bytes: ByteArray): AxmlFile {
            needRange(bytes, 0, 8, "XML 头")
            val xmlType = u16(bytes, 0)
            if (xmlType != TYPE_XML) badAxml("不是 AXML（chunk type=0x${xmlType.toString(16)}）")
            val headerSize = u16(bytes, 2).coerceAtLeast(8)
            val declared = u32u(bytes, 4)
            val end = if (declared in 8L..bytes.size.toLong()) declared else bytes.size.toLong()

            var off = headerSize.toLong()
            var pool: ByteArray? = null
            var resMap: ByteArray? = null
            val nodeChunks = ArrayList<ByteArray>()
            while (off + 8 <= end) {
                val chunkType = readU16(bytes, off, "块头 type")
                val size = readU32u(bytes, off + 4, "块头 size")
                if (size < 8) badAxml("块大小异常：off=$off size=$size")
                if (off + size > end) badAxml("AXML 块越界：off=$off size=$size end=$end")
                val chunk = bytes.copyOfRange(off.toInt(), (off + size).toInt())
                when (chunkType) {
                    TYPE_STRING_POOL -> if (pool == null) pool = chunk
                    TYPE_RESOURCE_MAP -> resMap = chunk
                    // 其余（命名空间 / 开始 / 结束 / CDATA）原样保留
                    else -> nodeChunks += chunk
                }
                off += size
            }
            val poolBytes = pool ?: badAxml("缺少字符串池（0x0001）块")
            return decode(poolBytes, resMap, nodeChunks)
        }

        private fun decode(pool: ByteArray, resMap: ByteArray?, nodes: List<ByteArray>): AxmlFile {
            needRange(pool, 0, 28, "字符串池头")
            val headerSize = u16(pool, 2)
            val count = u32u(pool, 8)
            val styleCount = u32(pool, 12)
            val flags = u32(pool, 16)
            val stringsStart = u32u(pool, 20)
            val utf8 = (flags and 0x100) != 0
            if (headerSize < 8) badAxml("字符串池头大小异常：headerSize=$headerSize")
            // count 是 u32，索引区长度必须用 Long 算：count = 0x4000_0002 时 `4 * count` 在 Int 里
            // 会回绕成 8，旧检查通过后 ArrayList(count) 就按 10 亿容量分配 → OutOfMemoryError
            val indexEnd = headerSize.toLong() + 4L * count
            if (indexEnd > pool.size.toLong()) {
                badAxml("字符串池索引越界：count=$count headerSize=$headerSize 块大小 ${pool.size}")
            }
            if (count > 0 && stringsStart > pool.size.toLong()) {
                badAxml("字符串池数据区偏移异常：stringsStart=$stringsStart 块大小 ${pool.size}")
            }
            val strings = ArrayList<String>(count.toInt())
            for (i in 0 until count.toInt()) {
                val rel = readU32u(pool, headerSize + 4L * i, "字符串 $i 的池内偏移")
                strings += readString(pool, stringsStart + rel, utf8, i)
            }
            return AxmlFile(strings.toMutableList(), utf8, pool, false, resMap, nodes, styleCount)
        }

        private fun readString(b: ByteArray, offset: Long, utf8: Boolean, index: Int): String {
            var p = offset
            if (utf8) {
                var u16Len = readU8(b, p, "字符串 $index 长度")
                p += 1
                if (u16Len and 0x80 != 0) {
                    u16Len = ((u16Len and 0x7F) shl 8) or readU8(b, p, "字符串 $index 长度")
                    p += 1
                }
                var u8Len = readU8(b, p, "字符串 $index 字节长度")
                p += 1
                if (u8Len and 0x80 != 0) {
                    u8Len = ((u8Len and 0x7F) shl 8) or readU8(b, p, "字符串 $index 字节长度")
                    p += 1
                }
                needRange(b, p, u8Len.toLong(), "字符串 $index 内容")
                return String(b, p.toInt(), u8Len, StandardCharsets.UTF_8)
            }
            var len = readU16(b, p, "字符串 $index 长度")
            p += 2
            if (len and 0x8000 != 0) {
                len = ((len and 0x7FFF) shl 16) or readU16(b, p, "字符串 $index 长度")
                p += 2
            }
            // 2 * len 也可能是天文数字（u16 的高位写法允许 0x7FFF_FFFF 个字符）
            val bytes = 2L * len
            needRange(b, p, bytes, "字符串 $index 内容")
            return String(b, p.toInt(), bytes.toInt(), StandardCharsets.UTF_16LE)
        }
    }

    /** 文档顺序的全部开始元素（结束元素、命名空间不返回） */
    fun elements(): List<AxmlElement> = nodes.mapNotNull { chunk ->
        if (u16(chunk, 0) != TYPE_START_ELEMENT) return@mapNotNull null
        // ResXMLTree_attrExt 紧跟在 ResXMLTree_node 之后（16 = 块头 8 + lineNumber 4 + comment 4），
        // 属性区从 16 + attributeStart 起、共 attributeCount * attributeSize 字节 —— 全部要落在块内，
        // 否则 u8(chunk, base + 15) 之类会抛裸的 ArrayIndexOutOfBoundsException
        needRange(chunk, 0, 36, "开始元素头")
        val attrStart = u16(chunk, 24)
        val attrSize = u16(chunk, 26).coerceAtLeast(20)
        val attrCount = u16(chunk, 28)
        val attrBase = 16L + attrStart
        val attrEnd = attrBase + attrCount.toLong() * attrSize
        if (attrBase > chunk.size.toLong() || attrEnd > chunk.size.toLong()) {
            badAxml(
                "开始元素属性区越界：attributeStart=$attrStart attributeSize=$attrSize " +
                    "count=$attrCount 块大小 ${chunk.size}",
            )
        }
        AxmlElement(this, chunk, attrBase.toInt(), attrSize, attrCount)
    }

    /** 文档顺序的全部结束元素名（只给测试与自检用：改名后开始/结束标签必须一致） */
    internal fun endElementNames(): List<String> = nodes.mapNotNull { chunk ->
        if (u16(chunk, 0) != TYPE_END_ELEMENT) return@mapNotNull null
        needRange(chunk, 20, 4, "结束元素名")
        stringAt(u32(chunk, 20))
    }

    /**
     * 整段改掉一个元素名：**开始标签与结束标签一起改**。
     *
     * 只改名字下标，不动结构（不增删元素、不重排）。只改开始标签会留下一份
     * `<x-uses-split>…</uses-split>` 的错配 XML —— Android 的 PackageParser 不看结束标签，
     * 但任何走严格 XML 的第三方（分析工具 / 其它安装器）都会拒。
     *
     * @return 实际改动的节点数（0 = 没有这个元素）
     */
    fun renameElement(from: String, to: String): Int {
        val fromIndex = strings.indexOf(from)
        if (fromIndex < 0) return 0
        val toIndex = intern(to)
        var changed = 0
        for (chunk in nodes) {
            val type = u16(chunk, 0)
            if (type != TYPE_START_ELEMENT && type != TYPE_END_ELEMENT) continue
            needRange(chunk, 20, 4, "元素名下标")
            if (u32(chunk, 20) == fromIndex) {
                putU32(chunk, 20, toIndex)
                changed++
            }
        }
        return changed
    }

    fun firstElement(name: String): AxmlElement? = elements().firstOrNull { it.name == name }

    fun stringAt(index: Int): String =
        if (index < 0 || index >= strings.size) "" else strings[index]

    /** 取已有下标，没有就追加（会触发字符串池重建） */
    fun intern(value: String): Int {
        val existing = strings.indexOf(value)
        if (existing >= 0) return existing
        check(styleCount == 0) { "AXML 字符串池带 style，拒绝重建" }
        strings += value
        poolDirty = true
        return strings.size - 1
    }

    fun toBytes(): ByteArray {
        val pool = if (poolDirty) buildPool() else poolChunk
        val map = resourceMapChunk
        val total = 8 + pool.size + (map?.size ?: 0) + nodes.sumOf { it.size }
        val out = ByteArrayOutputStream(total)
        val header = ByteArray(8)
        putU16(header, 0, TYPE_XML)
        putU16(header, 2, 8)
        putU32(header, 4, total)
        out.write(header)
        out.write(pool)
        if (map != null) out.write(map)
        nodes.forEach { out.write(it) }
        return out.toByteArray()
    }

    // ------------------------------------------------------------------ 字符串池重建

    private fun buildPool(): ByteArray {
        val headerSize = 28
        val count = strings.size
        val encoded = strings.map { encodeString(it) }
        val dataSize = encoded.sumOf { it.size }
        val stringsStart = headerSize + 4 * count
        val size = stringsStart + ((dataSize + 3) and 3.inv())
        val out = ByteArray(size)
        putU16(out, 0, TYPE_STRING_POOL)
        putU16(out, 2, headerSize)
        putU32(out, 4, size)
        putU32(out, 8, count)
        putU32(out, 12, 0)
        putU32(out, 16, if (utf8Pool) 0x100 else 0)
        putU32(out, 20, stringsStart)
        putU32(out, 24, 0)
        var pos = 0
        encoded.forEachIndexed { i, bytes ->
            putU32(out, headerSize + 4 * i, pos)
            bytes.copyInto(out, stringsStart + pos)
            pos += bytes.size
        }
        return out
    }

    private fun encodeString(value: String): ByteArray {
        val out = ByteArrayOutputStream(value.length * 2 + 8)
        if (utf8Pool) {
            val bytes = value.toByteArray(StandardCharsets.UTF_8)
            writeUtf8Len(out, value.length)
            writeUtf8Len(out, bytes.size)
            out.write(bytes)
            out.write(0)
        } else {
            writeUtf16Len(out, value.length)
            for (ch in value) {
                out.write(ch.code and 0xFF)
                out.write((ch.code ushr 8) and 0xFF)
            }
            out.write(0)
            out.write(0)
        }
        return out.toByteArray()
    }

    private fun writeUtf8Len(out: ByteArrayOutputStream, len: Int) {
        if (len > 0x7F) {
            out.write(((len ushr 8) or 0x80) and 0xFF)
            out.write(len and 0xFF)
        } else {
            out.write(len)
        }
    }

    private fun writeUtf16Len(out: ByteArrayOutputStream, len: Int) {
        if (len > 0x7FFF) {
            val high = (len ushr 16) or 0x8000
            out.write(high and 0xFF)
            out.write((high ushr 8) and 0xFF)
            out.write(len and 0xFF)
            out.write((len ushr 8) and 0xFF)
        } else {
            out.write(len and 0xFF)
            out.write((len ushr 8) and 0xFF)
        }
    }

    // ------------------------------------------------------------------ 节点

    internal class AxmlElement(
        private val file: AxmlFile,
        internal val chunk: ByteArray,
        private val attrBase: Int,
        private val attrSize: Int,
        val attributeCount: Int,
    ) {
        val name: String get() = file.stringAt(u32(chunk, 20))

        fun attributes(): List<AxmlAttribute> = (0 until attributeCount).map { attribute(it) }

        fun attribute(i: Int): AxmlAttribute {
            if (i < 0 || i >= attributeCount) {
                badAxml("元素属性下标越界：$i（count=$attributeCount）")
            }
            // 每个属性 20 字节（ResXMLTree_attribute：ns/name 各 4 + Res_value 8 + 尾部 4）
            val base = attrBase.toLong() + i.toLong() * attrSize
            needRange(chunk, base, 20, "元素属性 $i")
            return AxmlAttribute(file, chunk, base.toInt())
        }

        /** 按属性名找（忽略命名空间：清单里同名属性不会跨命名空间重复出现） */
        fun attr(name: String): AxmlAttribute? = attributes().firstOrNull { it.name == name }

        fun stringAttr(name: String): String? = attr(name)?.stringValue

        fun intAttr(name: String): Long? = attr(name)?.intValue

        fun boolAttr(name: String): Boolean? = attr(name)?.boolValue
    }

    internal class AxmlAttribute(
        private val file: AxmlFile,
        internal val chunk: ByteArray,
        private val base: Int,
    ) {
        val name: String get() = file.stringAt(u32(chunk, base + 4))

        val dataType: Int get() = u8(chunk, base + 15)

        val stringValue: String?
            get() = if (dataType == TYPE_STRING) file.stringAt(u32(chunk, base + 16)) else null

        val intValue: Long?
            get() = when (dataType) {
                TYPE_INT_BOOLEAN, 0x10, 0x11 -> u32u(chunk, base + 16)
                TYPE_STRING -> file.stringAt(u32(chunk, base + 16)).toLongOrNull()
                else -> null
            }

        val boolValue: Boolean?
            get() = when (dataType) {
                TYPE_INT_BOOLEAN -> u32(chunk, base + 16) != 0
                TYPE_STRING -> when (file.stringAt(u32(chunk, base + 16))) {
                    "true" -> true
                    "false" -> false
                    else -> null
                }
                else -> null
            }

        fun setBoolean(value: Boolean) {
            chunk[base + 15] = TYPE_INT_BOOLEAN.toByte()
            putU32(chunk, base + 8, NO_INDEX)
            putU32(chunk, base + 16, if (value) -1 else 0)
        }

        /** 置为「无值」（字符串属性 → 系统读出来是 null，等于没写） */
        fun clearValue() {
            chunk[base + 15] = TYPE_NULL.toByte()
            putU32(chunk, base + 8, NO_INDEX)
            putU32(chunk, base + 16, 0)
        }
    }
}
