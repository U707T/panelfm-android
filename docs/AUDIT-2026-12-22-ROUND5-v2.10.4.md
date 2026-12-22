# v2.10.4 第五轮：SMB 链接与连接生命周期、APK 签名安全、FTP 上传隔离、页面栈持久化

基线：`ed6a1eb`（v2.10.3 / 169）。目标版本：v2.10.4 / 170。

这轮由 2 个审查单元（SMB 全文、APK 与签名链）驱动，4 个修复单元落地（SMB、APK、FTP+S3 进度、路由栈），
2 个独立复核单元逐条读 diff（含 smbj 0.13.0 字节码核对）并做变异对照，复核意见再驱动一轮返工。口径不变：
**本机没有 Android SDK / 设备，Gradle 构建与运行时行为以 CI 与真机为准。**

## 最重的两条

### 🔴 SMB 递归删除会穿过重解析点，删掉链接目标里的数据

`deleteRecursive` 对每个子项无条件递归；`toMeta` 从不设 `isSymlink`，于是 `FileOperationPlanner` 的「跳过链接」
对 SMB 完全失效。Windows 共享里的 junction / 符号链接会被服务端解析，删父目录时**真实删掉链接指向的内容**
（本地后端为此专门有 `deleteTreeNoFollow`）。

现：`toMeta` 按 `FILE_ATTRIBUTE_REPARSE_POINT` 置 `isSymlink`；删除对链接**不递归**，改用
`FILE_OPEN_REPARSE_POINT` + `deleteOnClose()` 只删链接本身（smbj 的删除确实发生在 close 时，已用字节码核对）；
服务端拒绝该选项时跳过并计数，把「已跳过 N 个链接…；父目录未删掉：<原因>」报给用户（这条汇报此前会被
`rmdir` 的「目录非空」抢先抛出而永远看不到）。

### 🟡 零分包外壳包被「合并 + 重签」成内置测试证书

`direct` 只来自 `universal.apk` 或 ABI 匹配的 `standalones/`，于是「单 APK + OBB」形态的 `.xapk/.apkm`
（APKPure 游戏基本如此）即使零分包也会进 `ApkMerger`（丢掉 `META-INF/*.SF|RSA|DSA|EC|MANIFEST`）+ `sign()`：
内容与源包一致，但**官方签名被换成内置测试证书** → 覆盖安装必然失败，用户得先卸载原应用（存档/OBB 一起没）。
现：无分包、无读不出清单的条目、base 清单可读且非 split-required、无 `uses-split` 时直接取出（产物逐字节一致）。

## SMB（审计 10 条 + 复核 4 条，全部落地）

- 写侧异常归一（`smbWriteFailure` 覆盖 write/ensureOpen/commit；读写共用 `publishStreamFailure`），
  并补上复核发现的真实形态：`SMBRuntimeException(TransportException(...))` 也要解包成 `Network`（否则仍是英文原文且状态不变红）。
- `soTimeout` 从 30 s 改回 0（SMB2 没有心跳，30 秒空闲就会被自家读线程判超时并关连接 —— **SMB 视频暂停 30 秒再续播会直接报错**），
  保留请求级 `withTimeout`；再加 `SO_KEEPALIVE` 兜半开连接。
- 会话/共享失效（`NETWORK_NAME_DELETED` / `USER_SESSION_DELETED` / `NETWORK_SESSION_EXPIRED` / `FILE_CLOSED`）→
  `Network(DISCONNECTED)` + `dropConnection()`，下次操作自动重连；缓存值带「代际」标记，只清这一代，避免关掉别的线程正在用的共享。
