# 全量审计（第一批）+ 状态提示统一（v2.6.0，2026-11-28）

> 范围：`app`（205 文件 / 43,314 行）+ 13 个 `core` 模块（合计 71k 行，403 个 `.kt`）。
> 生命周期：**长期演进项目**（版本号驱动 CI 发版，有回归测试与审计档案）。
> 批量策略：**逐模块分批**（规模远超「一次性全量」阈值）。本文是第一批：
> 状态 / 提示子系统、最近三个版本（v2.5.11–v2.5.13）的改动面、以及能靠扫描定性的跨模块问题。
> **未读 ≠ 已审**：本批没有逐行读的模块列在文末「覆盖缺口」，不要把本文当成全仓已审的证明。

## 模块分诊（证据驱动）

| 模块 | 等级 | 依据 | 本批重点 |
|---|---|---|---|
| `app/open` | 🟢 | 8 文件；策略 / 名字清洗 / 路径规则抽成纯函数且有单测；真实路径 `toRealPath` + 前缀限定 | 本次修 1 处并发上限顺序 |
| `app/ui/browser` | 🟡 | `PaneView` 901 行、`BrowserDialogHost` 774 行；控制器已按职责拆 5 个 extension | 状态提示 + 定位链路 |
| `app/ui/home` | 🟡 | 568 行；自建了一套 Snackbar（与全局宿主重复） | 已并入全局宿主 |
| `app/ui/preview` | 🟡 | `MediaScreen` 978 行 + 拆出的 Chrome/Gestures/Watchdog；播放状态机复杂 | 只看看门狗与 `runBlocking` 边界（合理） |
| `app/tools` | 🟡 | 自实现 HTTP server（远程管理）：能力 token + 真路径限定 + 符号链接拒绝 | 路径穿越 / 授权（通过） |
| `core/transfer` | 🟡 | `TransferTask` 1007 行，取消 / 暂停 / 冲突三态交织；测试厚（含竞态用例） | 取消路径 |
| `core/vfs-archive` | 🟡 | `ArchiveVfs` 1108 行、模块 4630 行；zip/7z/rar 三种后端 + 口令 | 只看路径校验与测试存在性 |
| `core/vfs-s3` | 🟡 | 自实现 SigV4（11 文件 / 1719 行） | 未读 |
| `core/common` | 🟢 | 48 文件 / 4443 行，纯工具 + 单测密集 | 状态时长 / 队列纯函数 |
| `core/ui` | 🟢 | 主题 / 规格 / 手势判定，职责单一 | 新增定位高亮常量 |
| 其余 core（model/data/apk/vfs-api/local/ftp/sftp/smb/webdav） | 🟡 | 体量小、边界清晰；未逐行读 | 未读 |

跨模块观察：**状态提示有两套 UI**（全局宿主 + 首页自建），已合并；**`RemoteHttpServer` 与 `IncomingFileReceiver` 各自实现了一套「路径必须在根内」的判定**，语义一致但未共用 —— 暂不开单（两者输入模型不同），若以后要改判定规则需同时改两处。

## 问题清单

### 🔴 阻断性

本批未发现。

### 🟡 建议修复

1. **状态提示重复文案会永远停在屏幕上**（`ui/AppRoot.kt` + `BrowserController`）
   - 位置：旧 `StatusHost` 用 `LaunchedEffect(message)`（文案当 key）、`consumeStatus()` 无条件 `drop(1)`。
   - 为什么：连续两条一模一样的消息（连点两次复制、批量里同一句「已取消：X」）第一条消费后文案不变 → effect 不重启 → 第二条永远不消失，只能手点「知道了」。
   - 修复：**已修**（v2.6.0）。每条消息带唯一 `StatusMessage.id`，界面按 id 计时；消费也带 id，晚到的计时器 / 点击不会吃掉下一条（`statusQueuePush` / `statusQueueConsume` 纯函数 + `StatusQueueTest`）。

