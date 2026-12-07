# 压缩包内文本 / JSON 格式化闪退修复

反馈（2026-12-07，沿用上一轮设备：Xiaomi 25060RK16C · Android 17 / API 37，2.8.8）：

> 在压缩包里面打开文本 / JSON，点「代码整理 → 格式化代码」，还是**有概率闪退（偶尔）**。
> 设备上有崩溃日志，但当前拿不到日志内容。

本轮只做这一条：先证明/排除几条候选原因，再把编辑器边界上的「闪退」收成可见提示，
并给压缩包内文本更保守的体积口径。**不改架构、不停用压缩包内编辑。**

## 原因

### 1. 主因：`OutOfMemoryError` 从编辑器边界漏出（v2.8.8 只兜住了 `op()`）

v2.8.8 的 `runWholeTextOp` 把计算挪到后台，但 OOM 的 catch 只包住 `op(source, cursorLine)`
这一行。一次整篇操作实际有 5 处大分配：

| # | 分配点 | 旧 `EditorScreen.kt` 位置 | 是否在 catch 内 |
|---|---|---|---|
| 1 | 主线程整篇快照 `ed.text.toString()` | `:284` | ❌ 点击回调，无 catch |
| 2 | CRLF 归一 `before.replace("\r\n", "\n")` | `:292`（`withContext` 内、`try` 外） | ❌ |
| 3 | 格式化输出 `StringBuilder.toString()` | `codeFormatter` 内 | ✅ 被 `runCatching` 吞（见下） |
| 4 | CRLF 还原 `it.replace("\n", "\r\n")` | `:304`（`try` 外） | ❌ |
| 5 | 主线程整篇替换 `target.text.replace(...)` | `:320` | ❌ 协程内无 catch |

而 `OutOfMemoryError` 是 `Error`，**不是** `Exception`：`catch (e: Exception)` 接不住它
（本地实测见「验证」探针：`catchExceptionCaughtOOM=false`）。编辑器侧用的是
`rememberCoroutineScope()`，它**没有** `AppContainer.scope` 上那个
`CoroutineExceptionHandler`（`AppContainer.kt:77-84`），所以 `scope.launch` / `LaunchedEffect`
里漏出的 Error 会一路到主线程默认处理器 → `CrashLog` 落一条 `crash-*-uncaught.txt` →
系统杀掉进程。**这正是「设备上有崩溃日志」的那类退出，也解释了为什么日志看起来与格式化无关。**

打开链路是同一形态：旧 `LaunchedEffect(uri)` 的 `catch (e: Exception)`（`:718`）、大文件确认的
`scope.launch`（`:1035`）、重新加载的 `catch (e: Exception)`（`:460`）都不接 Error；而
「读压缩包条目字节 → 解码字符串 → `setText` 建文档」正是包内文本内存峰值最高的一段。

附带纠正一个容易误判的点：`runCatching {}` 实际会接住 `Throwable`（含 OOM，实测
`runCatching.isFailure=true`）。因此 `CodeFormatter.format` 内部的 `runCatching` 会把 OOM
吞成 `null`，界面显示成「内容不是有效的 JSON」；但堆并没有恢复，后续渲染 / 重组再分配时
可能在**边界之外**抛第二个 OOM —— 崩溃栈看起来与格式化无关，且「偶尔」出现。

### 2. 放大因素：压缩包内文本的内存峰值远高于同大小本地文件

打开 `archive://` 文本时，堆里同时驻留：

1. 压缩包本地副本（远程包先整包下载到 `cache/tmp/archives/`）+ `ZipFile` 句柄与条目索引；
2. 解压出的整篇字节（`readBounded` 的 `ByteArrayOutputStream` 增长期与 `toByteArray()` 各有一次峰值）；
3. 解码后的 `String`；
4. sora 文档的行副本（`setText` 建行索引）。

格式化再叠上：主线程快照、CRLF 归一、格式化输出、CRLF 还原，以及 sora
`Content.replace(startLine,startColumn,endLine,endColumn,text)` 内部「删旧行 + 插新行」的
撤销栈副本与新文档行副本（sora 0.24.6 字节码：`replace → deleteInternal/insertInternal`）。
按 ASCII JSON 粗算，峰值约为 N 字节的 8–12 倍；普通本地文件没有第 1、2 层。

当前档位对压缩包太宽松：普通文件 >64 MB 才拒绝（`EditorFileIo.kt` 的 `OPEN_LIMIT_BYTES`），
20–60 MB 的解压条目会被整篇读进编辑器；格式化输入 4M / 输出 8M 字符对包内同样偏大。
设备虽然 `android:largeHeap="true"`，但上述倍数叠加其他缓存（缩略图 / 播放器 / WebView）后
仍会在「偶尔」的堆状态下 OOM。

