package com.u707t.panelfm.core.vfs.archive

import org.apache.commons.compress.archivers.zip.ZipArchiveEntry

/**
 * ZIP 条目「加密形态」判定（第 6 批 🟡2，复核后提成共用函数）。
 *
 * 本仓只实现了传统 ZipCrypto；AES（WinZip AES）是**另一套容器格式**，按 ZipCrypto 去解只会在
 * 校验字节处失败，于是被误诊成「口令不正确」。三个信号都表示「不是 ZipCrypto」：
 *  - 压缩方法 99（WinZip AES）；
 *  - extra 字段 0x9901（AES 头，声明了 AES 版本 / 强度 / 实际压缩方法）；
 *  - general purpose bit 6（强加密）。
 *
 * [ArchiveVfs]（读条目 / 口令探测）与 [ZipEditor]（包内写预检）共用同一判据，
 * 否则「只有 bit6 / method 99」的包会在预检放行后由 commons-compress 抛英文异常。
 */
internal fun ZipArchiveEntry.isAesEncrypted(): Boolean =
    method == AES_METHOD ||
        generalPurposeBit.usesStrongEncryption() ||
        extraFields.any { it.headerId.value == AES_EXTRA_ID }

/** ZIP 的 AES 压缩方法号（WinZip AES） */
internal const val AES_METHOD = 99

/** WinZip AES 的 extra 字段头 id */
internal const val AES_EXTRA_ID = 0x9901
