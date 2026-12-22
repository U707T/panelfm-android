# v2.10.3 第四轮：SFTP 写入修复、编辑器草稿与媒体收尾

基线：`70bbe40`（v2.10.2 / 168）。目标版本：v2.10.3 / 169。

这一轮由 3 个审查单元（播放器与后台播放、编辑器全文、SFTP/FTP 会话）驱动，4 个修复单元落地，
2 个独立复核单元逐条读 diff 并做变异对照，复核意见再驱动返工。仍按同一口径：
**本机没有 Android SDK / 设备，Gradle 构建与 Android/Compose 运行时以 CI 与真机为准。**

## 最重要的两条

### 🔴 SFTP 在 OpenSSH（v3）上写入必失败

`SftpWriter.commit()` 用 `rename(part, target, CopyMode.Overwrite)`。MINA 在协商版本 `< SFTP_V5` 时
**不发请求、直接抛** `UnsupportedOperationException("copy options can not be used with this SFTP version")`。
OpenSSH 全线（含 Windows OpenSSH、绝大多数 NAS 的 sftp 子系统）协商到的都是 v3，所以：
上传 / 编辑器保存 / `writeFileAtomically` / 空文件创建**在真机上全部失败**，服务器上留一堆 `.panelfm.part`，
而 SFTP 是可续传后端 → 重试从断点续写后再次失败，表现为「永远失败的上传」。
仓库单测起的是 MINA 自带服务端（协商 v6），恰好把这条隐掉了 —— 与上一轮「本机绿、CI 红」同型。

现：按协商版本分派（v5+ 才带 `CopyMode.Overwrite`，v3 用不带 options 的 RENAME，语义就是 POSIX rename）；
`rename()` 在 v3 上不再静默覆盖，先探测目标再报 `Conflict`；**新增 `SftpVfsV3Test`**：基类固定 v6、子类固定 v3，
把 10 条全链路用例在 v3 上再跑一遍（回退修复后该子类 3 条红）。

边界（已写进 KDoc）：v3 没有条件 rename，「先 lstat 再 rename」之间目标被创建仍会被覆盖，
所以 `writeFileAtomically` 的「绝不覆盖已有文件」在 v3 上是 **best-effort**。

### 🔴 FTP 数据连接没有超时 → 一次卡死上传让整条会话永久「忙」

`newClient()` 只设了 `connectTimeout`/`defaultTimeout`，从没设 `setDataTimeout`；commons-net 的数据 socket
因此没有 `SO_TIMEOUT`。上传时 `FtpWriter` 持有控制锁一路写到 `completePendingCommand()`，一旦对端静默丢包，
`write` 永久阻塞 → 锁永不释放 → 之后 `list/stat/rename/delete` 全部「FTP 控制连接忙」。

现：`dataTimeout = maxOf(timeoutMs, 30 s)`（与 SFTP 侧下限同口径）；注释写明 `SO_TIMEOUT` 只作用于读，
上传侧被对端卡住（TCP 缓冲未满）仍由控制连接超时兜底。

## 编辑器（审计 9 条，全部落地）

- **未保存内容随页面重建消失**（🔴）：路由栈是 `remember`，`dirty` 只在内存，Activity 重建后正文与脏标记一起没了。
  现：编辑器侧草稿 —— `ON_STOP` 且脏且未超整篇上限时写 `cache/editor-draft/<uri 哈希>.txt`（超限连快照都不做，
  写失败只记日志）；下次打开同一文件若草稿比源文件新，弹「恢复 / 丢弃 / 取消」；保存成功或放弃时删除；
  3 天按龄清理且保留当前文件草稿。**路由栈本身仍是 remember（上游根因未改）**，栈回落时用户需重新进同一文件才会被问。
- **压缩包内文本「可编辑、保存必失败」**（🟡）：打开时按 `capabilities.writable` 置只读、禁用保存、常驻提示
  「压缩包内条目只读，编辑内容无法写回」并给「复制原件到窗格」（按钮与文案都写明「副本不含本次编辑」，
  不再暗示能保存改动）；返回拦截在只读时不再给「保存并返回」。
