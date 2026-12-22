package com.u707t.panelfm.core.vfs.smb

import com.u707t.panelfm.core.model.ConnectionConfig

data class SmbConfig(
    val host: String,
    val port: Int,
    val domain: String,
    val user: String,
    val password: String?,
    /** 共享名（如 public / media）。为空时根目录给出「请填写共享名」引导；smbj 0.13 无共享枚举 API，不自动列出共享 */
    val defaultShare: String?,
    val timeoutMs: Long,
    /**
     * 是否允许写管理共享（`C$` / `D$` / `ADMIN$`）。
     *
     * 默认 **false**：管理共享一进去就是整个系统盘，误点一次「删除文件夹」就能拆掉服务器
     * （第 5 批 🔵9 的只读护栏）。`D$` 这类纯数据盘确实有写入需求，所以留了连接选项出口：
     * `smbAllowAdminWrite=true`（第 5 批复核 R8）。
     */
    val allowAdminWrite: Boolean = false,
) {
    companion object {
        const val OPT_DOMAIN = "smbDomain"
        const val OPT_SHARE = "smbShare"

        /** 连接选项：允许写管理共享（默认关闭） */
        const val OPT_ALLOW_ADMIN_WRITE = "smbAllowAdminWrite"

        fun from(config: ConnectionConfig, secret: String?, defaultTimeoutMs: Long = 20_000L) = SmbConfig(
            host = config.host,
            port = if (config.port > 0) config.port else 445,
            domain = config.option(OPT_DOMAIN).orEmpty(),
            user = config.user,
            password = secret,
            defaultShare = config.option(OPT_SHARE)?.takeIf { it.isNotBlank() },
            timeoutMs = defaultTimeoutMs,
            allowAdminWrite = optionFlag(config.option(OPT_ALLOW_ADMIN_WRITE)),
        )

        /**
         * 选项解析：`1/true/yes/on`（大小写不敏感）= 打开；其余（含未填）= 关闭。
         *
         * 公开给 app 侧（连接编辑页的复选框回填）直接复用：两处各写一份 token 表，
         * 改了一边另一边会静默不一致，正是「库里写 1、界面显示关闭、保存丢键」的成因。
         */
        fun optionFlag(value: String?): Boolean = when (value?.trim()?.lowercase()) {
            "1", "true", "yes", "on" -> true
            else -> false
        }
    }
}
