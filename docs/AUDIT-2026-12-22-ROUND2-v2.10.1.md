# v2.10.1 第二轮审计：补齐覆盖缺口、修复、复核

基线：`b264c7d`（v2.10.0 / 166）。目标版本：v2.10.1 / 167。

v2.10.0 是一次全仓审计，但仍有**从未逐行读过**的边角（浏览页对话框与小工具、连接/书签/设置深度、外部收文件与前台服务、EPUB 解析层与公共组件）。
本轮 4 个审查单元补齐这些覆盖，再按结论做 8 个修复单元，最后由 3 个独立复核单元逐条读 diff；复核意见又驱动了一轮返工。
仍按同一口径：**本机没有 Android SDK / 设备，Gradle 构建、Compose 与 Android 运行时行为以 CI 与真机为准**。

## 分诊（第二轮覆盖的模块）

| 功能链 | 审计结论 | 本轮处置 |
|---|---|---|
| 浏览页未覆盖文件（批量重命名 / 目录对比 / 权限对话框 / 属性 / APK 转换 / 标签 / 抽屉） | 🔴 三处已确认的功能错误 | 修：单遍模板扫描、时间未知不当最旧、权限 12 位与「已提交」 |
| 连接 / 书签 / 设置深度 | 🟡 指纹无恢复入口、全局信任自签对新建失效、删连接不级联 | 修：三个入口 + 级联删除 + 失败提示 |
| 外部收文件 / 前台服务 / 回收站 | 🔴 缓存卷可写、批量去重失效、租约缺失、回收站无进度与空间预检 | 修：写保护、batchKey、租约、进度/取消/预检/还原清理 |
| 预览剩余（EPUB 解析层、媒体数据源、APK 信息整页、core/ui） | 🟡 API 26/27 签名误报、0 读透传、EPUB 大图静默消失 | 修：无条件取签名、读守卫、三态与计数提示 |
| 协议层遗留（reader 归一、权限位宽、归档句柄） | 🟡 四协议 reader 抛英文异常、SFTP/FTP 丢特殊位、归档换代关旧句柄 | 修：统一归一 + 会话状态、12 位权限、reader 计数与换代挂起 |

## 已确认并修复（按后果排序）

### 🔴 数据与内容正确

- **批量重命名把原名里的花括号当模板**：`{P}/{S}/{T}` 替换后再对**整串（已含原名）**跑序号替换，于是 `报告{1}.txt` → `报告2.txt`、`a{T}.jpg` → `a20261222_041039.jpg`，新名还依赖它在选择集里的下标。
  现：表达式做**单遍左→右扫描**，`{P}/{S}/{T}/{N}/{zN}` 同一分支 append，已写出的文本永不回扫；补 4 条用例（原名保留、补零、表达式里的 `{T}` 仍展开）。
- **“接收文件”卷可写但内容受缓存策略支配**：该卷是 `cacheDir/incoming`，被 7 天 / 512 MB 规则、每次冷启动与系统清缓存支配；用户粘贴/新建/另存进去的文件会无声消失。
  现：`LocalVfs` 的全部写入口（mkdir / touch / rename 目标 / serverSideCopy 目标 / openWrite / openWriteStaged）拒绝并提示「接收文件是缓存目录，请保存到内部存储」；删除与“从该卷移出”仍允许；接收器自身直写不受影响（有源码断言 + 行为用例）。
- **归档换代时无条件关旧句柄**：`buildIndex` 开头 `zipFile?.close()` 绕过了新加的 reader 计数，于是「关掉压缩包面板又立刻重进、后台复制还在读」会被切断。
  现：有 reader 时旧句柄进 `retiredHandles`，由计数归零时释放（换代作废路径不得 drain）；补 2 条用例，其中一条同时断言簿记（`commons-compress` 的 `close()` 不会让已开条目流立刻抛错，只断言异常抓不到）。
- **`readFullyAt` 的 skip 循环无 0 进展保护**：`skip` 返回 0 就 `break`，随后从偏移 0 继续读并返回短数据 —— 调用方拿到的是**错位置的数据**。
  现：`skipToOffset` 在 skip 不推进时退化为读掉，连续 3 次无进展或 EOF 提前一律抛 `VfsException.Io`；越界随机读从“返回空数组”收紧为报错。

### 🟡 常用操作与状态一致

