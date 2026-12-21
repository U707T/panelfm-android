package com.u707t.panelfm.ui.browser

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.u707t.panelfm.core.ui.HistoryButton
import com.u707t.panelfm.core.vfs.FileMetadata
import com.u707t.panelfm.core.vfs.VfsUri
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 批量重命名（MT 表达式语法）：
 *  - `{P}` 文件名前缀（abc.txt → abc）  · `{S}` 后缀（abc.txt → .txt）
 *  - `{T}` 文件修改时间（yyyyMMdd_HHmmss）
 *  - `{N}` 从 N 递增的序号（如 {1}）  · `{zN}` 补零序号（{z8} → 08、09、10）
 * 默认表达式 `{P}{S}` = 原文件名不变。
 */
object BatchRename {

    private val timeFmt = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")


    /** 临时名前缀：与「交换文件名」同一口径（`.panelfm-*` = 内部临时文件，不参与普通命名）。 */
    private const val TEMP_PREFIX = ".panelfm-rename-"

    /** 真正会执行的一项：源 → 新名字 → 目标 URI。 */
    internal data class Entry(val source: FileMetadata, val newName: String, val target: VfsUri)

    /** 被跳过的非法项：[reason] 直接展示给用户，不再「静默丢掉」。 */
    internal data class Invalid(val source: FileMetadata, val name: String, val reason: String)

    /** 预览行（对话框里最多显示 [PREVIEW_LIMIT] 行）。 */
    internal data class PreviewRow(val old: String, val new: String, val note: String? = null)

    /**
     * 一次批量重命名的完整计划。
     *
     * 为什么要把「没改 / 不合法」单独列出来：旧实现只返回要改的项，用户看到对话框里
     * 8 行预览、按「执行」却只得到一句「没有需要改名的项」—— 分不清是表达式没写对、
     * 还是名字非法被静默跳过。对话框据此直接说清原因，执行入口也在开跑前拦下非法名。
     */
    internal data class Plan(
        val entries: List<Entry> = emptyList(),
        val unchanged: Int = 0,
        val invalid: List<Invalid> = emptyList(),
        val preview: List<PreviewRow> = emptyList(),
        /** 用户在阻断文案下点了「跳过这 N 项并执行」：[invalid] 已清空，条数挪到这里留痕。 */
        val skippedInvalid: Int = 0,
    ) {
        val isEmpty: Boolean get() = entries.isEmpty()
        /**
         * 被跳过的项数（名字没变 + 名字不合法）。
         *
         * 语义**只覆盖这一批没被执行的项**：故意不把 [skippedInvalid] 折进来 ——
         * 那个字段记的是「用户主动跳过、已经不算非法」的项，硬塞进 `skipped` 会让
         * 「另有 N 项未改变」把非法项也算成「本来就不需要改名」。需要合计时用 [skippedTotal]。
         */
        val skipped: Int get() = unchanged + invalid.size

        /** 「不变 / 跳过」合计（仅用于面板文案）；`skipped` 本身保持原语义。 */
        val skippedTotal: Int get() = skipped + skippedInvalid

        /**
         * 剔除非法项后的可执行计划。
         *
         * 执行侧（`renameBatch`）见到非空 [invalid] 就整批拒绝 —— 那是「按钮禁用了但别的入口
         * 还能走到这里」的最后一道闸。用户明确选择「跳过并执行」时，交出去的必须是**已经不含
         * 非法项**的计划，而不是让执行侧去猜「这次允许一部分非法」。
         */
        internal fun acceptInvalid(): Plan =
            if (invalid.isEmpty()) this
            else copy(invalid = emptyList(), skippedInvalid = invalid.size)
    }

