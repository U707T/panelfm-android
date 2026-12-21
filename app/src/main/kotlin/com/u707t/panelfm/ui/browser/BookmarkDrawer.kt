package com.u707t.panelfm.ui.browser

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.u707t.panelfm.AppContainer
import com.u707t.panelfm.core.ui.DividerPx
import com.u707t.panelfm.core.ui.MtIcon
import com.u707t.panelfm.core.ui.MtVectorIcon
import com.u707t.panelfm.core.vfs.VfsUri
import kotlinx.coroutines.launch

// ================================================================================================
// 书签底部抽屉（MT 原版 `0x7f1107ca`「从底部工具栏上滑即可打开书签」的外壳）。
//
// 与 MT 一致的几件事：
//  - 从底栏上滑拉出，**默认停在半屏**（MT 截图实测 ≈53%），拖标题行可拉到全屏、下拉收起；
//  - 顶部是「最近 / 书签」标签页 + 右侧 ⋮，底部是**一条 1px 分割线 + 居中 ⌄**（点它 = 收起）；
//  - 面板是**直角**贴底的一块（MT 不用圆角底部卡片），背后文件列表压暗，点遮罩 / 返回键关闭。
//
// 内容（列表 / 菜单 / 拖动排序）在 BookmarkPanel.kt，独立书签页复用同一份。
// ================================================================================================

/** 遮罩最大不透明度（MT 截图：背后文件列表明显压暗，但仍能看出内容） */
private const val ScrimMaxAlpha = 0.42f

/** 底部 ⌄ 收起按钮那一行的高度 */
private val FooterHeight = 42.dp

@Composable
fun MtBookmarkDrawer(
    container: AppContainer,
    controller: BrowserController,
    tab: BookmarkTab,
    onTabChange: (BookmarkTab) -> Unit,
    pathOf: (VfsUri) -> String,
    onClose: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val half = BookmarkDrawerAnchor.HALF.fraction
    val full = BookmarkDrawerAnchor.FULL.fraction
    val height = remember { Animatable(0f) }
    /**
     * 拖动中的位移（<0 = 没在拖）。
     *
     * 审计 🔵：旧实现每个 delta 都起一个 `scope.launch { height.snapTo(...) }`，后启动的会把前一个
     * 取消掉 —— 快速拖动时位移被丢掉，面板跟不上手。现在 delta 直接同步累加到普通状态里，
     * 只在松手时把 Animatable 对齐到手的位置再吸附（动画仍走 [Animatable]）。
     */
    var dragFraction by remember { mutableFloatStateOf(-1f) }
    /** 面板当前该显示的比例：拖动中取累积值，否则取动画值。 */
    fun shownFraction(): Float = if (dragFraction >= 0f) dragFraction else height.value
    /** 把手上的位置写回 [Animatable]（同步一次性），再动画到目标；松手吸附 / 收起都复用它。 */
    fun settleTo(target: Float, spec: AnimationSpec<Float> = tween(220), then: () -> Unit = {}) {
        val from = shownFraction()
        scope.launch {
            // 先把 Animatable 对齐到手的位置，**再**清拖动状态：反过来会在松手那一帧
            // 短暂回到拖动前的 height.value（1 帧回退，审计 R6）。
            height.snapTo(from)
            dragFraction = -1f
            height.animateTo(target, spec)
            then()
        }
    }
    /** 收起到 0 再通知宿主移除浮层；拖动中被打断时先对齐到手的位置（见 [settleTo]），避免跳一下。 */
    fun closeNow() {
        settleTo(0f, tween(200)) { onClose() }
    }
    // 抽屉是浮层：返回键先收抽屉（组合顺序在 DualPaneScreen 之后 → 它的 BackHandler 先拿到事件）
    BackHandler { closeNow() }
    LaunchedEffect(Unit) {
        height.animateTo(half, tween(220))
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val totalPx = with(LocalDensity.current) { maxHeight.toPx() }.coerceAtLeast(1f)
        // 拖动回调是 rememberDraggableState（无 key，只建一次）：屏幕高度（旋转 / 分屏）必须走
        // rememberUpdatedState，否则一直用第一次组合时的 px，拖动灵敏度会随分辨率错位。
        val totalPxNow = rememberUpdatedState(totalPx)
        val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

        // ---------------- 遮罩：点一下收起
        Box(
            Modifier
                .fillMaxSize()
                .background(
                    Color.Black.copy(alpha = ScrimMaxAlpha * (shownFraction() / half).coerceIn(0f, 1f))
                )
                // 无涟漪点击区（整屏压暗层）：点击 / 无障碍「点击」都走同一个收起动画
                .clickableNoRipple { closeNow() }
                .semantics { contentDescription = "收起书签" },
        )

        // ---------------- 面板本体（直角贴底）
        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(maxHeight * shownFraction())
                .background(MaterialTheme.colorScheme.surface),
        ) {
            DividerPx()
            BookmarkPanel(
                container = container,
                controller = controller,
                tab = tab,
                onTabChange = onTabChange,
                onOpened = { closeNow() },
                pathOf = pathOf,
                modifier = Modifier.weight(1f),
                // 拖标题行 = 拉高 / 压低抽屉；松手吸附到最近的一档
                headerModifier = Modifier.draggable(
                    state = rememberDraggableState { delta ->
                        // 同步累加（每帧都在主线程回调）：不排队、不互相取消，跟手
                        dragFraction = (shownFraction() - delta / totalPxNow.value).coerceIn(0f, full)
                    },
                    orientation = Orientation.Vertical,
                    onDragStopped = { velocity ->
                        val settled = shownFraction()
                        val target = when {
                            // 快速上滑 = 直接全屏；快速下滑 = 直接收起（MT 的甩动手感）
                            velocity < -900f -> BookmarkDrawerAnchor.FULL
                            velocity > 900f -> BookmarkDrawerAnchor.CLOSE
                            else -> bookmarkDrawerAnchor(settled)
                        }
                        settleTo(target.fraction) {
                            if (target == BookmarkDrawerAnchor.CLOSE) onClose()
                        }
                    },
                ),
            )
            // ---------------- 底部：1px 分割线 + 居中 ⌄（MT 截图里的收起按钮）
            DividerPx()
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(FooterHeight + navBottom),
                contentAlignment = Alignment.TopCenter,
            ) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(FooterHeight)
                        .clickableNoRipple { closeNow() }
                        .semantics {
                            role = Role.Button
                            contentDescription = "收起书签"
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    MtVectorIcon(
                        icon = MtIcon.UNFOLD_DOWN,
                        size = 22.dp,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