### 3. 循环放大器：启动自动恢复**可能**重开压缩包内文件（条件成立，已处理）

`PreviewScreen` 打开任何文件都会写 `lastOpenedPreview`（含 `archive://`，旧 `:94-106`）。
启动恢复（`AppRoot.kt:509-515`）用 `resolveSession(target)` 找 VFS；新进程里压缩包默认没挂载，
`resolveSession` 返回 null → 跳过。**但** `BrowserController` 的「上次路径 / 标签页恢复」会对
archive 路径调用 `container.openArchive(host)`（`BrowserController.kt:222-229`
`restoreReachableUri`）；如果它先于 `AppRoot` 的恢复检查完成，压缩包被挂载、`stat` 成功，
就会自动重开包内文本 —— 1 MB 的「大文本不自动恢复」阈值挡不住常见 JSON。
两个启动协程存在时序竞态，所以不是每次都能重开；一旦重开，就变成
「启动 → 自动打开同一文件 → 再格式化 → 再闪退」的循环。

## 已排除的假设（读代码取证，未硬改）

- **压缩包会话在编辑期间被回收 / close（假设 b）—— 已排除。**
  `AppContainer.kt:243-244`、`:690-692` 明确：被替换的挂载保持存活、不关闭，避免打断后台
  reader；`forgetArchive`（`:771-777`）只把它移出映射、加入 `retiredArchives`，**不 close**。
  `ArchiveVfs.close()` 只在 `connect()` 失败（`ArchiveVfs.kt:230`、`:239-241`）和
  `AppContainer.close()`（`:790-799`）时调用，后者只由 `PanelApp.onTerminate()`（`PanelApp.kt:31`）
  触发，真机进程退出不会走 `onTerminate`。因此编辑器后台读 reader 不会因「会话被回收」抛异常。
  注意：`SessionLocator.find` 每次取**当前**映射，重挂载后编辑器再 `resolveSession` 会拿到新实例；
  压缩包只读、保存本来就走明确失败文案，这不构成崩溃。
- **CRC / `VfsException` 在后台协程里没接住（假设 c 的一半）—— 不成立。**
  CRC 校验失败抛 `VfsException.ProtocolError`（`ArchiveVfs.kt:827-835`），是 `Exception`，
  读取外层 `catch (Exception)` 能收成错误页；真正漏出去的只有 `Error`（本次修的正是它）。
- **格式化结果应用必然崩（假设 d）—— 不成立（普通位置下）。**
  sora `Content.replace` 只对 `null` 文本抛 `IllegalArgumentException`；位置由
  `target.lineCount - 1` / `getColumnCount(lastLine)` 在同一主线程帧内计算，不会越界。
  真实风险是这次替换的分配 OOM（已兜底）。
- **启动恢复每次必然重开 archive 文件（假设 e 的强表述）—— 不成立。**
  新进程 `resolveSession(archive)` 返回 null，不会恢复；只有上面第 3 节的条件竞态路径。
- **`runCatching` 接不住 OOM** —— **说法不成立，实际接得住**（实测探针见下）。它反而更危险：
  吞掉 OOM 后继续跑，可能让崩溃点漂移到边界之外。

## 修改

### 1. `app/src/main/kotlin/com/u707t/panelfm/ui/editor/EditorTextOps.kt`（纯 JVM 可测）

- 压缩包内更保守口径：`ARCHIVE_OPEN_LIMIT_BYTES = 16 MB`、
  `ARCHIVE_WHOLE_TEXT_OP_LIMIT_CHARS = 4M`、`ARCHIVE_FORMAT_INPUT_LIMIT_CHARS = 2M`、
  `ARCHIVE_FORMAT_OUTPUT_LIMIT_CHARS = 4M`，对应
  `wholeTextOpLimitChars/formatInputLimitChars/formatOutputLimitChars/editorReadLimitBytes/
  editorOpenRefusal`。
- `WholeTextOutcome` + `wholeTextOutcome(before, op)`：把 **CRLF 归一 / 计算 / CRLF 还原**
  全部纳入同一个 `try`；取消透传，`OutOfMemoryError → OutOfMemory`，其他 `Throwable → Failed`。
- `runEditorSafe(block): Result<T>`：边界兜底（取消透传，其余 Throwable 收成 failure）。
- 文案函数：`tooLargeText` / `openTooLargeText` / `failureReason` / `editorFailureText` /
  `saveFailureReason` / `editorFailureExtra`。压缩包内的超限与内存不足文案都带
  「建议先把文件解压到本地再编辑 / 再打开」。
- 对应的纯 JVM 回归在 `EditorTextOpsTest`（该文件本来就在
  `.panelfm-tools/run-text-zoom-tests.ps1` 的源文件与 JUnit 列表里，无需改 runner）。

