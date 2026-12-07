package com.u707t.panelfm.ui.preview

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

internal data class EpubStartPosition(val index: Int = 0, val fraction: Float = 0f)
internal data class EpubStart<T>(val content: T, val position: EpubStartPosition)

/** 两个异步源都完成后才允许创建首个 WebView 和开始保存进度，包括「没有记忆」的情况。 */
internal suspend fun <T> loadEpubStart(
    loadContent: suspend () -> T,
    loadPosition: suspend () -> EpubStartPosition?,
    chapterCount: (T) -> Int,
): EpubStart<T> = coroutineScope {
    val savedPosition = async { loadPosition() }
    val content = loadContent()
    val saved = savedPosition.await()
    val position = if (saved != null && saved.index in 0 until chapterCount(content)) {
        saved.copy(fraction = saved.fraction.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f)
    } else EpubStartPosition()
    EpubStart(content, position)
}
