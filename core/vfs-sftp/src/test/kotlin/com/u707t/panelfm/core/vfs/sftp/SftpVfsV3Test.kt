package com.u707t.panelfm.core.vfs.sftp

import org.apache.sshd.sftp.common.SftpConstants

/**
 * **v3 回归**（审计 🔴 生产级）：把 [SftpVfsTest] 的全链路用例（建目录 → 上传 → 下载 →
 * 重命名 → 删除、断点续传、随机读…）在 **SFTP v3** 服务端上再跑一遍。
 *
 * 为什么必须单独跑：MINA 在 `version < SFTP_V5` 时对 `SftpClient.CopyMode.Overwrite` 是
 * **本地直接抛** `UnsupportedOperationException("copy options can not be used with this SFTP
 * version")`，请求根本不会发出去。而 OpenSSH 全线只有 v3 —— 旧实现（写死 Overwrite）在真机上
 * 导致上传 / 编辑器保存 / `writeFileAtomically` / touch **全部失败**，而仓库单测起的正是
 * MINA 默认的 v6，所以一直没被发现。
 */
class SftpVfsV3Test : SftpVfsTest() {
    override val serverVersion: Int = SftpConstants.SFTP_V3
}