    /**
     * MT 0x7f0c0099 的完整语义：先按表达式改名，再做「查找内容 → 替换内容」。
     * 「不使用替换功能请将查找内容留空」（MT 原文）。
     */
    fun newName(
        expression: String,
        item: FileMetadata,
        index: Int,
        find: String = "",
        replace: String = "",
        useRegex: Boolean = false,
    ): String = newName(
        expression = expression,
        item = item,
        index = index,
        find = find,
        replace = replace,
        useRegex = useRegex,
        // 一次性编译（批量里每个文件名都现编译一次正则是纯浪费；非法正则交给下面 runCatching）
        compiledFind = if (useRegex && find.isNotEmpty()) runCatching { Regex(find) }.getOrNull() else null,
    )

    private fun newName(
        expression: String,
        item: FileMetadata,
        index: Int,
        find: String,
        replace: String,
        useRegex: Boolean,
        compiledFind: Regex?,
    ): String {
        val base = newNameByExpression(expression, item, index)
        if (find.isEmpty()) return base
        return runCatching {
            when {
                !useRegex -> base.replace(find, replace)
                compiledFind != null -> compiledFind.replace(base, replace)
                // 正则写错了：保持表达式结果（对话框里已标红，不会让用户以为替换生效了）
                else -> base
            }
        }.getOrDefault(base)
    }

    /**
     * 表达式展开：**单遍左→右扫描**，`{P}/{S}/{T}/{N}/{zN}` 都在同一趟里 append。
     *
     * 为什么必须单遍：旧实现先在表达式上 `replace("{P}", …)` 等，再对**整串（此时已经含
     * 原文件名）**跑一次序号扫描 —— 于是原名里的花括号被当成模板消费：
     *  - `报告{1}.txt` + 表达式 `{P}{S}` 在 index=1 时变成 `报告2.txt`（下标记号吃进了名字）；
     *  - `a{T}.jpg` 的名字被换成时间戳；
     *  - `x{z8}y.txt` 被补零序号改掉。
     * 用户看到的是「表达式就是 {P}{S}，什么都没改，名字却变了」。单遍扫描后，**已经 append
     * 进结果的文本永远不会被再次扫描**，原名内容原样保留。
     *
     * MT 文档（0x7f1105bc）：「{zN}：与 {N} 类似，区别是会进行补 0 对齐，例如 {z8} 重命名
     * 会得到 08、09、10、11…」—— 即补零宽度**至少 2 位**。这里故意不用 Regex：Android ICU
     * 会拒绝未转义的 `}`，而 JVM 正则可能放行，让 object 初始化在真机上以
     * ExceptionInInitializerError 失败。括号不完整（`x{1y` / `x}1{y` / `x{z}y`）一律当字面量。
     */
    private fun newNameByExpression(expression: String, item: FileMetadata, index: Int): String {
        val dot = item.name.lastIndexOf('.')
        val prefix = if (dot > 0) item.name.substring(0, dot) else item.name
        val suffix = if (dot > 0) item.name.substring(dot) else ""
        val source = expression.ifBlank { "{P}{S}" }
        val out = StringBuilder(source.length + item.name.length)
        var cursor = 0
        while (cursor < source.length) {
            if (source[cursor] != '{') {
                out.append(source[cursor++])
                continue
            }
            // 名字 / 后缀 / 时间：三者都在这一趟里替换，替换结果不再参与扫描
            if (source.startsWith("{P}", cursor)) {
                out.append(prefix)
                cursor += 3
                continue
            }
            if (source.startsWith("{S}", cursor)) {
                out.append(suffix)
                cursor += 3
                continue
            }
            if (source.startsWith("{T}", cursor)) {
                out.append(timeText(item.lastModified))
                cursor += 3
                continue
            }
            // {N} / {zN}
            var digitStart = cursor + 1
            val zeroPad = digitStart < source.length && source[digitStart] == 'z'
            if (zeroPad) digitStart++
            var end = digitStart
            while (end < source.length && source[end] in '0'..'9') end++
            if (end == digitStart || end >= source.length || source[end] != '}') {
                out.append(source[cursor++])
                continue
            }
            val digits = source.substring(digitStart, end)
            val start = digits.toIntOrNull() ?: 0
            val value = (start.toLong() + index).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val text = value.toString()
            out.append(if (zeroPad) text.padStart(maxOf(2, digits.length), '0') else text)
            cursor = end + 1
        }
        return out.toString()
    }