2. **首页自建 Snackbar 与全局宿主并存**（`ui/home/HomeScreen.kt`）
   - 位置：`status` 局部状态 + 4s 计时 + 自己的「知道了」按钮。
   - 为什么：两套提示时长（4s vs 2.6s/6s）、两处维护；且首页这套没有错误类延长。
   - 修复：**已修**（v2.6.0）。统一走 `browser.showStatus(...)`，全 App 一套队列、一套时长。

3. **外部收文件：先取消旧任务、再判并发上限**（`open/IncomingFileReceiver.kt` `handle()`）
   - 位置：旧代码 `pending.forEach { markCancelled() }` → `cancelOutsideLock` → `if (active.size >= MAX_IN_FLIGHT) 报错`。
   - 为什么：`active` 里还有「已取消但卡在 provider 阻塞调用」的条目，新请求会被误判成「接收任务过多」——旧的停了、新的也没收下（两头空）。
   - 修复：**已修**（v2.6.0）。先按「`job.isActive && !operation.cancelled`」判上限，再决定是否顶掉旧请求；批量入口同口径。

4. **`ACTION_VIEW` 与 `ACTION_SEND` 可以同时跑，共用一个 `IncomingState`**（`open/IncomingFileReceiver.kt`）
   - 位置：`handle()` 会取消其它请求；`handleSend()` 不取消、只判上限。
   - 为什么：单文件复制与批量复制并行时，两边都写 `_state`，后写的覆盖前者（进度 / 终态可能丢一个）；`consume()` / 持久化偏好也只按单请求语义清理。
   - 建议：**未修**，需要产品决策 —— 要么「收文件永远单任务（新请求顶掉旧的）」，要么「排队 + 一条条处理」。两种都能收敛状态，但取消语义不同，改之前要先定。当前实际影响有限（用户同时触发两条入口的场景少，且文件本体不会损坏）。
   - 待决条件：确认「分享 3 个大文件进行中又点开另一台文件」时，用户期望哪一批先完成。

5. **`TaskAutoDismissTest.「取消的任务同样在保留期后自动收走」` 对时序敏感**（`core/transfer` 测试）
   - 现象：满载并行跑全仓单测时偶发 10s 超时；单跑 3/3 通过、重跑全仓通过。
   - 判断：**测试稳定性问题**，不是产品缺陷（core:transfer 本批零改动）；若 CI 撞上直接 rerun。
   - 建议：给该用例的等待加「先确认状态已到 Cancelling，再等 Cancelled」或把 10s 提到 20s；不急于本次改。

### 🔵 可选优化

- `ArchiveVfs.kt` 1108 行：单一职责（压缩包 VFS）但把 zip/7z/rar 三个后端与口令、路径编码放在一起。若要继续加格式，建议按后端拆 `ArchiveBackend`（本批未深读，不开正式单）。
- `PaneView` 901 行：已按「手势 / 行 / 滚动条」拆出同包文件，剩余部分主要是组合逻辑，暂不建议再拆。
- 定位高亮的左缘条按物理左侧画（无 RTL 适配）；全 App 无 RTL 文案，暂不需要。

### ✅ 做得好的地方

- `open/ContentPathRules.kt`：外部 document id → 绝对路径的规范化 / 卷内限定 / 可浏览性判定全部是纯函数 + 单测，`..` 逃逸有明确用例。
- `tools/RemoteHttpServer.kt`：能力 token（constant-time 比较）+ `toRealPath()` 前缀限定 + 符号链接逐级拒绝 + 应用私有目录保护，安全边界完整。
- `core/transfer`：取消是「闸门 + checkpoint」一套机制，暂停让出并发位、取消优先于暂停，状态机注释把事故复盘写进了代码。
- 控制器按职责拆 5 个 extension 文件，状态写入统一走 `update / updatePane`，并发纪律写在类头。

## 覆盖缺口（未读，下一批建议）

1. `core/vfs-s3`（SigV4 签名 / 分片）
2. `core/vfs-archive` 的格式后端（zip 读写、7z/rar 只读、口令）
3. `ui/preview`（播放器状态机、PDF / Office / SQLite 预算与取消）
4. `ui/editor`（保存 / 重新加载交错、编码识别）
5. `ui/settings` + `core/data`（DataStore 迁移、并发写）
6. `core/apk`（AXML 补丁、签名方案判定）
