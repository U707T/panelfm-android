package com.u707t.panelfm.ui.preview

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class EpubStartTest {
    private val chapters = listOf("chapter-1", "chapter-2", "chapter-3")

    @Test fun `book ready before saved position never publishes an initial zero progress`() = runTest {
        val saved = CompletableDeferred<EpubStartPosition?>()
        val start = async { loadEpubStart({ chapters }, { saved.await() }, { it.size }) }
        runCurrent()
        // 超过旧实现的 800ms 保存延迟，仍不能创建 WebView 或回写第 1 章 0%。
        advanceTimeBy(1_000)
        assertFalse(start.isCompleted)
        saved.complete(EpubStartPosition(index = 0, fraction = 0.65f))
        val ready = start.await()
        assertEquals(chapters, ready.content)
        assertEquals(EpubStartPosition(0, 0.65f), ready.position)
    }

    @Test fun `position ready before book waits for chapter count`() = runTest {
        val book = CompletableDeferred<List<String>>()
        val start = async { loadEpubStart({ book.await() }, { EpubStartPosition(2, 0.4f) }, { it.size }) }
        runCurrent()
        assertFalse(start.isCompleted)
        book.complete(chapters)
        assertEquals(EpubStartPosition(2, 0.4f), start.await().position)
    }

    @Test fun `no saved position is a completed load at the beginning`() = runTest {
        assertEquals(EpubStartPosition(), loadEpubStart({ chapters }, { null }, { it.size }).position)
    }

    @Test fun `replaced book with fewer chapters rejects stale saved index`() = runTest {
        for (index in listOf(-1, 3, Int.MAX_VALUE)) {
            assertEquals(EpubStartPosition(), loadEpubStart({ chapters }, { EpubStartPosition(index, 0.8f) }, { it.size }).position)
        }
    }

    @Test fun `restored fraction stays finite and inside the chapter`() = runTest {
        for ((saved, expected) in listOf(Float.NaN to 0f, Float.POSITIVE_INFINITY to 0f, -1f to 0f, 2f to 1f)) {
            assertEquals(EpubStartPosition(1, expected), loadEpubStart({ chapters }, { EpubStartPosition(1, saved) }, { it.size }).position)
        }
    }

    @Test fun `leaving reader cancels pending position load`() = runTest {
        var cancelled = false
        val start = async {
            loadEpubStart({ chapters }, {
                try { awaitCancellation() } finally { cancelled = true }
            }, { it.size })
        }
        runCurrent()
        start.cancelAndJoin()
        assertTrue(cancelled)
        assertTrue(start.isCancelled)
    }

    @Test fun `failed book load cancels the concurrent position read`() = runTest {
        val reading = CompletableDeferred<Unit>()
        var cancelled = false
        val failure = runCatching {
            loadEpubStart<List<String>>(
                loadContent = { reading.await(); throw IOException("invalid book") },
                loadPosition = {
                    reading.complete(Unit)
                    try { awaitCancellation() } finally { cancelled = true }
                },
                chapterCount = { it.size },
            )
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertTrue(cancelled)
    }
}