    /**
     * `{T}` 的文本。
     *
     * 为什么包一层 runCatching：`lastModified` 来自 VFS（SMB / FTP / S3 都可能给出
     * 离谱的时间戳），格式化在**组合期**（对话框预览）也会跑 —— 旧实现没有兜底，
     * 一次 `DateTimeException` 就是整个界面崩掉。这里失败只退回原始毫秒数。
     */
    private fun timeText(lastModified: Long): String {
        val instant = if (lastModified > 0) Instant.ofEpochMilli(lastModified) else Instant.now()
        return runCatching { instant.atZone(ZoneId.systemDefault()).format(timeFmt) }
            .getOrDefault(if (lastModified > 0) lastModified.toString() else "")
    }

    /**
     * 目标文件名能不能安全落盘（null = 可以）。
     *
     * 为什么必须有：单条重命名走 `isValidChildName`，批量入口（表达式 + 查找替换）
     * **原本完全不校验** —— 表达式里写 `../x` 会把文件挪到父目录之外，写 `a/b`
     * 会顺手建出中间目录。批量是「一次动很多个」，更不能让非法名进到写操作里。
     */
    internal fun invalidNameReason(name: String): String? {
        if (name.isEmpty()) return "名字为空"
        if (name.isBlank()) return "名字只有空白字符"
        if (name == "." || name == "..") return "名字不能是 . 或 .."
        if ('/' in name) return "名字不能包含 /"
        if ('\\' in name) return "名字不能包含 \\"
        if (name.any { it == '\u0000' }) return "名字不能包含空字符"
        if (name.length > 255) return "名字超过 255 个字符"
        return null
    }

    fun preview(
        items: List<FileMetadata>,
        expression: String,
        limit: Int = 8,
        find: String = "",
        replace: String = "",
        useRegex: Boolean = false,
    ): List<Pair<String, String>> = items.take(limit).mapIndexed { i, item ->
        item.name to newName(expression, item, i, find, replace, useRegex)
    }

    /**
     * 算出一整批的改名计划（同时产出前 [previewLimit] 行的预览，避免重复计算）。
     *
     * 纯函数：不碰 VFS、不写状态，JVM 单测可直接覆盖（含压缩包 URI 与非法名）。
     */
    internal fun plan(
        items: List<FileMetadata>,
        expression: String,
        find: String = "",
        replace: String = "",
        useRegex: Boolean = false,
        previewLimit: Int = PREVIEW_LIMIT,
    ): Plan {
        val compiledFind = if (useRegex && find.isNotEmpty()) runCatching { Regex(find) }.getOrNull() else null
        val entries = ArrayList<Entry>(items.size)
        val invalid = ArrayList<Invalid>()
        val preview = ArrayList<PreviewRow>(minOf(items.size, previewLimit))
        var unchanged = 0

        items.forEachIndexed { index, item ->
            val name = newName(expression, item, index, find, replace, useRegex, compiledFind)
            val same = name == item.name
            if (same) unchanged++
            val reason = if (same) null else invalidNameReason(name)
            if (preview.size < previewLimit) {
                preview += PreviewRow(item.name, name, reason ?: if (same) "未改变" else null)
            }
            if (same) return@forEachIndexed
            val parent = item.uri.parent
            when {
                parent == null -> invalid += Invalid(item, name, "无法确定所在目录")
                reason != null -> invalid += Invalid(item, name, reason)
                else -> entries += Entry(item, name, parent.child(name))
            }
        }
        return Plan(entries = entries, unchanged = unchanged, invalid = invalid, preview = preview)
    }

    internal fun duplicateTargets(plan: List<Entry>): Set<VfsUri> =
        plan.groupingBy { it.target }.eachCount().filterValues { it > 1 }.keys

