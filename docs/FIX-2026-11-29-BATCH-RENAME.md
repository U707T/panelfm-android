# 批量重命名：闪退与「改不动」的定位与修复（v2.6.1，2026-11-29）

> 反馈：**「无法批量重命名」+「多选文件重命名会闪退」**。
> 结论：多选重命名是**唯一**一条「整段执行跑在界面协程里」的写操作，也是唯一一条
> 「计划在组合期算、执行在 UI 协程跑」的批量操作 —— 两个崩溃面都出在这条链路上；
> 同时它缺了单条重命名早就有的名称校验，并且用「目标不存在」硬预检把**轮转改名**整批拒掉。

## 1. 闪退（🔴）

### 1.1 执行段跑在界面协程里

旧实现（`BrowserDialogHost` 的 `batchRenameFor` 分支）：

```kotlin
onConfirm = { expression, find, replace, useRegex ->
    scope.launch {                       // scope = rememberCoroutineScope()
        container.prefs.addInputHistory(...)      // DataStore 写
        ...                                       // 逐项 stat / rename
        controller.refreshAll()
    }
}
```

`scope` 是 `rememberCoroutineScope()`，**不经过** `AppContainer.scope` 的
`CoroutineExceptionHandler`（v2.0.19 的崩溃兜底只挂在那一个 scope 上）。也就是说：

- DataStore 写历史失败（磁盘满、`preferences_pb` 写坏、并发写拒绝）→ 未捕获异常 → 主线程默认处理器 → **整个 App 退出**；
- `vfs.stat` / `vfs.rename` 之外的任何一步（`locator.find`、`prefs`、`refreshAll`）抛出非 `VfsException` → 同上；
- 逐项 `stat` + 逐项 `rename` 是 N×2 次串行 I/O，没有任何进度与取消入口，慢盘上就是「点了没反应」。

**修复**：执行整段移进 `BrowserController.renameBatch()`，走 `launchBusy`（进度条 / 取消 /
`try-catch` 兜底）；界面协程只保留「算计划」这一件纯计算。历史写入各自 `runCatching`
（与搜索历史的处置一致：历史是顺手记一下，失败不能连累主操作）。

### 1.2 计划在组合期计算，且没有异常兜底

对话框里的 `hasConflict` / `preview` 每次重组都会重算全部条目的新名字。`newName()` 里的
`{T}`（修改时间）当时**无条件**格式化 —— `lastModified` 来自 VFS，SMB / FTP / S3 都可能给出
荒谬时间戳，一次 `DateTimeException` 在组合期抛出就是界面崩掉（不是「重命名失败」，是闪退）。

**修复**：`timeText()` 包 `runCatching`（失败退回原始毫秒数）；计划、预览、重名检测合成
**一次**计算（`BatchRename.plan` 同时产出 `entries / unchanged / invalid / preview`），
正则只编译一次，`{N}` 序号加法防溢出（`{2147483647}` + 序号原本会绕成负数）。

## 2. 「无法批量重命名」

### 2.1 轮转改名被整批拒绝（🟡）

旧实现逐个「源 → 目标」直改，并且执行前要求**每个目标都不存在**。于是：

| 场景 | 目标 | 结果 |
|---|---|---|
| `1.txt → 2.txt`、`2.txt → 3.txt`（序号重排） | `2.txt` / `3.txt` 正是本批的源 | 「未执行：2 个目标已存在」，整批不动 |
| 两首歌换顺序 / 交换名字 | 同上 | 同上 |

**修复**：两步法 —— 先把本批所有源改成唯一临时名 `.panelfm-rename-<时间戳>-<序号>`，
再落到目标名；预检时**本批自己的源不算占用**（`BatchRename.occupiedTargets`）。
中途失败 / 取消按 `NonCancellable` 回滚临时名，不留幽灵文件，也不做「半套再报一个分数」。

### 2.2 默认表达式没有出口，非法名静默丢弃（🟡）

- 默认表达式 `{P}{S}` = 原名。旧实现照样让「执行」可点，点完只得到一句「没有需要改名的项」，
  分不清是表达式没写对还是被静默跳过。
- 批量入口**完全不校验**目标名：表达式写 `../x` 能把文件挪出当前目录、`a/b` 会在中间建目录
  （单条重命名一直有 `isValidChildName`，批量这条路绕过了它）。

**修复**：`plan` 把「名字没变 / 名字不合法」分开记（`unchanged` / `invalid(reason)`），
对话框逐行标注原因、执行按钮在「会产生重复目标 / 有非法名 / 没有任何改变」时禁用并说明理由；
`invalidNameReason()` 拦下 `/`、`\`、空字符、`.`、`..`、空名、超长名。

### 2.3 压缩包内多选只改一项（🟡）

入口分流旧逻辑**先判压缩包**：

```kotlin
when {
    focused.uri.scheme == "archive" -> archiveRename = item   // 只改长按的那一项
    picked.size > 1 -> batchRenameFor = picked
    ...
}
```

多选优先于压缩包判断才对。且压缩包内批量改名必须**整包一次重写**
（`ZipEditor.rewrite(rename = …)`）—— `ArchiveVfs` 每次 rename 都会重写整个包，逐个改名等于
把压缩包重写 N 次。

**修复**：`renameDispatchFor()` 成为三个入口（顶栏动作条 / 长按菜单 / 多选底栏）唯一的判定，
顺序为「多选 → 包内单选 → 普通单选 → 空（什么都不做，绝不 `first()`）」；
压缩包内批量走 `renameBatchInsideArchive()` 的单次 rewrite。

## 3. 涉及文件

| 文件 | 改动 |
|---|---|
| `ui/browser/BatchRename.kt` | `Plan` / `Invalid` / `PreviewRow`、`invalidNameReason`、`occupiedTargets`、`tempName`、`timeText` 兜底；对话框改用一份计划 + 阻断原因 |
| `ui/browser/BrowserControllerFileOps.kt` | 新增 `renameBatch()`（两步法 + `launchBusy` + 回滚）、`ParkedTemp` |
| `ui/browser/BrowserControllerArchive.kt` | 新增 `renameBatchInsideArchive()`（整包一次 rewrite）；`refreshArchive` 改 `internal` |
| `ui/browser/BrowserDialogHost.kt` | 执行段移出界面协程；历史写入 `runCatching` |
| `ui/browser/BrowserModels.kt` | `RenameDispatch` / `renameDispatchFor`（纯函数） |
| `ui/browser/BrowserDialogsState.kt` | `startRename()`：三个入口共用 |
| `ui/browser/BrowserMenuSheets.kt` / `BrowserTopBar.kt` | 走统一分流；多选时文案为「批量重命名」 |

## 4. 验证

- 新增/扩充单测（JVM，可离线跑）：
  - `BatchRenameTest`（18 例）：表达式 / `{zN}` / 序号溢出 / 离谱时间戳 / 查找替换 / 正则 /
    非法名 / 默认表达式 → `unchanged` / 压缩包内目标路径 / 轮转占用预检 / 临时名唯一性；
  - `RenameDispatchTest`（5 例）：多选、包内多选（回归点）、包内单选、普通单选、空选择。
- `./gradlew :app:testDebugUnitTest --offline`：**559 例 / 0 失败**；`:app:compileDebugKotlin` 通过。
- 待真机：对话框长列表滚动与键盘遮挡、执行时进度条 / 取消手势、压缩包整包重写的耗时与失败文案。
