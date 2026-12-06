package com.u707t.panelfm.core.vfs

import java.io.File
import java.nio.file.Files

/**
 * 不跟随符号链接的文件树删除 / 复制（v2.7.6，审计 🔵2）。
 *
 * 为什么必须单独实现：Kotlin 标准库的 `File.deleteRecursively()` / `copyRecursively()`
 * 用 `File.isDirectory` 判断类型，而它**跟随符号链接** —— 删一个「指向目录的链接」会
 * 递归把链接目标里的文件删光。`LocalVfs.delete` 早就在 KDoc 里记录过这个历史事故
 * （「极速删除」显式判断 NOFOLLOW），但回收站 `TrashService` 的跨卷复制 / 删除仍用标准库，
 * 两处语义不一致。这里收敛成唯一实现，`LocalVfs` 与 `TrashService` 共用。
 *
 * 语义：
 *  - 删除：链接只删链接本身，绝不进入链接目标；其余按目录递归。
 *  - 复制：链接按链接复制（不复制目标内容）；普通文件 / 目录照常复制。
 *
 * 纯 JVM（`java.io` / `java.nio`），单测见 `FileTreesTest`。
 */

/** 判断该路径自身是否是符号链接（不跟随）。 */
fun File.isSymlinkNoFollow(): Boolean =
    runCatching { Files.isSymbolicLink(toPath()) }.getOrDefault(false)

/**
 * 不跟随链接的递归删除。
 *
 * @return true = 该路径（含整棵子树）已不存在；false = 有子项删不掉。
 */
fun File.deleteTreeNoFollow(): Boolean {
    if (!isSymlinkNoFollow() && isDirectory) {
        listFiles()?.forEach { child -> if (!child.deleteTreeNoFollow()) return false }
    }
    return delete() || !exists()
}

/**
 * 不跟随链接的递归复制。
 *
 * @param overwrite true = 目标已存在时覆盖（仅对普通文件 / 链接生效；目录总是合并）
 * @return true = 复制完成
 */
fun File.copyTreeNoFollow(dest: File, overwrite: Boolean = false): Boolean {
    if (isSymlinkNoFollow()) {
        return runCatching {
            val linkTarget = Files.readSymbolicLink(toPath())
            if (dest.exists() || dest.isSymlinkNoFollow()) {
                if (!overwrite) return false
                runCatching { Files.deleteIfExists(dest.toPath()) }
            }
            dest.parentFile?.mkdirs()
            Files.createSymbolicLink(dest.toPath(), linkTarget)
            true
        }.getOrDefault(false)
    }
    if (isDirectory) {
        if (!dest.isDirectory && !dest.mkdirs()) return false
        listFiles()?.forEach { child ->
            if (!child.copyTreeNoFollow(File(dest, child.name), overwrite)) return false
        }
        return true
    }
    return runCatching {
        dest.parentFile?.mkdirs()
        if (overwrite) {
            Files.copy(toPath(), dest.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } else {
            Files.copy(toPath(), dest.toPath())
        }
        true
    }.getOrDefault(false)
}
