package com.u707t.panelfm.ui.preview

// ================================================================================================
// 播放数据源「本轮 open 打开了哪些句柄」的纯逻辑（`MediaTransferHandlesTest` 直接锁）。
//
// 为什么单独抽出来：`VfsDataSource` 有两类句柄 —— 自己的 `VfsReader` 和委托出去的
// `DefaultDataSource`（本地文件在它内部是一个 `RandomAccessFile`）。Media3 会**复用同一个数据源
// 实例**反复 `open()`，所以每次 open 之前都要把上一轮的句柄关掉：
//  - 只关 reader 不关 delegate → 反复 open 同目录的本地文件会漏文件句柄；
//  - 不看「这一轮到底打开过谁」就无脑 close 两次 → 对同一个句柄重复 close（部分实现会抛）。
// 这份小状态机把「谁被打开过 / 该关谁 / 关过就清账」写成可测的三行。
// ================================================================================================

/**
 * 本轮 open 打开了哪些句柄。
 *
 * 不变式：`takeForRelease()` 取走之后立刻清零 —— 同一次释放里再取一次必须是「什么都不关」，
 * 重复 open 时每一轮各自关一次。
 */
internal class DataSourceHandles {

    var readerOpen: Boolean = false
        private set

    var delegateOpen: Boolean = false
        private set

    /** 自己打开了 VFS 读取器 */
    fun openedReader() {
        readerOpen = true
    }

    /** 交给了委托数据源（标准 scheme：file / content / http…） */
    fun openedDelegate() {
        delegateOpen = true
    }

    /** 取走本轮要关的句柄并清零；没有 open 过就返回「什么都不关」。 */
    fun takeForRelease(): HandlesToClose {
        val snapshot = HandlesToClose(reader = readerOpen, delegate = delegateOpen)
        readerOpen = false
        delegateOpen = false
        return snapshot
    }
}

/** 释放时需要关哪些句柄。 */
internal data class HandlesToClose(val reader: Boolean, val delegate: Boolean) {
    val any: Boolean get() = reader || delegate
}
