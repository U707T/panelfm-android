package com.u707t.panelfm.ui.preview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 播放数据源句柄记账的回归（`MediaTransferHandles.kt`）。
 *
 * 要守住的行为：Media3 复用同一实例反复 `open()` 时，**每一轮的句柄都要关、且只关一次**。
 * 旧实现只关自己的 reader、把 `delegated` 置 false 就完事 —— 本地文件走委托数据源
 * （`DefaultDataSource` → `RandomAccessFile`）时会漏文件句柄。
 */
class MediaTransferHandlesTest {

    /** 连续两次委托 open：每次释放都要关一次，且同一次释放里不会重复要求关。 */
    @Test
    fun `连续两次委托 open 每次释放各关一次且不重复`() {
        val handles = DataSourceHandles()
        var delegateCloses = 0

        repeat(2) { round ->
            handles.openedDelegate()
            assertTrue("第 ${round + 1} 轮 open 后应记账为「委托已打开」", handles.delegateOpen)

            val toClose = handles.takeForRelease()
            assertTrue("第 ${round + 1} 轮释放必须关委托句柄", toClose.delegate)
            assertFalse("reader 这轮没打开，不该顺手关它", toClose.reader)
            delegateCloses++

            // 同一次释放里再取一次：必须什么都不关（否则会对同一个句柄 close 两次）
            assertFalse("重复取用不该再要求关", handles.takeForRelease().any)
            assertFalse("取走之后状态要清零", handles.delegateOpen)
        }

        assertEquals("两轮 open 各关一次", 2, delegateCloses)
    }

    @Test
    fun `reader 与委托句柄各自独立记账`() {
        val handles = DataSourceHandles()
        handles.openedReader()
        val onlyReader = handles.takeForRelease()
        assertTrue(onlyReader.reader)
        assertFalse("这一轮没有委托", onlyReader.delegate)

        // 反过来：委托过、但 reader 没开（read() 走委托分支）
        handles.openedDelegate()
        val onlyDelegate = handles.takeForRelease()
        assertFalse(onlyDelegate.reader)
        assertTrue(onlyDelegate.delegate)
    }

    @Test
    fun `没 open 过就什么都不关`() {
        val toClose = DataSourceHandles().takeForRelease()
        assertFalse(toClose.reader)
        assertFalse(toClose.delegate)
        assertFalse(toClose.any)
    }

    /** open 抛异常时不会走到记账 → 释放时不能凭空去 close（那会关掉一个没打开过的句柄）。 */
    @Test
    fun `open 失败未记账时不产生释放动作`() {
        val handles = DataSourceHandles()
        // 模拟：`d.open(dataSpec)` 抛异常，代码没来得及调用 openedDelegate()
        assertFalse(handles.takeForRelease().any)
    }
}
