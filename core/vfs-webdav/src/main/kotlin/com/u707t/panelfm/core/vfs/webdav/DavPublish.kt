package com.u707t.panelfm.core.vfs.webdav

import com.u707t.panelfm.core.vfs.VfsException

/**
 * WebDAV 上传落位（MOVE / COPY）的结果分类与错误归一（审计 🟡1）。
 *
 * ## 为什么单独抽出来
 *
 * 旧实现的落位段把 MOVE / COPY 的任何失败（网络断、401、423 锁定、507 空间不足、
 * 网关 5xx）全压成一句「服务器不支持 MOVE/COPY」，还顺手把整份已上传的临时件删掉。
 * 用户按这句话去换服务器 / 改网关白名单，方向完全错了 —— 真正的原因（没权限、空间满、
 * 文件被锁定）一个字都没漏出来。
 *
 * 现在的口径：
 *  - **只有方法级不支持（405 / 501）**才说明「这个服务器不实现该方法」，也只有这种情况
 *    才允许降级到 COPY；
 *  - 其余状态按 [WebDavVfs] 其它请求的同一套归一（507 → 配额、401/403 → 认证、
 *    423 → 锁定、其余 → 协议错误）如实上报；
 *  - COPY 也失败时，把 COPY 的真实原因拼进提示，而不是继续笼统说「不支持」。
 *
 * 纯函数，无 Android / OkHttp 依赖 —— 可在纯 JVM 下单测（见 `DavPublishTest`）。
 */
internal enum class DavPublishOutcome {
    /** 2xx：落位成功。 */
    Ok,

    /** 405 / 501：服务器（或网关）不实现该方法 → 唯一允许降级 COPY 的情况。 */
    MethodUnsupported,

    /** 其余失败：必须把真实 HTTP 状态报给用户，绝不冒充「不支持」。 */
    Failed,
}

/** HTTP 状态 → 落位结果。 */
internal fun classifyPublishResponse(code: Int): DavPublishOutcome = when {
    code in 200..299 -> DavPublishOutcome.Ok
    code == 405 || code == 501 -> DavPublishOutcome.MethodUnsupported
    else -> DavPublishOutcome.Failed
}

/**
 * HTTP 状态 → 统一错误类别（审计 R6）。
 *
 * 落位段（[publishFailure]）与普通请求（`WebDavVfs.httpError`）共用这一套分类：
 * 代码 → 异常**类型**只在这里定义，两边只负责各自的文案。否则一处改了 423/507 的归类、
 * 另一处没改，用户看到的类型就会随「上传」还是「列表」而变。
 */
internal enum class DavStatusKind { Auth, Locked, Quota, NotFound, Conflict, Other }

/** 状态码 → 类别；未列出的状态一律 [DavStatusKind.Other]。 */
internal fun classifyDavStatus(code: Int): DavStatusKind = when (code) {
    401, 403 -> DavStatusKind.Auth
    404 -> DavStatusKind.NotFound
    409 -> DavStatusKind.Conflict
    423 -> DavStatusKind.Locked
    507 -> DavStatusKind.Quota
    else -> DavStatusKind.Other
}

/**
 * 落位失败 → 统一异常。
 *
 * @param method `MOVE` / `COPY`
 * @param path 目标路径（只用于文案，避免用户不知道是哪个文件没落位）
 */
internal fun publishFailure(method: String, code: Int, path: String): VfsException =
    when (classifyDavStatus(code)) {
        DavStatusKind.Auth -> VfsException.Auth("保存失败：服务器拒绝 $method（HTTP $code），请检查账号写权限", code)
        DavStatusKind.Locked ->
            VfsException.Permission("保存失败：目标文件被锁定（HTTP 423），请稍后重试或在服务器上关闭该文件")
        DavStatusKind.Quota -> VfsException.Quota("服务器空间不足（507），无法写入 $path")
        // 404 / 409 / 其余：落位阶段没有可用的目标 uri，统一按协议错误如实报，
        // 绝不冒充「服务器不支持 MOVE/COPY」。
        DavStatusKind.NotFound,
        DavStatusKind.Conflict,
        DavStatusKind.Other,
        -> VfsException.ProtocolError("保存失败：$method $path 失败（HTTP $code）")
    }

/**
 * COPY 兜底同样失败时的文案：带出 COPY 的真实原因。
 *
 * @param moveCode MOVE 的方法级不支持状态（405 / 501）
 * @param copyFailure COPY 抛出的真实异常（网络 / 认证 / 锁定 / 配额…）
 */
internal fun copyFallbackFailure(moveCode: Int, copyFailure: Throwable): String {
    val reason = (copyFailure as? VfsException)?.message
        ?.takeIf { it.isNotBlank() }
        ?: copyFailure.message?.takeIf { it.isNotBlank() }
        ?: copyFailure.javaClass.simpleName
    return "保存失败：服务器不支持 MOVE（HTTP $moveCode），改用 COPY 也失败（$reason）"
}
