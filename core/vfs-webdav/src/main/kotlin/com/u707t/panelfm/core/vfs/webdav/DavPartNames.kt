package com.u707t.panelfm.core.vfs.webdav

import com.u707t.panelfm.core.vfs.PART_SUFFIX
import com.u707t.panelfm.core.vfs.partNameOf

/**
 * WebDAV 上传临时名策略（v2.7.5）。
 *
 * ## 为什么需要降级
 *
 * 旧实现把 `.name.panelfm.part` 写死成唯一临时名。部分服务器（含只放行白名单方法的
 * 反向代理）拒绝向**点开头**文件 PUT，直接回 `405 Method Not Allowed` ——
 * 用户看到的是「本地 → WebDAV 同名文件复制并覆盖，100% 失败，选覆盖也没用」，
 * 因为失败发生在临时名上，跟目标文件是否存在无关。
 *
 * 这里提供三档，由调用方按服务器实际行为选择：
 *  1. [DotPart]：`.name.panelfm.part`（默认，隐藏文件，观感最好）
 *  2. [PlainPart]：`name.panelfm.part`（屏蔽点开头文件时，仍保住原子替换）
 *  3. [Direct]：直接写正式名（都不行时；放弃原子性，但至少能用）
 *
 * 纯函数，无 Android 依赖 —— 便于单测（见 `DavPartTest`）。
 */
enum class UploadMode {
    /** `.name.panelfm.part`（默认，隐藏文件）。 */
    DotPart,

    /** `name.panelfm.part`（不带点：服务器屏蔽点开头文件时用）。 */
    PlainPart,

    /** 直接写正式名（前两种都被拒时；放弃原子性）。 */
    Direct,
}

/** 按模式生成临时文件名；[UploadMode.Direct] 返回原名。 */
internal fun partNameOfFor(name: String, mode: UploadMode): String = when (mode) {
    UploadMode.DotPart -> partNameOf(name)
    UploadMode.PlainPart -> "$name$PART_SUFFIX"
    UploadMode.Direct -> name
}

/**
 * 目标路径对应的临时路径（与目标同目录）。
 *
 * @param filePath 目标文件的虚拟路径（如 `/a/b.txt`）
 */
internal fun partPathOf(filePath: String, mode: UploadMode = UploadMode.DotPart): String {
    val idx = filePath.lastIndexOf('/')
    val dir = if (idx >= 0) filePath.substring(0, idx + 1) else "/"
    return dir + partNameOfFor(filePath.substring(idx + 1), mode)
}

/** 目标路径所在目录（用于按目录缓存探测结果）。 */
internal fun dirOfPath(path: String): String {
    val idx = path.lastIndexOf('/')
    return if (idx <= 0) "/" else path.substring(0, idx)
}
