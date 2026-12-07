package com.u707t.panelfm.ui.preview

import android.graphics.Typeface
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.u707t.panelfm.core.ui.safeAreaPadding
import com.u707t.panelfm.core.ui.MtScreenTopBar
import com.u707t.panelfm.AppContainer
import com.u707t.panelfm.materializeToCache
import com.u707t.panelfm.core.common.Fmt
import com.u707t.panelfm.core.ui.ErrorState
import com.u707t.panelfm.core.ui.LoadingState
import com.u707t.panelfm.core.vfs.VfsUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 字体预览（M7）：把字体文件落到临时目录 → Typeface → 多字号示例 + 字形网格（BMP 区前若干码位）。
 */
@Composable
fun FontScreen(container: AppContainer, uri: VfsUri, onBack: () -> Unit) {
    var typeface by remember(uri) { mutableStateOf<Typeface?>(null) }
    /** 解析失败原因（F12：旧实现 `getOrNull()` 吞掉异常 → 页面永远停在「解析字体…」） */
    var parseError by remember(uri) { mutableStateOf<String?>(null) }
    var sample by remember { mutableStateOf("PanelFM 字体预览 AaBbCc 0123456789 你好，世界") }
    var sizeText by remember { mutableStateOf("") }
    var page by remember { mutableStateOf(0) }

    LaunchedEffect(uri) {
        val result = withContext(Dispatchers.IO) {
            runCatching {
                // 本地直读；远端复用原子缓存，取消下载不会留下下次误命中的半截字体。
                val local = materializeToCache(
                    container, uri, -1L, subdir = "fonts", prefix = "font",
                    extension = uri.name.substringAfterLast('.', "ttf"),
                )
                Typeface.createFromFile(local) to Fmt.size(local.length())
            }
        }
        result.onSuccess { (font, size) -> typeface = font; sizeText = size }
            .onFailure {
                // 失败必须可见：给「失败态」，而不是继续装「加载中」
                parseError = it.message?.takeIf { m -> m.isNotBlank() } ?: "文件可能已损坏或不是字体格式"
            }
    }

    Column(Modifier.fillMaxSize().safeAreaPadding()) {
        MtScreenTopBar(
            title = uri.name,
            subtitle = sizeText.ifBlank { null },
            onBack = onBack,
        )

        if (parseError != null) {
            ErrorState("字体解析失败：$parseError")
            return@Column
        }
        val tf = typeface
        if (tf == null) {
            LoadingState("解析字体…")
            return@Column
        }

        val family = remember(tf) { FontFamily(tf) }
        LazyVerticalGrid(
            columns = GridCells.Adaptive(64.dp),
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Column(Modifier.padding(12.dp)) {
                    Text("示例文本", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    androidx.compose.foundation.text.BasicTextField(
                        value = sample,
                        onValueChange = { sample = it },
                        singleLine = false,
                        maxLines = 4,
                        textStyle = androidx.compose.ui.text.TextStyle(
                            fontSize = 16.sp,
                            color = MaterialTheme.colorScheme.onSurface,
                        ),
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    )
                    listOf(14, 20, 28, 40).forEach { size ->
                        Text(
                            sample,
                            fontSize = size.sp,
                            fontFamily = family,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                        )
                    }
                }
            }

            item(span = { GridItemSpan(maxLineSpan) }) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text("字形网格", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                    TextButton(enabled = page > 0, onClick = { page -= 1 }) { Text("上一页") }
                    Text("${page + 1}", style = MaterialTheme.typography.labelSmall)
                    TextButton(enabled = page < 0xFFFF / GLYPHS_PER_PAGE, onClick = { page += 1 }) { Text("下一页") }
                }
            }

            val start = page * GLYPHS_PER_PAGE
            items((start until minOf(start + GLYPHS_PER_PAGE, 0x10000)).toList(), key = { it }) { code ->
                Box(
                    Modifier
                        .height(56.dp)
                        .background(Color.Transparent),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        String(Character.toChars(code)),
                        fontSize = 24.sp,
                        fontFamily = family,
                    )
                }
            }
        }
    }
}

private const val GLYPHS_PER_PAGE = 192