- **主路径 `onNewIntent` 在主线程收文件**（含同步 `commit()`）：现改为进程级队列 + `container.scope`（IO）+ 设置就绪 + 按 Intent 实例去重，冷/热启动同一入口。
- **`.apks` 安装确认在后台被系统拒绝时静默卡死**：现前台直接拉起；后台发高优先级「继续安装」通知（点击回 MainActivity 再拉起），并**先校验通知权限**（`areNotificationsEnabled` + API 33 权限），不可用时回落 Toast；结果出来时撤掉陈旧通知。
- **回收站删除是长任务却没有进度/取消**：现 `moveToTrashDetailed` 带逐条目进度与取消点（取消时已发布条目先落索引，未发布条目清半截副本），`deleteSelected` 接到长操作闸门；跨卷复制前做空间预检（64 MB 预留），空间不足跳过并报「空间不足：x（需要 X，剩余 Y）」而不是「已移入 0 项」。
- **跨卷还原失败在原位置留半截副本**：现复制失败先清理已写出的目标（带“目标在源内部不删”的护栏），并把「复制成功但源未删」单独成 `RESTORED_SOURCE_REMAINS`；回收站列表行点击改为确认框（与「彻底删除」手势语义对齐）。
- **断点页可删“传输中”记录并卡在目标目录锁**：现活跃任务的 (源→目标目录) 投影为「传输中」并禁用删除，「清空」跳过它们；清残片等锁加 2 s 上限，超时只跳过清残片、记录照删。
- **批量接收去重恒为 false**：比较的是合成 URI 与原始 batchKey，永不相等 → Activity 重建/重投 SEND 会整批重复复制。现把 `batchKey` 存进活动条目按字段比较，补「来源只被打开一次」用例。
- **预览副本没有租约**：`consume()` 在进入预览前就解除保护，下一次容量清理可能删掉正在看的东西。现接收器提供计数式租约，`AppRoot` 用 `DisposableEffect(previewingUri)` 登记/归还（编辑器是预览的一种模式，同一处覆盖）。
- **`.part` 前缀匹配误伤**：目标 `a` 会命中别的接收留下的 `a.pdf.3.part`，导致崩溃恢复被放弃。现按 `<原全名>.<纯数字代数>.part` 精确解析，写方与识别方共用同一常量。
- **连接：主机指纹变化后 App 内没有恢复路径**（`HostKeyDao.forget()` 全仓零调用，文案却让用户去点）：现 SFTP 段加「忘记主机指纹（host:port）」，host/port 改动后提示旧指纹仍在（不静默清）。
- **全局「信任自签证书」对新建连接完全无效**：`buildOptions()` 无条件写显式 `false`，全局默认永远轮不到。现新建连接继承全局值、编辑既有连接按各自开关，设置页文案同步。
- **删除连接不清理关联数据且失败无提示**：现 `ConnectionDao.delete` 在事务内级联 `bookmark` / `path_history` / `tab_session`（`known_host` 故意保留），HomeScreen 与 SideDrawer 两处都给了成功/失败文案。
- **目录对比「只复制较新」把时间未知当最旧**：FTP / 部分 WebDAV 的 `lastModified = -1` 会被算成“最旧”，于是每个同名文件都进 OVERWRITE 候选。现两侧时间都 > 0 才比较，未知条数在面板与同步提示里显式说明。
- **APK 信息整页在 API 26/27 把已签名包报成“未签名”**：`PackageInfo.signatures` 只有在请求 `GET_SIGNATURES` 时填充，而 `minSdk = 26`。现无条件请求该 flag，签名结论与对话框版 `ApkSignatures.detect` 统一，并补“签名方案”一行。
- **APK 整页读远端大包无阶段文案、校验值无进度、退出后仍读完整包**：现 `onStage` 接到界面、digest 每 1 MB 且 ≥50 ms 上报一次并带 `ThinProgressBar`、读循环 `ensureActive()`、两处 `runCatching` 改为重抛取消；校验值缓存键并入路径短哈希（不再可能显示别的包的值），缓存移到 `cache/apk-digest`。
- **播放数据源把 0 字节读透传给 Media3**：现连续 3 次 0 读抛「读取无进展：源已停止响应」（与 core 主流文案同一句），`length == 0` 也计入；`open()` 先释放上一个 reader。
- **EPUB 单条目超限与“不存在”同为 404**：大图静默消失。现三态（Read / Missing / TooLarge）、图片上限 12 MB（原 24 MB 的内存峰值估算不可接受）、提示按类型给正确数字并累计「另有 N 个资源超限未加载」。
- **四协议 reader 把英文 socket 异常抛给 UI 且不更新会话状态**：现 S3 / SFTP / SMB / FTP 各自归一（取消透传、`VfsException` 原样、超时 → `TIMEOUT`、其它 IO → `UNREACHABLE`），失败置 Error、读到数据回 Ready；SMB/SFTP 先走各自状态码映射，认证/配额不被降级成网络错误。
- **SFTP 读 / FTP 写丢特殊位（SUID/SGID/粘滞）而界面报成功**：读写统一 12 位；FTP 发四位八进制，服务器拒绝时明确报错；新增能力位 `specialPermissions`，权限对话框读数固定 4 位八进制、成功文案改成「已提交…实际以服务器返回为准」。
- **归档：reader 引用计数与失败清理**：`close()` 在有 reader 时只标退役（最后一个 reader 关闭才释放，带日志），`buildIndex` 失败分支清空索引，`readFullyAt`/探测 drain 统一 0 读口径；口令探测把取消与读取失败从「口令错误」里分出来。
- **局域网扫描停止后立刻开始会让旧协程复位状态**、**网段文案拼错**、**扫到 443 预填 http**、**连接页失败文案用中性灰**、**清空崩溃日志一键无确认** —— 全部修正。