- 流失败后**复位句柄**（`SmbStreamHandle`）：一次网络抖动不再让 reader/writer 永久停在坏句柄上；写侧重开用「已写字节」而不是「起始偏移」截断，避免抹掉上一轮数据。
- 常见 NtStatus 补齐（占用/锁冲突 → 明确文案、目录非空 → `Conflict`、不是目录/是目录 → `IllegalArgument`、`NO_SUCH_FILE` → `NotFound`）。
- 递归删除加取消点、进度递增、把 `mutex` 收回到「懒连接 + 共享首开」。
- `setModified` 先读属性再原样回写（`FileBasicInformation` 属性字段没有 DONT_SET，写 0 会清 READONLY/HIDDEN —— 字节码确认）；探测失败时**放弃这次修改**而不是带 0 继续写。
- 管理共享（`C$`/`D$`/`ADMIN$`）默认只读，并给 `smbAllowAdminWrite` 选项（默认 false）开出路；`stat`/`delete` 改用 `probeEntry` 主路径（不再每次整列父目录）。

## APK（审计 6 条）

- 零分包外壳包直接取出（见上）。
- 合并阶段读 base 清单改为**有界读**（4 MB，与 inspect 同预算）：此前 261 KB 的 `.apkm` 能让 `convert` 直接 OOM（清单解压 256 MB）。
- 签名材料 p12 改「tmp + 原子替换」：此前是直接覆盖写，写坏就换证书 → 之前转换安装过的包签名不一致、只能卸载。
- `extractBundleBaseApk` 加同源解压预算（不再能把 `cache/apk` 写满）。
- 签名后用 `ApkSignatures.detect` 自检（必须有 v2；minSdk < 24 时还要有 v1），不合格直接失败。
- `includeFeatureSplits=true` 时在 `ConvertResult.warnings` 里明确「模块资源与组件不会生效」（UI 目前恒 false）。

## FTP / S3 / 页面栈

- **FTP 上传改独立控制连接**：不再整段持有控制锁（上传期间列表/改名不再等锁）；同一目标文件仍独占；两条原有「锁竞争」用例改成**显式占锁**，对 `connect()` 有界等待的保护没有削弱。
  复核抓到并已修 P0：`releaseClient()` 先删占位再判空，导致**非持有者** `abort()` 会清掉别人的占位（第三个写入者能写同一目标）——现在只有持有连接的 writer 才清自己的位。
- **S3 批量进度接线**：新增 `BulkProgressSink` + `setBulkProgress` 返回可撤销句柄（不改 `rename/serverSideCopy` 签名），`TransferTask` 在服务端移动/复制路径 10 Hz 上报，`finally` 只撤销自己那份；单根大目录按对象比例插值，总进度不再全程 0%。
- **页面栈持久化**：`AppRoot` 的栈从 `remember` 改为 `rememberSaveable` + 自定义 Saver（`ArrayList<String>` token，NUL 分隔），改字号/语言/低内存回收后能回到原来的页面；不可恢复的页截断、`ConnectionEdit` 只存 id、恢复后不再叠一层「上次预览」、栈顶同预览不重复 push；载荷含 NUL 的 URI 不保存（否则会被拆段静默指向另一个文件）。

## 复核（2 个单元 + 变异对照）

| 复核发现 | 后果 | 处置 |
|---|---|---|
| FTP `releaseClient()` 先删占位再判空 | **非持有者 abort 清掉别人的占位**（已用探针实证） | 判空在前，只清自己的位 |
| `close()` 里 writer 清理零覆盖 | 删掉三行测试仍全绿 | 补用例（连接被断开、占位被清） |
| 批量进度 sink 挂在共享会话 VFS 上 | 两个任务并发时互相覆盖 sink | 接口改为返回可撤销句柄 + 并发用例 |
| `TransferTask` 批量进度接线零覆盖 | 回退不红 | 补 3 条接线用例（含「非快路径不接」） |
| SMB 流失败不复位句柄、不丢连接 | 一次抖动后 reader/writer 永久坏掉 | `SmbStreamHandle` + 失效即 drop |
| `dropConnection()` 锁外清缓存 | 可能关掉别人正在用的共享 | 代际标记 + 只 remove 命中项 |
| `setModified` 探测失败仍写 0 | 仍会清 READONLY/HIDDEN | 放弃 SET_INFO 并抛可读错误 |
| 跳过链接的汇报被 rmdir 抢先抛出 | 用户只看到「已存在同名项」 | 跳过汇报优先 |
| SMB 真实失败形态是 `SMBRuntimeException` | 测试用的裸 `SocketException` 生产里拿不到 | 解包 cause 链 |
| 路由栈载荷含 NUL | 静默恢复成另一个文件 | 编码侧拒绝 + 解码侧精确段数 |
| 栈截断语义无用例 | `break→continue` 仍全绿 | 补 3 层栈用例（实测能咬住） |