    /**
     * 只算前 [limit] 行的预览（**不做全量替换**）。
     *
     * 对话框每敲一个字都会调它：选中几百个文件时，全量 `plan()` 是 O(n) 次字符串替换
     * （用正则时还要 n 次匹配），主线程被占满就是 ANR —— 用户看到的是「闪退」。
     * 预览只需要几行，全量校验交给后台的 [plan]。
     */
    internal fun previewRows(
        items: List<FileMetadata>,
        expression: String,
        find: String,
        replace: String,
        useRegex: Boolean,
        limit: Int = PREVIEW_LIMIT,
    ): List<PreviewRow> = items.take(limit).mapIndexed { index, item ->
        val name = newName(expression, item, index, find, replace, useRegex)
        val same = name == item.name
        PreviewRow(item.name, name, if (same) "未改变" else invalidNameReason(name))
    }

    /**
     * 目标占用预检：返回真正被**别的**文件占着的目标名（空 = 可以整批执行）。
     *
     * 本批自己的源不算占用 —— 两步法会先把它们挪到临时名，`1.txt → 2.txt`、`2.txt → 3.txt`
     * 这类轮转才成立（旧实现把这种合法轮转整批拒掉，`{N}` 序号重排经常撞上）。
     */
    internal suspend fun occupiedTargets(
        entries: List<Entry>,
        exists: suspend (Entry) -> Boolean,
    ): List<String> {
        if (entries.isEmpty()) return emptyList()
        val sources = entries.mapTo(HashSet(entries.size)) { it.source.uri.toString() }
        return entries.mapNotNull { entry ->
            when {
                entry.target.toString() in sources -> null
                exists(entry) -> entry.newName
                else -> null
            }
        }
    }

    fun hasConflict(
        items: List<FileMetadata>,
        expression: String,
        find: String = "",
        replace: String = "",
        useRegex: Boolean = false,
    ): Boolean = duplicateTargets(plan(items, expression, find, replace, useRegex).entries).isNotEmpty()

    /**
     * 两阶段重命名的临时名（同一目录内）。
     *
     * 为什么需要两阶段：一批里「A→B、B→C」这种**轮转**是批量命名最常见的用法
     * （序号重排、给两首歌换顺序）。旧实现逐个直接改，执行前还要求「目标不存在」——
     * 只要目标撞上本批里的另一个源就整批拒绝，用户看到的就是「无法批量重命名」。
     * 先把所有源改成互不冲突的临时名、再改成目标名，轮转就成立了。
     */
    internal fun tempName(index: Int, stamp: Long): String = "$TEMP_PREFIX$stamp-$index"

    /** 对话框预览行数（MT 的预览也是固定几行）。 */
    const val PREVIEW_LIMIT = 8
}

/**
 * 「这份计划是给哪一份输入算的」。
 *
 * 为什么需要它：全量计划在后台协程里算，输入框每敲一个字都会重启它。旧实现用 `plan` +
 * `checking` 两个独立状态，`checking` 落回 false 的那一帧里 `plan` 有可能还是**上一次输入**
 * 的结果 —— 用户按下「执行」拿到的是按旧表达式算出来的新名字（最坏情况：一批文件被改成
 * 自己没想到的名字，而预览看起来是对的）。把「输入键」和计划绑在一起，渲染与提交都只在
 * 键相等时使用计划，其余一律按「正在检查」处理。
 */
internal data class RenamePlanKey(
    val expression: String,
    val find: String,
    val replace: String,
    val useRegex: Boolean,
    val itemCount: Int,
    val firstUri: String?,
)

/** [RenamePlanKey] + 它对应的计划：键相等才交出计划（null = 还没算完，调用方禁用「执行」）。 */
internal data class RenamePlanState(
    val key: RenamePlanKey? = null,
    val plan: BatchRename.Plan? = null,
) {
    fun usableFor(current: RenamePlanKey): BatchRename.Plan? = if (key == current) plan else null
}

