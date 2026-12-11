package com.u707t.panelfm.core.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import java.io.IOException

// ================================================================================================
// 设置流的容错层 + 记录串编解码（**纯逻辑，无 Android 依赖**）
//
// 为什么单独成文件：PrefsStore 依赖 DataStore / Context，只有 CI 的 testDebugUnitTest 跑得动；
// 而「读侧 IOException 不能打死整条设置流」「类型换过的键不能连坐整条流」「目录名里带 | 也不能
// 丢排序规则」都只是纯逻辑，抽到这里就能在隔离 JVM 里钉住（见 PrefsRecordsTest）。
// ================================================================================================

/**
 * 读侧容错（审计 🟡1）：DataStore 在读取阶段抛 `IOException`（文件被删 / 不可读 / 存储卸载）时，
 * 旧实现让异常直接穿出 `settings` Flow → 两个收集方静默结束，`settingsReady` 永不 complete
 * （`BrowserController` 的 `await()` 永久挂起，冷启动与标签恢复整段不执行）。
 *
 * 这里改成「报告一次 → 发一份空偏好（= 全部默认值）→ 正常结束」：
 * 单次读取失败只让设置回落默认值，App 仍然可用，下次写设置会重建文件。
 * 非 IO 异常（含取消）照旧向上抛，不改变原有语义。
 */
internal fun <T : Any> Flow<T>.recoverIo(onError: (IOException) -> Unit, fallback: () -> T): Flow<T> =
    catch { e ->
        if (e is IOException) {
            onError(e)
            emit(fallback())
        } else {
            throw e
        }
    }

/**
 * 统一的写入出口（审计 🟡2）：磁盘满 / DataStore 不可写时 `edit {}` 会抛 `IOException`。
 * 旧实现的 `set*` 直连 `edit`，异常一路逃到 Compose 的 `rememberCoroutineScope`
 * → 进程退出，或开关静默弹回（用户以为保存成功）。
 *
 * 只吞 [`IOException`]：它代表「存储不可写」这类**环境**故障，可以降级成「没保存」；
 * `IllegalStateException` / `IllegalArgumentException` 这类是编程错误，报告一次后照旧上抛 ——
 * 把它们也吞掉只会让 bug 变成「设置偶尔不生效」，比崩溃更难查。
 *
 * 取消照旧向上抛：吞掉 `CancellationException` 会让作用域以为自己写完了。
 */
internal inline fun guardWrite(report: (Exception) -> Unit, block: () -> Unit): Boolean = try {
    block()
    true
} catch (e: CancellationException) {
    throw e
} catch (e: IOException) {
    report(e)
    false
} catch (e: Exception) {
    // 编程错误：先记录下来（release 里也有痕迹），再按原样抛给调用方
    report(e)
    throw e
}

/**
 * 类型安全取值（审计 P2-1）：`Preferences.get` 的签名是 `<T> get(key: Key<T>): T?`，**类型擦除**，
 * 编译器会把 `checkcast` 放到**使用点**（`map { }` 里，也就是 `try` 之外）。于是某个键历史上换过类型
 * （如 `editor_fluent_mode` 从布尔改成三态字符串）时，`ClassCastException` 从 `map` 里抛出 →
 * `recoverIo` 在**上游**接不到 → 设置流照旧整条结束、`settingsReady` 照旧永不 complete。
 *
 * `reified` + `as?` 把判定变成运行时的 `instanceof`：类型不符只得到 null（调用方回落默认值），
 * 不抛、不连坐。只加 `inline reified` 但仍写 `as T` 是不够的 —— 那是「会抛的转型」。
 */
internal inline fun <reified T> Any?.prefValueOrNull(): T? = this as? T

/**
 * 「仅应用于此文件夹」排序规则：一行存成 `<目录 key>|<by>|<asc>|<dirs>`。
 *
 * 旧实现读侧 `split('|')` 后要求 `parts.size == 4`：key 是目录 URI，而 Linux / SMB 的目录名
 * 允许 `|` —— 路径里出现一个 `|` 就变成 5 段，规则被整条丢弃，且每次修改都会再写一条
 * 永远读不回来的记录（审计 🟡3）。
 */
internal fun encodeFolderSort(key: String, value: String): String = "$key|$value"

/** 值固定几段（`SortBy|asc|dirs`）——边界靠它从右往左数。 */
private const val FOLDER_SORT_VALUE_SEGMENTS = 3

/**
 * [encodeFolderSort] 的逆。
 *
 * 边界从**右**往左数：[FOLDER_SORT_VALUE_SEGMENTS] 段的值里有 2 个 `|`，再加 1 个 key/value
 * 分隔符 —— 从右数第 3 个 `|` 就是边界。这样目录名里带 `|` 也读得回来
 * （只在第一个 `|` 处切分是**不够**的：那样 key 会被截断、value 变成 `b|NAME|true|true`）。
 *
 * key 为空 / 段数不足（老脏数据）返回 null。
 */
internal fun decodeFolderSort(line: String): Pair<String, String>? {
    var cut = line.length
    repeat(FOLDER_SORT_VALUE_SEGMENTS) {
        cut = line.lastIndexOf('|', cut - 1)
        if (cut <= 0) return null
    }
    return line.substring(0, cut) to line.substring(cut + 1)
}