## 复核（独立单元逐条读 diff）

3 个复核单元给出「修好 / 部分 / 没修好 / 修错了」并做变异对照。它们抓到、已返工的点：

| 复核发现 | 后果 | 处置 |
|---|---|---|
| `buildIndex` 无条件关旧句柄，绕过 reader 计数 | 「关面板又重进 + 后台复制」被切断 | 旧句柄进 `retiredHandles`，归零释放 |
| `readFullyAt` 的 skip 无 0 进展保护 | 偏移未到位却返回数据 | `skipToOffset` 无进展即报错 |
| 取消被 `runCatching` 吞成「口令错误」 | 取消验证大包会显示口令错误 | 分类函数显式重抛取消 |
| 0 读用例无 timeout | 回退旧实现是**挂起**而不是失败 | 6 条用例加 `@Test(timeout=15_000)`，实测 44.6 s 报超时 |
| 归档推迟释放无日志 | 无法排查 reader 泄漏 | 推迟/释放各记一条日志 |
| digest 缓存键不含路径 | 同长同 mtime 的两个 APK 共用校验值（显示错的 MD5/SHA-256） | 键并入路径短哈希 + 用例 |
| digest 与物化 APK 同目录 | 缓存被 sweep 清掉、文本进入 FileProvider 路径 | 独立 `cache/apk-digest` |
| digest 进度只有字节节流 | 大包上每秒上千次 Compose 状态写 | 字节 + 50 ms 双阈值 |
| EPUB 超限提示写死 24 MB / 只说一次 | 正文超限时数字与结论都错、后续图静默 | 按类型与实际上限换措辞 + 累计计数 |
| 图片上限 24 MB 内存峰值 ~56 MB + WebView 解码 | 低端机 OOM 概率上升 | 降到 12 MB 并记录取舍 |
| 读守卫文案与 core 不一致、`length==0` 绕过 | 提示口径分叉、零长度读不计 | 统一文案 + 零长度也过守卫 |
| 通知权限未校验 | Android 13+ 权限被拒时 notify 静默丢弃 → 又变成“什么都没发生” | 先判 `areNotificationsEnabled` + 权限，失败回落 Toast |
| `Plan.skipped` 吞掉 `skippedInvalid` | 「未改变」会把非法项算进去 | `skipped` 回到原语义，另加 `skippedTotal` |
| `copyDiffNewer` 丢掉“时间未知”原因 | 用户以为已同步完成 | 提示拼上未知条数 |
| `IncomingFileReceiver` 注释仍写“UI 接线待做” | 与现状矛盾 | 改为实际接线点 |

## 本地验证（实际执行）

| 入口 | 结果 |
|---|---|
| `run-all-pure-jvm-tests.ps1`（HTTP/路由/Web UI + v2.7.0 + 传输 + 前台策略 + WebDAV） | 25 / 36 / 23 / 7 / 25 全过 |
| `run-recovery-record-tests.ps1` | **92** 项通过 |
| `run-text-zoom-tests.ps1` | **68** 项通过 |
| `run-preview-crash-tests.ps1` | **58** 项通过 |
| `run-ui-pure.ps1` | **31** 项通过 |
| `check-task-record-migration.py` | 6 项 PASS |
| `check-browser-ext-imports.ps1` | 148 个扩展函数，无缺失 import |
| `actionlint ci.yml` | exit 0 |
| `check-kotlin-syntax-any.ps1` | 72 个改动/新增 Kotlin 文件，`syntax errors = 0` |

