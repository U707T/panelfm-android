package com.u707t.panelfm.core.vfs

/**
 * 服务端批量操作（目录 `MOVE` / `COPY`）的进度汇。
 *
 * 背景：`rename` / `serverSideCopy` 的签名被所有后端共用，加不了 `onProgress` 参数；
 * 而 S3 上一个目录改名可能涉及上千个 `CopyObject`，没有进度的话任务面板在几分钟里
 * 完全不动（用户以为卡死）。支持的后端通过 [VirtualFileSystem.setBulkProgress] 接收汇，
 * 在内部按对象逐个回调。
 *
 * 约定：
 *  - [done] 是**已完成对象数**（单调递增）；
 *  - [total] 是**对象总数**，未知时传 `-1`（多页枚举时不想为了一个数字把整棵子树多扫一遍）；
 *  - 回调在协议自己的 dispatcher 上串行触发，**节流由调用方负责**（本仓传输层用 ~10Hz）；
 *  - 回调抛异常不会影响传输本身（后端会吞掉）。
 */
fun interface BulkProgressSink {
    fun onProgress(done: Int, total: Int)
}

/**
 * [VirtualFileSystem.setBulkProgress] 返回的撤销句柄：**只撤销自己那一份**。
 *
 * 为什么需要它：`VirtualFileSystem` 实例是**会话级共享**的（`SessionLocator` → `registry.peek`），
 * 引擎 `maxConcurrent = 2` 时同一连接上可能有两个任务在跑服务端快路径。若用「覆盖 / 置空」的
 * 单一槽位，先结束者的收尾会把另一个任务的汇清掉（进度中途中断或串台）。
 * 所以后端维护一个汇的集合，注册返回句柄，任务在 `finally` 里 `close()` 撤销自己那份。
 *
 * 实现要求：`close()` 必须**幂等**且不抛异常。
 */
fun interface BulkProgressHandle : AutoCloseable {
    override fun close()
}