### 2. `app/src/main/kotlin/com/u707t/panelfm/ui/editor/EditorScreen.kt`

- 打开：`LaunchedEffect(uri)`（`:820-874`）收 `Throwable`（取消透传）；打开前按
  `editorOpenRefusal(info.size, inArchive, OPEN_LIMIT_BYTES)` 先拒绝压缩包内 >16 MB；
  `openWhole`（`:252-280`）把「读取 / 解码 / `setText`」的 Throwable 收成错误页文案，
  读取用 `max = readLimitBytes`（包内 16 MB）。
- 整篇操作：`runWholeTextOp`（`:326-410`）三段全兜 —— 主线程快照、后台 `wholeTextOutcome`、
  主线程 `Content.replace`；协程再加 `catch (Throwable)` 兜底（`CancellationException` 透传）。
- `pushText`（`:205-230`）返回失败原因并兜 `setText` 的 OOM；`AndroidView.update` 里的
  `setText`（`:1010-1028`）失败时 `post` 到下一个主线程消息再写 Compose 状态。
- 保存 / 重载 / 校验 / 换行符转换 / 文档操作：`requestSave` 快照（`:493`）、`reload`
  （`:540-584`）、`launchDocumentOperation`（`:468-492`）、`VALIDATE`（`:765-806`）、
  `applyEol`（`:418-458`）都收 `Throwable`；`reload` 通过 `openWhole(blocked = ...)` 保持
  「读取完成、灌入前再判修订号」的既有语义。
- 格式化（`:734-758`）：先按 `formatInputLimitChars(inArchive)` 拒绝（包内 2M 字符），
  给「先解压 / 查找替换」的出路，不再把预算失败说成「JSON 无效」；输出预算用
  `formatOutputLimitChars(inArchive)`。
- 边界失败统一 `CrashLog.record("editor", ..., extra = editorFailureExtra(op, chars, inArchive, fileSize))`
  （`:129-140`）：新增的 `crash-*-editor.txt` 里有 `附加 op=... chars=... archive=... fileSize=...`，
  日志格式本身未改。

### 3. `app/src/main/kotlin/com/u707t/panelfm/ui/editor/EditorFileIo.kt`

- `saveText` 的 `catch (e: Exception)` 改为「`CancellationException` 透传 + `Throwable` 收成
  `SaveOutcome(ok=false, error=saveFailureReason(...))`」。整篇编码 / 写盘的 OOM 不再闪退。

### 4. `PreviewResumePolicy.kt` + `PreviewScreen.kt`（启动恢复）

- 新增 `resumeBlockedForScheme(scheme)`（`PreviewResumePolicy.kt:57`）：`archive://` 不做自动恢复。
- `PreviewScreen` 对压缩包内文件**不写** `lastOpenedPreview`、不落加载租约（`:94-100`）：
  不再自动重开包内文件，避免崩溃后重启循环；用户仍可从列表手动打开。

### 5. 测试

- `EditorTextOpsTest`：+8 项（压缩包上限关系、包内打开拒绝边界、打开拒绝选口径、
  包内超限文案、`wholeTextOutcome` 的 OOM/普通异常/CRLF 分类、内存不足文案、
  `editorFailureExtra`、`runEditorSafe` 的 Error 兜底与取消透传）。
- `PreviewResumePolicyTest`：+1 项（archive 不自动恢复、其他 scheme 不受影响）。

两个测试文件（`EditorTextOpsTest.kt` / `PreviewResumePolicyTest.kt`）与两个被测源文件都已在
`.panelfm-tools/run-text-zoom-tests.ps1` 的源文件 / JUnit 列表里，本次只在原文件内扩展用例，
**不需要改 runner 列表**；runner 已按要求重跑通过（见下）。

## 本地验证

命令与结果（工作区根目录；本机无 Android SDK，只有纯 JVM / PSI）：

```powershell
pwsh -File .panelfm-tools/run-text-zoom-tests.ps1
pwsh -File .panelfm-tools/run-preview-crash-tests.ps1
pwsh -File .panelfm-tools/check-changed-kotlin-syntax.ps1
```

- `run-text-zoom-tests.ps1`：**54 项通过**（原 45；+8 整篇操作边界、+1 恢复策略），
  日志 `.panelfm-tools/runs/text-zoom-27ee0f98e7334b3b9e6f75e390cba34e/results.txt`。
  分布：图片几何 16 / 格式化 12 / 整篇操作 12 / 恢复策略 14。
- `run-preview-crash-tests.ps1`：**55 项通过**（原 54；+1 archive 不自动恢复），
  日志 `.panelfm-tools/runs/preview-crash-a3f11671ec694f05a777aeac09582d56/results.txt`。