@Composable
internal fun BatchRenameDialog(
    items: List<FileMetadata>,
    patternHistory: List<String> = emptyList(),
    findHistory: List<String> = emptyList(),
    replaceHistory: List<String> = emptyList(),
    /**
     * 确认回调。直接带上**已经算好的计划**：
     * 上一版只传 4 个字符串，调用方又重算一遍全量 plan —— 大选择集时这是第二次
     * O(n) 主线程计算（每次按键算一次、点执行再算一次）。
     */
    onConfirm: (expression: String, find: String, replace: String, useRegex: Boolean, plan: BatchRename.Plan) -> Unit,
    onDismiss: () -> Unit,
) {
    var expression by remember { mutableStateOf("{P}{S}") }
    // MT 0x7f0c0099：表达式 + 查找内容 / 替换内容 双列 + ☐ 使用正则表达式查找替换
    var find by remember { mutableStateOf("") }
    var replace by remember { mutableStateOf("") }
    var useRegex by remember { mutableStateOf(false) }
    // F16：打开即聚焦「命名表达式」
    val expressionFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(60)
        runCatching { expressionFocus.requestFocus() }
        keyboard?.show()
    }
    val regexError = useRegex && find.isNotEmpty() &&
        runCatching { Regex(find) }.isFailure
    // 「这份计划属于哪一份输入」：键变了就必须重算，键不相等时一律按「正在检查」处理。
    val planKey = RenamePlanKey(
        expression = expression,
        find = find,
        replace = replace,
        useRegex = useRegex,
        itemCount = items.size,
        firstUri = items.firstOrNull()?.uri?.toString(),
    )
    // 廉价预览（只算前 8 行）：每次按键都重算，成本必须与选择集大小无关
    val cheapPreview = remember(items, planKey) {
        BatchRename.previewRows(items, expression, find, replace, useRegex)
    }
    // 全量计划**不在组合期算**：选中几十上百个文件时，每敲一个字都要对每个文件跑
    // 一次表达式替换（含正则），主线程被占满 → 界面无响应 → 被系统杀掉，
    // 用户看到的就是「闪退」。这里改成异步：先给廉价预览，全量校验在后台完成。
    var planState by remember { mutableStateOf(RenamePlanState()) }
    LaunchedEffect(items, planKey) {
        val computed = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            // 组合作用域里的异常会直接崩掉界面：这里一律兜住，失败降级为「只有预览」
            runCatching { BatchRename.plan(items, expression, find, replace, useRegex) }
                .getOrElse { BatchRename.Plan(preview = cheapPreview) }
        }
        // 一次写入「计划 + 键」：两者分开写会有一帧「新键 + 旧计划」= 正是要修的那一帧错位。
        planState = RenamePlanState(key = planKey, plan = computed)
    }
    // 计划只在与当前输入键相等时可用；否则视为「还在检查」，按钮保持禁用
    val currentPlan = planState.usableFor(planKey)
    val checking = currentPlan == null
    val plan = currentPlan ?: BatchRename.Plan(preview = cheapPreview)
    val duplicates = remember(plan) { BatchRename.duplicateTargets(plan.entries) }
    val badNames = plan.invalid
    val nothingToDo = plan.entries.isEmpty()
    // 计算中也禁用：否则用户能在 plan 还没算完时点「执行」，
    // 那时 entries 还是空的 → 只得到一句「没有需要改名的项」，像功能坏了。
    // 全量校验通常几十毫秒，禁用不会造成可感知的闪烁。
    val blocked = regexError || checking ||
        duplicates.isNotEmpty() || badNames.isNotEmpty() || nothingToDo
    // 一项非法不该封锁整批：只有「非法项」这一条阻断原因时，给「跳过这些项并执行」的入口。
    // 重名 / 正则错 / 还在检查时不给：那几种情况下跳过也得不到正确结果。
    val canSkipInvalid = !checking && !regexError &&
        duplicates.isEmpty() && badNames.isNotEmpty() && plan.entries.isNotEmpty()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("批量重命名（${items.size} 项）") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                // MT `app:recordKey`：表达式 / 查找 / 替换 三处都带历史下拉
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    OutlinedTextField(
                        value = expression,
                        onValueChange = { expression = it },
                        label = { Text("命名表达式") },
                        singleLine = true,
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                            imeAction = androidx.compose.ui.text.input.ImeAction.Done,
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .focusRequester(expressionFocus),
                    )
                    if (patternHistory.isNotEmpty()) HistoryButton(patternHistory) { expression = it }
                }
                Text(
                    "{P} 文件名 · {S} 后缀 · {T} 修改时间 · {N} 从 N 递增 · {zN} 补零序号",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp, bottom = 8.dp),
                )
                // 查找 / 替换（MT：双列并排）
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = find,
                        onValueChange = { find = it },
                        label = { Text("查找内容") },
                        singleLine = true,
                        isError = regexError,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = replace,
                        onValueChange = { replace = it },
                        label = { Text("替换内容") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (findHistory.isNotEmpty()) HistoryButton(findHistory) { find = it }
                    if (replaceHistory.isNotEmpty()) HistoryButton(replaceHistory) { replace = it }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = useRegex, onCheckedChange = { useRegex = it })
                    Text("使用正则表达式查找替换", style = MaterialTheme.typography.bodySmall)
                }
                Text(
                    if (find.isEmpty()) "不使用替换功能请将查找内容留空" else "先按表达式改名，再执行查找替换",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (regexError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                // 实时预览（含「未改变 / 名字不合法」的原因）
                plan.preview.forEach { row ->
                    Text(
                        "${row.old}  →  ${row.new}" + (row.note?.let { "　（$it）" } ?: ""),
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = if (row.note != null && row.note != "未改变") MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        modifier = Modifier.padding(vertical = 1.dp),
                    )
                }
                if (items.size > BatchRename.PREVIEW_LIMIT) {
                    Text(
                        "… 共 ${items.size} 项" + if (plan.skippedTotal > 0) "（其中 ${plan.skippedTotal} 项不变 / 跳过）" else "",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                // ---- 阻断原因：说清「为什么点了没反应」，而不是让用户对着禁用的按钮猜
                val problem = when {
                    regexError -> "正则表达式不合法"
                    checking -> "正在检查这批名字…"
                    duplicates.isNotEmpty() -> buildString {
                        append("表达式会产生重复目标（")
                        append(duplicates.take(3).joinToString("、") { it.name })
                        if (duplicates.size > 3) append(" 等")
                        append("）")
                    }
                    badNames.isNotEmpty() -> buildString {
                        append(badNames.take(2).joinToString("；") { "「${it.source.name}」→ ${it.reason}" })
                        if (badNames.size > 2) append("；另有 ${badNames.size - 2} 项")
                    }
                    nothingToDo && plan.unchanged > 0 ->
                        "这次的表达式 / 查找替换不改变任何文件名（默认 {P}{S} = 原名）"
                    nothingToDo -> "这批里没有可以改名的项"
                    else -> null
                }
                if (problem != null) {
                    Text(
                        problem,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (nothingToDo && badNames.isEmpty() && duplicates.isEmpty() && !regexError) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
                // 一项非法不该把整批判死刑：给出「跳过这 N 项并执行」的显式入口。
                // acceptInvalid() 把非法项从计划里剔除（执行侧见到非空 invalid 会整批拒绝），
                // 用户由此可以「先改能改的」，而不是逐项排查之后再来一次。
                if (canSkipInvalid) {
                    TextButton(
                        onClick = {
                            onConfirm(expression, find, replace, useRegex, plan.acceptInvalid())
                            onDismiss()
                        },
                    ) {
                        Text("跳过这 ${badNames.size} 项并执行（其余 ${plan.entries.size} 项）")
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !blocked,
                onClick = { onConfirm(expression, find, replace, useRegex, plan); onDismiss() },
            ) { Text("执行") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