- **外部改动检测说假话**（🟡）：stat 失败与「文件已删除」都被报成「被其他程序修改过」。现四态
  `Unchanged / Changed / Missing / Unknown`：Unknown 不拦只提示、Missing 单独文案、保存后取不到元数据就清基准
  （此后不再检查，是有意取舍，注释写明）。
- 零宽正则「全部替换」防护（`^` / `a*` / `(?=x)` 拒绝，探针扫描覆盖零长匹配）；
  `suppressSearchStatus` 复位（抽 `SearchInFlight.reset()` 三处共用）；
  正则 + 全词同时开启时文案不再宣称全词生效；重载后光标夹取恢复；「剪切行」只在正文真的改了之后才覆盖剪贴板；
  打开失败给「重试」。

## 媒体与播放（6 条）

- **分屏 / 自由窗口下「退到后台即暂停」不生效**（🟡）：以前只订阅 Activity 生命周期，分屏时收不到 `ON_STOP`。
  现引入 `lifecycle-process`，判据 = Activity `ON_STOP`（快路径）或 `ProcessLifecycleOwner` `ON_STOP`（整个应用不可见），
  `pausedByBackground` 跟同一判据置位。
- **重复 `open()` 漏关委托句柄**（🟡，本地文件走 `DefaultDataSource`）：现 `releaseTransfer()` 按记账关闭
  reader 与 delegate（`openedDelegate()` 只在 `d.open()` 成功后记账），`close()` 复用同一路径。
- **暂停后屏幕仍常亮**（🟡）：`FLAG_KEEP_SCREEN_ON` 改为跟随播放意图（错误面板允许灭屏、缓冲卡住仍常亮，取舍写进注释）。
- 进度条拖动被取消后状态不复位（`try/finally` + 幂等落定，`wasPlayingBeforeSeek` 一次性消费）；
  `PlayerView` 先 `player = null` 再 `release()`；「自动后台播放」补副标题写清能力边界（无通知栏控制、系统回收会中断）。

## 协议与工程（其余）

- SFTP：`SSH_FX_CONNECTION_LOST` / `SSH_FX_NO_CONNECTION` 归「连接中断，可重试」（不再算「服务器拒绝」），
  `SSH_FX_FAILURE` 归 `Io` + 目标存在归 `Conflict`；写流异常与读侧同规则归一并同步会话状态；
  递归删除加逐子项取消点；`metaClient` 通道死掉时重建会话、隐式重连回 Ready、`closed` 标志防「连上就退出」泄漏连接。
- FTP：列目录失败不再退化成空目录（补 replyCode 守卫）；`stat` 优先 MLST（并修正服务器回显路径污染 `name/uri` 的问题），
  失败回退父目录列表。**FTP 上传独占控制连接这条已知项本轮未做**（评估后认为要与 `FtpSession` 一起重构才不会削弱现有回归）。
- S3：批量复制/改名加了 `bulkProgress` 接缝（默认 null、异常吞掉、多页时 total=-1），拒绝把目录复制/移动到自身子路径
  （一个 `CopyObject` 都不发）。
- 「最近」抽屉：无 `?c=` 的旧记录按挂载点合并（取最新），连接已删除的行保留并标注、可删除该记录；
  不再因为「当前没打开会话」而把行藏起来。
- digest 缓存加轻量清理（>200 份或超 30 天，保留本进程刚写的）。

## 复核（独立单元读 diff + 变异对照）

| 复核发现 | 后果 | 处置 |
|---|---|---|
| `mapSftp` 把连接层状态码一起吃进「服务器拒绝」 | 断链被说成拒绝且丢「可重试」 | 连接层单独归 `Network`，并把归类顺序抽成可测函数 |
| `dataTimeout` 没有下限（默认 20 s） | 慢链路大文件被误判超时（`FtpReader` 不重试） | `maxOf(timeoutMs, 30 s)` |
| FTP `stat` 用 MLST 后把服务器回显的整条路径当文件名 | 属性面板/编辑器回填显示坏路径 | 统一用请求的 `uri.name`，用例改为回显路径 |
| 「保存到当前窗格」名不副实（复制的是磁盘原文件） | 用户以为存下了编辑内容 | 改名「复制原件到窗格」+ 文案写明「副本不含本次编辑」 |
| `discardDraft()` 用页面级 scope | 「放弃修改」后草稿可能没删掉、下次又问恢复 | 改应用级 scope / `NonCancellable` |
| `pendingSaveGuard` 静默 return | 「保存并返回」撞上确认框时像没反应 | 补状态提示 |
| 四态判定只有依赖 `AppContainer` 的测试 | 本地无法回归 | 在纯函数层加镜像用例（含 size/mtime 颠倒） |
| S3 多页 `total=-1`、内部子树文案、`bulkProgress` 可见性 | 覆盖缺口/措辞不准 | 补分页用例、改中性文案、KDoc 写明跨模块需暴露 |
| 抽屉「同主机多账号的旧记录」合并无断言 | 既定行为可能被当成 bug 改掉 | 补两条用例（合并 + 带号后分开） |