- `check-changed-kotlin-syntax.ps1`：**11 个改动/新增 Kotlin 文件，0 语法错误**
  （含其他并行智能体正在改的文件；本任务涉及 7 个），日志
  `.panelfm-tools/runs/syntax-9d8e685e1e4e49b090bed36d20804af1/syntax.txt`。
- 新增用例明确锁住「内存不足 / 超限路径返回错误而不是抛出」：
  `wholeTextOutcome(...){ throw OutOfMemoryError(...) } is WholeTextOutcome.OutOfMemory`、
  `runEditorSafe { throw OutOfMemoryError(...) }.isFailure`、`CancellationException` 仍透传。
- Error 语义的本地实测（独立 JVM 探针，真实 kotlinx-coroutines 1.11.0）：
  `runCatching.isFailure=true`（接住 OOM）、`catchExceptionCaughtOOM=false`
  （`catch (Exception)` 接不住 OOM）、`CoroutineExceptionHandler` 只在对应协程上下文生效。
  日志 `.panelfm-tools/runs/probe-oom-b21e1b965bee425398ee2451b7d93835/results.txt`。
- 上述测试编译并运行真实 JVM 生产代码（口径 / 文案 / OOM 分类 / 恢复策略），不使用 Android 桩；
  **没有**执行 Compose 真实调度、Android 编译或设备测试。

## 待真机验收

1. 压缩包内 5 / 10 / 15 MB JSON：能打开；点「格式化代码」应完成，或明确提示「超过处理上限 /
   内存不足，建议先解压」，**不再整应用闪退**。
2. 压缩包内 > 16 MB 文本 / JSON：应直接提示先解压到本地再打开，不进入编辑器、不长时间卡住。
3. 包内 2–4M 字符 JSON 点格式化：应提示「超过格式化输入上限」并建议解压 / 查找替换，
   不再显示「内容不是有效的 JSON」。
4. 打开 / 格式化期间旋转屏幕、切后台再回来、连点格式化：不崩，不残留「正在处理」状态。
5. 压缩包只读文件保存：应提示「压缩包是只读的」；大文本保存（UTF-16 / GBK）不崩。
6. 强杀进程后重启：不再自动回到压缩包内文件；本地大文本仍按 1 MB 阈值跳过恢复。
7. 覆盖安装升级后观察一次：旧版本写下的 archive 恢复记录理论上仍可能触发一次条件恢复（见边界）；
   如果发生，请记录日志并后续在升级迁移里清掉。

## 边界与未做

- **当前拿不到用户崩溃日志，本修复没有「现场堆栈」确认。** 结论来自代码路径取证 + 本地 JVM
  实测（`Exception`/`Error` 语义、协程 handler 生效范围、`runCatching` 行为）。下次定位请让用户：
  设置 → 关于 → 崩溃日志，优先看
  - `crash-*-uncaught.txt`：进程级未捕获异常，栈顶应是 `java.lang.OutOfMemoryError`
    或 sora / Compose 的分配处；
  - 本次新增的 `crash-*-editor.txt`：来源 `editor`，`附加` 行有
    `op=... chars=... archive=... fileSize=...`，可直接看出是哪个操作、多大的文件。
  若 uncaught OOM 不在 editor 边界，说明 OOM 发生在边界之外（渲染 / 重组），或
  `CodeFormatter.format` 内部 `runCatching` 吞掉 OOM 后又在别处分配失败。
- `CodeFormatter.format` 的 `runCatching` 仍会吞掉 OOM（`core/common/CodeFormatter.kt:33-39`，
  不在本次允许改动范围）：极端内存下「格式化失败：内容不是有效的 JSON」仍可能出现。
  下一轮建议：让 `CodeFormatter` 对 `OutOfMemoryError` 不上吞，交由编辑器边界给「内存不足」。
- 压缩包挂载的既有取舍未改：被替换的挂载刻意不 close（防打断后台 reader），只在进程退出释放；
  长时间内反复重挂载同一个包（源文件不断变化 / 重输口令）会累积句柄与索引内存。这属于既有设计，
  本次不动，以免引入 reader 中断。
- 普通文件打开上限（64 MB）与整篇操作上限（8M 字符）**未改**；压缩包内上限是额外收紧，不是替代。
- 未做：分段装载 / 虚拟化编辑器；把 sora 文档重建挪到后台（sora 文档非线程安全，整篇替换
  必须在主线程，这是库约束）。
- 真机与 Android 编译未跑（本机无 SDK）；CI 的 `compileDebugKotlin` / `testDebugUnitTest`
  仍是这些 App 层改动的唯一类型检查，随后仍需真机验收。