## 本地验证（实际执行）

| 入口 | 结果 |
|---|---|
| `run-all-pure-jvm-tests.ps1` | 25 / 36 / 26 / 7 / 25 全过 |
| `run-recovery-record-tests.ps1` | **110** 项通过 |
| `run-text-zoom-tests.ps1` | **68** 项通过 |
| `run-preview-crash-tests.ps1` | **58** 项通过 |
| `run-ui-pure.ps1` | **37** 项通过 |
| `check-task-record-migration.py` | 6 项 PASS |
| `check-browser-ext-imports.ps1` / `actionlint` | 通过 / exit 0 |
| `check-kotlin-syntax-any.ps1` | 29 个 Kotlin 文件，`syntax errors = 0` |

定向 runner：SMB **81**、归档+APK **194**、S3+SFTP **110**（含 `-CiStub`）、SMB+FTP **58**、传输 **26**、浏览器纯逻辑 **52**；
变异对照 30+ 处（SMB 19、APK 3、FTP/S3 2、路由栈 2、四轮累计更多），关键修复均「回退必红」。

## 未验证 / 已知项

**必须 CI 或真机确认**：`:app:compileDebugKotlin`（`RouteStackCodec`/`AppRoot` 的 Compose 部分、`ApkInfoModel` 的跨模块调用）、
`:app:lintDebug`、`testDebugUnitTest`；真实 SMB 共享上的 junction 删除与 `deleteOnClose`、管理共享只读开关、
半开连接（Wi-Fi 掉线）的恢复；真实 `.xapk`（单 APK + OBB）的 direct 判定；签名材料首次生成时切进程；
FTP 服务器并发连接上限（共享 1 + 每读 1 + 每写 1）。

**已知项**：
- `SmbVfs.kt` 已约 2000 行（本轮 +1300），职责仍连贯但后续应拆（元数据/流/删除/连接各一文件）。
- SMB 半开连接只靠 `SO_KEEPALIVE`（分钟级）+ 请求超时兜底；秒级探活需要应用层 SMB2 ECHO（smbj 0.13 无 idle-keeper）。
- SMB 批量删除仍是「每项列一次父目录」的 O(n²)（已改 `probeEntry` 主路径，但同目录多选仍未批内缓存）。
- 管理共享开关当时只在 core 里（`smbAllowAdminWrite`）；**v3.0.0 已补上连接编辑页的开关**（不是设置页：
  该选项是连接级的，没有全局默认）。
- FTP 多占一条连接（与下载同策略），未做连接池上限与 421 退避。
- 批量进度插值只影响快照展示（结束时由真实记账覆盖，可能小幅回退）。
- `includeFeatureSplits` 的警告在 UI 上只显示 `warnings.firstOrNull()`，有签名告警时看不到（UI 恒传 false，暂不影响用户）。
- `SmbConnectionSlot.isClosed` 无复位；同一实例 `close()` 后不能再 `connect()`（当前靠注册表总是新建实例）。

**用户可见变化**：
- 内置 Web UI 的 SMB 列表会隐藏 junction/符号链接；顶层链接的复制/移动从「静默复制目标内容」变成明确失败「暂不支持传输符号链接」。
- 删除含链接的 SMB 目录时，会明确报「已跳过 N 个链接…；父目录未删掉」。
- 管理共享（`C$`/`D$`/`ADMIN$`）默认只读（v3.0.0 起在连接编辑页的 SMB 段有「允许写入管理共享」开关）。
- 保留文件时间在属性读取失败时改为「放弃修改并提示」，不再静默清掉只读/隐藏标记。
- 零分包的 `.xapk/.apkm` 转换会直接取出 base.apk，保留官方签名（覆盖安装不再失败）。
- 改字号/语言/低内存回收后，回到的是原来的页面（而不是浏览页）。