## 本地验证（实际执行）

| 入口 | 结果 |
|---|---|
| `run-all-pure-jvm-tests.ps1` | 25 / 36 / 23 / 7 / 25 全过 |
| `run-recovery-record-tests.ps1` | **106** 项通过 |
| `run-text-zoom-tests.ps1` | **68** 项通过 |
| `run-preview-crash-tests.ps1` | **58** 项通过 |
| `run-ui-pure.ps1` | **37** 项通过 |
| `check-task-record-migration.py` | 6 项 PASS |
| `check-browser-ext-imports.ps1` | 通过 |
| `actionlint ci.yml` | exit 0 |
| `check-kotlin-syntax-any.ps1` | 34 个 Kotlin 文件，`syntax errors = 0` |
| `check-editor-scope.ps1` / `check-preview-scope.ps1` | 16 / 34 文件，0 嫌疑（自测能抓「先用后声明」） |

定向 runner：S3+SFTP **111**（含 `-CiStub` 的 CI 形态复核）、SMB+FTP **54**、归档+APK **138**、编辑器 **63**、
预览 **97**、浏览器纯逻辑 **43**；关键修复均有「回退旧实现必红」的变异对照（v3 rename、dataTimeout、
连接层状态码、子树拒绝、抽屉去重、草稿过期、四态、零宽正则、句柄记账等）。

## 未验证 / 已知项

**必须 CI 或真机确认**：`:app:compileDebugKotlin`（新依赖 `lifecycle-process`、新增文件、`PlayerView` 引用槽）、
`:app:lintDebug`、`testDebugUnitTest`；真实 OpenSSH 上的上传/保存与 v3 rename 语义；
分屏/桌面模式下「后台暂停」与「下拉通知栏不误暂停」；FTP 数据超时在慢链路上的实际表现；
草稿恢复（改字号重建 Activity / 后台杀进程）；只读提示与「复制原件到窗格」；四态文案（另一 App 删文件、断网保存）。

**已知项**：
- `AppRoot` 的路由栈仍是 `remember`：页面重建后回落到浏览页（编辑器草稿只是兜底，用户需重进同一文件才会被问）。
- 「保存修改」在只读挂载上仍无法真正落盘（要先把应用私有目录暴露成可写卷或让传输引擎支持 `File` 源，属 core/vfs 范围）。
- FTP 上传仍独占控制连接（上传期间浏览会等锁，30 s 上限后报「忙」）；计划与 `FtpSession` 一起重构。
- 零宽正则探针是启发式：`(?=某词)` 这类仍可能漏拦。
- v3 上 `writeFileAtomically` 的「绝不覆盖」是 best-effort（无条件 rename）。
- SFTP `metaClient.isOpen` 复用与隐式重连回 Ready 仍无独立断言（无法稳定构造「SSH 活、channel 死」）。
- 后台播放仍无 `MediaSessionService` 与媒体通知（方案已评估，异步 `MediaController` 的回归面需要真机才敢上）。
- `cache/apk-digest` 的清理只在写缓存时触发。

**用户可见变化**：
- 打开压缩包内文本会显示「（只读）」并禁用保存；横幅给「复制原件到窗格」。
- 编辑后如果页面被系统回收，下次打开同一文件会提示「发现未保存的草稿」。
- 分屏/桌面模式下切走会暂停播放（此前不会）；暂停后屏幕会正常熄灭。
- 「最近」里失效连接的行不再消失，会标注「连接已删除」并可删除该记录。
- 外部改动提示区分「文件已被删除」与「未能确认是否被改动」。
