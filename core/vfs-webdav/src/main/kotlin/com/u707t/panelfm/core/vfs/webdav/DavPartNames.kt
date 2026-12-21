package com.u707t.panelfm.core.vfs.webdav

import com.u707t.panelfm.core.vfs.plainPartNameOf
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
    UploadMode.PlainPart -> plainPartNameOf(name)
    UploadMode.Direct -> name
}

/** Use a high-entropy name for capability probes; never PUT a predictable user-collidable path. */
internal fun probeNameFor(mode: UploadMode, nonce: String): String =
    partNameOfFor("panelfm-probe-$nonce.tmp", mode)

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

/**
 * Direct 档覆盖保护策略（v2.7.6，审计 🔴1）。
 *
 * [UploadMode.Direct] 的 PUT 直接写目标文件名：服务器一旦接受请求体，
 * 就会边收边写目标文件（nginx-dav / Apache mod_dav 的常见行为）。
 * 因此**覆盖已有文件**时中途失败/取消会把原文件截断成半截，且无法回滚。
 *
 * 临时名两档（[UploadMode.DotPart] / [UploadMode.PlainPart]）先写临时文件再 MOVE，
 * 失败只损失临时件，不受影响。
 */
internal enum class DirectWritePolicy {
    /** 走临时名 + MOVE，原子替换，无截断风险。 */
    Atomic,

    /** Direct 档且目标不存在：本次是新建文件，中途失败时清掉半成品即可。 */
    DirectNewFile,

    /** Direct 档且目标已存在：拒绝覆盖（先删/改名目标，或换服务器/路径）。 */
    RefuseExisting,

    /** Direct 档且无法确认目标是否存在：按「可能存在」处理，同样拒绝。 */
    RefuseUnknown,
}

/**
 * 计算上传前置策略。
 *
 * @param mode 当前目录探测到的临时名策略
 * @param targetExists 目标文件是否存在；`null` = 探测失败、无法确认
 */
internal fun directWritePolicy(mode: UploadMode, targetExists: Boolean?): DirectWritePolicy = when {
    mode != UploadMode.Direct -> DirectWritePolicy.Atomic
    targetExists == true -> DirectWritePolicy.RefuseExisting
    targetExists == false -> DirectWritePolicy.DirectNewFile
    else -> DirectWritePolicy.RefuseUnknown
}

/** Direct 档探测结果的有效期：「方法不支持」（405/501）类判定的再探测间隔。 */
internal const val UPLOAD_MODE_REPROBE_MS: Long = 5 * 60_000L

/** 探测里出现过 403（更像权限 / 只读，可能是临时策略）时的再探测间隔。 */
internal const val UPLOAD_MODE_REPROBE_PERMISSION_MS: Long = 60_000L

/**
 * 缓存的探测结果是否需要重新探测（v2.7.6，审计 🔵1）。
 *
 * 旧实现 `ConcurrentHashMap.getOrPut` 一次探测管到进程结束：若首个上传时目录只读 /
 * 网关临时拒绝 / 认证刚过期而误判成 Direct，该目录会被**永久**钉在「无原子替换」档；
 * 服务器配置改好后应用也不会恢复。现在：
 *  - 临时名可用（DotPart / PlainPart）→ 不重探（已经是最好档）；
 *  - Direct → 按 TTL 重探：405/501 类 5 分钟，出现过 403 的 1 分钟（权限问题更可能被修复）；
 *  - 真实上传被 HTTP 拒绝时缓存直接失效（见 `WebDavVfs.openWrite` 的回调），下次立即重探。
 */
internal fun shouldReprobeUploadMode(
    mode: UploadMode,
    probedAt: Long,
    now: Long,
    permissionDenied: Boolean = false,
): Boolean {
    if (mode != UploadMode.Direct) return false
    val ttl = if (permissionDenied) UPLOAD_MODE_REPROBE_PERMISSION_MS else UPLOAD_MODE_REPROBE_MS
    return now - probedAt >= ttl
}