各修复单元的定向 runner（不入库，日志在 `.panelfm-tools/runs/`）：协议层 **219**、归档 **133**、收件 **77**、数据/安装 **114**、编辑器 **36**、预览 **83**、浏览器纯逻辑 **42 + 25 + 11**、连接 **54**；
关键修复均做**变异对照**（回退单条实现 → 对应用例必红），并发与清理类另用真实 SQLite / 真实临时目录验证。

## 未验证 / 已知项

**必须在 CI 或真机确认**：

- `app` 模块编译、Compose 编译、`testDebugUnitTest` 全量、`assembleRelease`、`:app:lintDebug`。
- 后台启动限制下的「继续安装」通知：权限被拒时回落 Toast、渠道被关时的行为、点击通知回前台拉起安装界面（Android 12/14/15 与国产 ROM）。
- 回收站在 FUSE / 外置卡上的跨卷行为与 ENOSPC 预检（本机单卷无法制造）。
- 接收卷写保护后，编辑器原地保存被拒的提示是否清楚（真机路径）。
- 播放 0 读转「存储可能已断开」的实际观感；EPUB 12 MB 图在低端机的内存表现。
- SFTP `chmod 4755` 往返、FTP `SITE CHMOD` 在真实服务器上的返回值。
- WebDAV 各服务器对 `MOVE`（`Overwrite: F`）/ `COPY` / `Range` / `If-Range` 的具体状态码。

**已知项（本轮记录、未改）**：

- reader 若永不 `close`，归档实例的句柄会保留到「同实例再 connect」或进程退出（有日志，未加强制关）。
- FTP 的 `specialPermissions = true` 只对“写”成立（FTP 列表不解析权限位）。
- APK digest 缓存对「同路径同长同 mtime、内容被替换」仍会命中旧值。
- 接收卷写保护按 authority 判定，`local://app/../cache/incoming/...` 这类 `..` 路径不在拦截内。
- 后台播放仍无 `mediaPlayback` 前台服务与媒体通知。
- 浏览器屏幕级搜索状态仍随页面移出组合而取消。
- `core/**` 15 个模块仍不在 lint 门禁内。
- 底栏时间列只保证字符数恒定，未强制 `tnum` 等宽数字。

**用户可见的行为变化**：

- 「接收文件」卷不再接受粘贴 / 新建 / 另存 / 原地编辑保存（会提示保存到内部存储）。
- 跨卷删除在空间不足时会跳过并说明原因，不再报「已移入 0 项」。
- 回收站行点击改为确认框；断点页里“传输中”的记录不能删除。
- 安装确认在后台时通过通知提示，点击后才拉起系统界面。
- 权限修改提示改为「已提交」，实际结果以服务器返回为准。

## 发布过程中 CI 抓到并修掉的三处

本机没有 Android SDK 与 lint，下面三条只有真实 CI 能发现，记录在这里作为「本地静态检查不够」的证据：

| 现象 | 真因 | 处置 |
|---|---|---|
| `:app:compileDebugKotlin` 失败：`Unresolved reference 'Dp'` / `'role'` | 提交前用来清理重复 import 的脚本按**大小写不敏感**去重，把 `androidx.compose.ui.unit.Dp`（与 `dp`）和 `semantics.role`（与 `Role`）当成重复删掉了 | 补回两行 import（提交 `1fb589e`） |
| lint 报 `StateFlowValueCalledInComposition`（ResumeScreen:76） | 断点页用 `collectAsState(initial = tasks.value)` 在组合期读了 `StateFlow.value` | 首帧改空列表（`taskEvents` 订阅后立即发射当前值） |
| `TrashProgressTest > 取消在下一个条目生效…` 偶发失败 | 测试按「回调里的名字 == 第一条」触发取消，而首帧上报也叫这个名；是否已经搬完取决于时序 | 生产侧补上同卷 rename 路径漏掉的 `done` 推进（成功项此前不进进度），测试改用「已处理条目数 ≥ 1」判定取消点 |
