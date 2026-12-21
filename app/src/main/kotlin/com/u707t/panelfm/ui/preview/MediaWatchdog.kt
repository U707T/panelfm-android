package com.u707t.panelfm.ui.preview

// ================================================================================================
// 播放卡死看门狗（从 MediaScreen 拆出：2026-11-02 第四轮，控制单文件行数）
//  - 判据只看「播放位置有没有前进」，见 MediaPlaybackPolicy.watchdogAction
//  - 每换一次媒体项（装载代数变化）按曲目复位 everAdvanced，见 watchdogNeedsReset
//  - 自救 = 原地 seekTo（不 pause、不改播放意图），用尽才交给状态条
// ================================================================================================

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.delay

/**
 * 卡死看门狗：**只看播放位置有没有前进**。
 *
 * ## 为什么不再看 `isPlaying`、也不看缓冲
 *
 * - `isPlaying` 在抑制态本身就是 false —— 用它当判据等于「用病症诊断病症」；
 * - 缓冲在涨不代表在播（用户报的正是「缓冲在涨、位置不动」）。
 *
 * ## v2.2.3 为什么没修好（事故复盘）
 *
 * 上一版是 `LaunchedEffect(player, playWhenReady)` + 自愈动作 `pause()` → `play()`。
 * 自愈本身会改 `playWhenReady` → **effect 被取消并重启** → 局部变量
 * `retries` / `noProgressMs` 一起清零 → 「最多 3 次」的上限形同虚设，
 * 实际是**每 0.9 秒 pause 一次的死循环**：起播稍慢的视频永远起不来，
 * 而且每次 pause 都会把正在解码的首帧丢掉。这一版：
 *
 *  - effect **只以 player 为 key**，循环里读实时值 —— 任何状态变化都不会重启它；
 *  - 自愈动作是 `seekTo(当前位置)`（[MediaPlaybackPolicy.planStallRecovery]），
 *    **不 pause**、不改播放意图，只让 Media3 丢掉旧 SampleQueue 重读；
 *  - 首帧窗口（[MediaPlaybackPolicy.StallTimeoutMs]）比「已出帧后冻结」窗口
 *    （[MediaPlaybackPolicy.AutoRecoverDelayMs]）宽得多，慢片源不会被误杀。
 *
 * ## 为什么还要「装载代数」
 *
 * 上面两条窗口靠 `everAdvanced` 区分，而 `everAdvanced` 是**一次装载内**的事实。
 * 同一页切到第二首时它仍是 true（第一首出过帧），新曲目就被按 1.2 秒窗口判定 ——
 * 首帧还没解出来已经被 `seekTo` 打断两次。所以循环里每拍比对装载代数，
 * 变了就走 [MediaPlaybackPolicy.resetOnNewLoad]（清 `everAdvanced` / `frozenMs` /
 * `retries` / `stalled`，并把 `lastPosition` 对齐到新曲目）。
 *
 * ## 判据状态为什么是 `WatchdogState` 而不是几个局部变量
 *
 * 局部变量的推进/复位逻辑在 Composable 里**测不到**；现在全部走
 * `MediaPlaybackPolicy` 的纯函数（`resetOnNewLoad` / `idleTick` / `advancedTick` /
 * `frozenTick` / `recoverTick` / `stallTick`），循环只负责读播放器、调函数、发回调。
 *
 * @param loadGeneration 页面在每次 `player.setMediaItem` 之后自增的装载代数；
 *   经 [rememberUpdatedState] 读实时值 —— 它**不能**进 `LaunchedEffect` 的 key，
 *   重启 effect 就等于把 `retries` 清零（v2.2.3 的病根）
 * @param onStalledChange 判定「自救也救不回来」时通知页面弹状态条
 * @param onRetryCountChange 已自救次数（进状态条文案，便于用户截图定位）
 */
@Composable
internal fun MediaStallWatchdog(
    player: ExoPlayer,
    loadGeneration: Long,
    onStalledChange: (Boolean) -> Unit,
    onRetryCountChange: (Int) -> Unit,
) {
    // 循环里读 .value：换曲后立刻生效，且不重启 effect。
    val generationNow = rememberUpdatedState(loadGeneration)
    LaunchedEffect(player) {
        // 起点必须取实时位置：写成 -1 会让第一拍就判成「前进了」，首帧窗口直接失效
        var state = MediaPlaybackPolicy.WatchdogState(
            generation = generationNow.value,
            lastPosition = runCatching { player.currentPosition }.getOrDefault(0L),
        )
        while (true) {
            delay(MediaPlaybackPolicy.WatchdogTickMs)
            val position = runCatching { player.currentPosition }.getOrDefault(0L)
            // 新媒体项装载（换曲 / 上一项 / 播放列表点选）：这一首的判据从零开始。
            // 复位本身是纯函数（resetOnNewLoad），代数没变时它原样返回，这里什么都不做。
            val afterLoad = MediaPlaybackPolicy.resetOnNewLoad(state, generationNow.value, position)
            if (afterLoad != state) {
                if (state.stalled) onStalledChange(false)
                state = afterLoad
                onRetryCountChange(0)
                continue
            }
            val intent = runCatching { player.playWhenReady }.getOrDefault(false)
            val playbackState = runCatching { player.playbackState }.getOrDefault(Player.STATE_IDLE)

            if (!intent || playbackState == Player.STATE_IDLE || playbackState == Player.STATE_ENDED) {
                // 用户自己暂停 / 还没装载 / 播完了：完全不动作（也别弹提示）。
                // 重试预算在这里复位：下一次「用户要求播放」是全新一轮。
                if (state.stalled) onStalledChange(false)
                state = MediaPlaybackPolicy.idleTick(state, position)
                onRetryCountChange(0)
                continue
            }
            if (position != state.lastPosition) {
                if (state.stalled) onStalledChange(false)
                state = MediaPlaybackPolicy.advancedTick(state, position)
                onRetryCountChange(0)
                continue
            }
            state = MediaPlaybackPolicy.frozenTick(state, position)

            val action = MediaPlaybackPolicy.watchdogAction(
                playWhenReady = intent,
                playbackState = playbackState,
                frozenMs = state.frozenMs,
                retries = state.retries,
                everAdvanced = state.everAdvanced,
            )
            if (action.recoverInPlace) {
                state = MediaPlaybackPolicy.recoverTick(state)
                onRetryCountChange(state.retries)
                // 唯一有效的自救：原地重新发起装载。不 pause、不改意图。
                runCatching { player.seekTo(position.coerceAtLeast(0)) }
                continue
            }
            if (action.giveUp != state.stalled) {
                state = MediaPlaybackPolicy.stallTick(state, action.giveUp)
                onStalledChange(action.giveUp)
            }
        }
    }
}
