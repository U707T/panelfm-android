# 批量重命名「仍然闪退」：改动审计与收敛（v2.6.2，2026-11-29）

> 反馈：v2.6.1 之后**多选文件重命名仍然闪退**。
> 结论：v2.6.1 修掉了「执行段跑在界面协程里」这一条，但**没有取证手段**，
> 而且它自己引入了两处新问题（组合期 O(n) 计算、执行入口丢掉了重名/非法名校验）。
> 本次先补取证（崩溃日志保存到文件），再逐条审计 v2.6.1 的 diff 和周边链路。

## 0. 先解决「拿不到堆栈」

沙箱没有设备、`adb` 起不来（qemu 不支持 server listen），release 包也没有 logcat ——
所以**必须先让 App 自己把堆栈留到文件里**，否则每一轮都只能靠猜。

- `core/common/CrashLog`：`Thread.setDefaultUncaughtExceptionHandler` → 写
  `cache/logs/crash-<时间>-<来源>.txt`，最多 5 条，单条上限 120 K 字符；
  写完后**链式交回原处理器**，不静默吞崩溃。
- `AppContainer.crashGuard`（应用级协程作用域）也往同一处落盘：这类异常以前只进
  `Logx`，release 的 `minLevel=WARN` 之后用户侧完全看不到。
- 入口：设置 → 关于 → 崩溃日志（可查看 / 复制 / 清空）。
- `BuildInfo`：`core:common` 不依赖 app 的 `BuildConfig`，由 `PanelApp` 注入版本号。

## 1. 审计 v2.6.1 的 diff

### 🔴 1.1 执行入口丢失「重名 / 非法名」校验（本次修复）

v2.6.1 把校验做进了对话框的按钮状态：

```kotlin
val blocked = regexError || duplicates.isNotEmpty() || badNames.isNotEmpty() || nothingToDo
TextButton(enabled = !blocked, …)
```

但执行段自己**没有再查一遍**（v2.6.0 之前是有的：「执行入口也检查计划内重名，不能只依靠
对话框的按钮状态」）。只要有任何一条绕过按钮的路径（状态竞争、后续新增入口），
两个源改成同一个名字时**后一项会覆盖前一项的文件** —— 这是数据损坏，不只是功能问题。

**修复**：`BrowserController.renameBatch` 开头重新校验 `invalid` / `duplicateTargets`，
不合法就整批不执行并列出名字。

### 🟡 1.2 组合期算全量计划：卡死 → 被系统杀掉（本次修复）

```kotlin
val plan = remember(items, expression, find, replace, useRegex) {
    BatchRename.plan(items, expression, find, replace, useRegex)   // O(n)：n = 选中项数
}
```

`plan()` 对**每个**选中项跑一次表达式替换（用正则时还要 n 次匹配），而且这段在
**组合期**（主线程）跑：选中几百个文件时，每敲一个字就是一次全量重算。
主线程被占满 → 输入法 / 组合卡住 → Android 判 ANR → 杀进程。
**用户看到的就是「闪退」**，而且和文件数量正相关 —— 单选改名从来不闪，多选才闪。

**修复**：
- 组合期只算前 8 行预览（`previewRows`，成本 O(8)，与选择集大小无关）；
- 全量校验（重名 / 非法名）放到 `LaunchedEffect` + `Dispatchers.Default`，并 `runCatching`
  —— 组合作用域里的异常没有可捕获的边界，抛出来就是闪退；
- 计算中不拦人（否则打字时按钮一直闪），算完才按结果禁用。

### 🟡 1.3 点「执行」时又算了一遍全量计划（本次修复）

对话框只把 4 个字符串回传，`BrowserDialogHost` 里再 `BatchRename.plan(...)` 一次。
大选择集下这是第二次 O(n) 主线程计算。**修复**：`onConfirm` 直接带上已算好的 `Plan`。

### 🔵 1.4 回滚 `catch (e: Throwable)` 过宽（本次修复）

`OutOfMemoryError` / `StackOverflowError` 被包成 `VfsException.ProtocolError` 后继续跑，
只会引出二次崩溃。改成只接 `Exception`，`Error` 交回应用级兜底。

## 2. 顺带审计到的其它崩溃点（同批修复）

| 位置 | 问题 | 为什么必崩 |
|---|---|---|
| `BrowserBottomBar`「选择当前目录」 | `ui.pickDirFor!!` 与 `if (ui.pickDirFor != null)` 分两次读 | 确认按钮会先 `pickDirFor = null` 再读它 → NPE（组合期 = 闪退）。改局部 `val` |
| `BrowserDialogHost` 单窗口操作 | `singleWindowOp!!` 同上 | 同上，改局部 `val` |
| `BrowserMenuSheets`「打开方式」 | `picked.first()` | 选择集与列表脱节时 `NoSuchElementException`，改 `firstOrNull()` |
| `PaneView` 定位滚动 | `animateScrollToItem(index.coerceAtLeast(0))` 只有下界 | 列表在 effect 与滚动之间被过滤变短 → `IllegalArgumentException`（组合作用域 = 闪退）。改为夹到 `[0, 上界]` 并 `runCatching` |

## 3. 验证

- `BatchRenameTest`（19 例）：新增「`previewRows` 只算前 limit 项」回归 ——
  这条断言把「每敲一个字的成本是常量」固定下来，防止以后有人把全量 `plan()` 挪回组合期。
- `RenameDispatchTest`（5 例）：多选 / 包内多选 / 包内单选 / 普通单选 / 空选择。
- 全仓 `testDebugUnitTest` 通过；`:app:compileDebugKotlin` 通过。

## 4. 仍然需要真机确认（这是本轮的硬边界）

沙箱里**没有设备也没有模拟器**（`adb` 起不来、Robolectric 在 aarch64 proot 下
`UnsatisfiedLinkError`），所以「闪退」只在代码层面收敛，**无法在这里复现验证**。
下一步请按这个顺序复核：

1. 装 v2.6.2，复现一次「多选 → 重命名」；
2. 若仍闪退：设置 → 关于 → **崩溃日志** → 复制 → 贴回来。
   有了堆栈，下一轮就能直接定位到行，不用再猜。
3. 若不再闪退：顺手验一下大选择集（100+ 项）下在表达式框连续输入是否跟手 ——
   这正是 1.2 修掉的那条路径。
