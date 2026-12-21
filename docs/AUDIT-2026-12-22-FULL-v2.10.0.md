# v2.10.0 全量审计、修复与复核

基线：`114fd21`（v2.9.7 / 165）。目标版本：v2.10.0 / 166。

这是又一轮**全仓全量审计 + 全量修复 + 独立复核**。8 个并行审查单元覆盖 14 个 Gradle 模块、约 13.8 万行源码
（534 个源/配置文件的近似规模，未逐项统计行数），修复由 8 个单元在互不重叠的写入范围内完成，
再由 5 个独立复核单元逐条读 diff 验收，复核意见又驱动了一轮返工。所有结论按「静态阅读 + 定向测试」给出：
**本机没有 Android SDK / 设备，Gradle 构建、Compose 运行时行为一律以 CI 与真机为准**。

## 分诊

| 功能链 | 审计结论 | 本轮处置 |
|---|---|---|
| 编辑器（EOL 转换 / 校验 / 设置开关） | 🔴 换行符转换整条失效，且含孤立 CR 时写坏文件 | 修：独立换算通道 + 纯函数 + 四种输入用例 |
| 网络协议 `vfs-webdav/smb/ftp` | 🟡 落位错误吞状态、续读不校验版本、文案丢文件名 | 修：统一错误归一、ETag/If-Range、真实 uri |
| 压缩包 `vfs-archive` / `core/apk` | 🟡 安装包可被整包重写、0 读空转、索引竞态 | 修：宿主拒绝写、0 读保护、索引一次性发布 + 失败清空 |
| 传输 / 任务记录 | 🟡 遗留非终态记录永不收敛、清理 SQL 亲和性恒真 | 修：启动收敛 + INTERRUPTED + CAST 整数比较 |
| 浏览页控制器 | 🟡 先提示后入队、细化被覆盖、删除无闸门 | 修：按入队结论出文案、派生过滤、长操作闸门 |
| 预览 / 播放器 | 🟡 看门狗跨曲目不复位、图片预览不走会话重连 | 修：装载代数复位（纯函数可测）、resolveSession、时间列接进 UI |
| 工具箱 / `core/common` | 🟡 对比键不归一 CRLF、XML 格式化静默无效 | 修：key 归一、空白文本按换行区分、DNS 应答校验 |
| 构建 / CI / 文档 | 🟡 发布不可自愈、lint 不拦发布、版本号无门禁 | 修：幂等 upsert、lint 进门禁、versionCode 校验（仅在创建路径） |

## 已确认并修复（按后果排序）

### 🔴 数据安全与内容正确

- **编辑器换行符转换被二次处理**：`applyEol` 走 `wholeTextOutcome`，后者把 CRLF 归一成 LF、算完再还原 CRLF，
  而转换本身也在改换行符。结果：纯 CRLF → LF 不生效且谎报「已经是 LF」；混合换行实际反向转换；
  含孤立 CR 时输出 `\r\r\n`，保存后固化成坏文件。现：`keepEol = false` 通道 + `convertEol` 单遍重建 +
  `eolNeedsConversion` 判「已经是」，并有四种输入 × 两方向的用例（穷举 `{a,\r,\n}` 长度 ≤5 共 728 组无残渣）。
- **安装包内可被整包重写**：`.apk/.apks/.xapk/.apkm` 被当普通 ZIP 打开，删/改名/加文件会整包重写并原子覆盖原包，
  APK Signing Block 与 `resources.arsc` 对齐一并丢失 → 产物装不上，原包无备份。现：按宿主文件名（大小写不敏感）
  在写入口拒绝并提示「复制出来后在本地处理」；普通 zip 里的 `app.apk` 条目仍可编辑；`a.apk.zip` 不误拦。
- **任务记录清理的时间比较恒为真**：`SQLiteDatabase.delete` 的 `whereArgs` 是 `String[]`，而
  `CASE WHEN ended_at > 0 … END` 是无亲和性表达式 → `INTEGER < TEXT` 恒成立，于是「按结束时间过期」退化成
  「所有终态行无条件删除」（刚 DONE 的记录、刚收敛的 INTERRUPTED 都会没）。现：两支统一
  `CAST(… AS INTEGER) < CAST(? AS INTEGER)`，并用真实 SQLite 验证「该删的删、刚结束的留」与「去掉 CAST 会多删」。
- **压缩/加包到压缩包的源读循环没有 0 读保护**：远端偶发 0 读会无限空转（回退旧实现：ZIP/7z 25 s、
  ZipEditor 30 s 不返回）。现：统一复用 `VfsReader.copyTo` / `copyStreamTo`；TAR 收尾异常不再顶掉「读取无进展」。

### 🟡 常用操作与状态一致

- **WebDAV 上传落位（MOVE/COPY）吞掉 HTTP 状态**：507 空间不足 / 401 认证失效 / 423 锁定 / 5xx 全被报成
  「服务器不支持 MOVE/COPY」；且用同步 `newCall().execute()` 绕过统一入口（不可取消、不更新会话状态）。
  现：走统一 `execute()`（可取消、IO 归一 Network），只有 405/501 才降级 COPY，COPY 失败把真因拼进文案。
- **WebDAV 断链续读可能把旧版+新版拼成一个文件**：续读 Range 无 `If-Range`、`size` 跨重连保留。现：首读绑定 ETag、
  续读带 `If-Range`（弱 ETag 不参与）、总大小变化或 200 响应明确报「文件已在服务器上变化」；
  从未绑定 ETag 时恢复旧文案「服务器未响应 Range 请求」，两种都不静默拼接。
- **SMB 错误文案没有文件名**：`mapError` 用共享根伪造 uri，`NotFound/Conflict` 的 `userMessage` 只取 `name`，
  于是「文件不存在：」后面是空的。现：所有调用点传真实 uri；`userMessage` 与 `message` 同一套兜底
  （名字为空退到展示路径）；已知路径的 `ACCESS_DENIED` 归 `Permission`，仅认证阶段归 `Auth`。
- **FTP 上传期间浏览无限转圈**：`connect()` 用无上限 `controlMutex.withLock`。现：与命令入口同口径（30 s 上限，
  超时报「控制连接忙」），且超时不留锁。
- **复制/移动/粘贴先提示后入队**：被「仅 Wi-Fi」或空间不足拒绝时，Snackbar 先说「复制 N 项 → …」再报拒绝，
  且选择集已被清空。现：先拿 `EnqueueOutcome` 再决定文案与是否清选择；被拒绝或取消空间告警时保留选择集。
- **冲突框「勾选相同操作 + 取消」= 全部跳过**：现在取消/返回一律 `applyAll = false`，只有「确定」尊重复选框。
- **重名导出破坏文件类型**：`uniqueChild` 生成 `名称.apk (1)`，系统认不出类型。现：序号插在扩展名之前
  （`名称 (1).apk`），目录名仍是 `dir (1)`，`.nomedia` / `a.tar.gz` / 超长尾段都有用例。
- **任务记录永不收敛**：进程被杀后 `RUNNING/QUEUED/PAUSED/WAITING` 行没有代码再推进它 → 横幅每次冷启动重现、
  历史永久多一条、30 天清理清不到。现：启动时「先按保留期清理、再收敛」——超期遗留行直接删，
  保留期内的降级为 `INTERRUPTED`（「上次中断（进程被结束后未跑完，断点已保留）」）并只提示一次；
  `status` 列无 CHECK 约束，不需要 DB 版本迁移。
- **文本对比把 CRLF 与 LF 判成全行差异**：比较键保留行尾 `\r`。现：`key()` 先 `removeSuffix("\r")`
  （展示仍用原文），四档都生效；「忽略空格和空行」也能丢掉 CRLF 空行。
- **XML「格式化代码」静默无效**：标签间缩进空白被当成内容 → 混合内容判定 → 原样返回。现：含换行的纯空白按排版，
  不含换行的纯空白仍算内容（保护 inline 空格，`<p><span>a</span> <span>b</span></p>` 逐字节不变）。
- **播放器切歌后 1.2 秒就判卡死**：看门狗 `everAdvanced` 是 `LaunchedEffect(player)` 的局部变量，从不复位。现：按
  「装载代数」复位（代数只在 `setMediaItem` 后自增），复位逻辑抽成 `resetOnNewLoad` 纯函数并有断言；
  顺手把时间列接进 UI（`elapsedLabel/timelineFraction/timelineTarget/speedLabel` 真正被调用，跨 9:59 不再跳宽度）。
- **网络盘图片/SVG 预览报「会话不可用」**：走 `locator.find` 而非 `resolveSession`。现：与 MaterializedCache /
  PreviewWeb 同口径，会话被回收时自动重连一次。
- **删除到回收站没有进度也没有闸门**：现：纳入 `launchBusy`（进度 + 取消 + 与压缩/校验互斥），
  取消后先刷新列表再上抛；遗留 `TrashService` 逐条目取消点未做（见已知项）。
- **搜索细化条件被后续批次覆盖**：现：`refineQuery` 持久化 + 派生过滤，对话框 / ⋮ 菜单 / 提示三处条数同源；
  文案改成「按关键字筛选当前 N 条搜索结果（再次输入会替换）」。
- **工具箱**：Ping 点「停止」不再被「完成/失败」覆盖（并按进程是否真的被结束决定文案）；DNS 查询 `connect`
  到目标地址并校验应答 ID（错 ID 抛错、异源端口报文被内核丢弃，附回环用例）；对比视图「上一处差异」不再跳过
  最后一块；HTTP 存盘文件名先截主体再拼扩展名；`runCatching` 不再吞 `CancellationException`；
  远程管理页重复的 `var state` 删除。
- **预览细节**：首屏 `stat` 失败可重试；SQLite 表内系统返回回表列表（与顶栏返回一致）。

### 🔧 工程与发布

- **Release 一旦存在就整段跳过**：中断的发布（缺 ABI、上传一半）永久无法补，只能人工删 tag + Release。现：
  `exists` 且 tag 指向本次 SHA → `gh release upload --clobber` + `gh release edit` 补传并刷新备注/prerelease；
  tag 指向别的提交 → 只 `::warning::`（版本号未 bump，本次不发布）；Release 已删但 tag 残留 → `::error::`
  并提示删 tag 重跑；查询失败仍不得当成不存在（`case` 匹配，去掉有 SIGPIPE 风险的 `printf | grep`）。
- **lint 不拦发布**：`release: needs: [android, lint]`——lint 红不发 Release；`android` 仍只依赖 `test, preview`，
  PR 的 debug 产物不受 lint 环境影响。
- **versionCode 无门禁**：新增单调校验，但只在「本次要新建 Release」时执行（`exists == 'false'`），
  避免没 bump 版本的普通 main push 被打红。
- **README / 第三方声明**：构建段改成与实现一致（缺 keystore 时 release 出包任务当场失败、不回落 debug 签名）；
  `THIRD-PARTY-NOTICES.md` 补 Maven 运行时依赖（坐标 + 许可证 + 是否随包分发）。
- 顺带：`partNameOf` / 原子写临时名超长时截断主体并保留摘要后缀（可写名上限从 ~241 字节恢复），
  `ArchiveVfs.connect()` 持锁 + 索引一次性发布（失败分支清空索引），`EditorValidate` 的 XML 加固项逐个
  `runCatching`（加固项不支持时不再把校验整体判失败）。

## 复核（独立单元逐条读 diff）

5 个复核单元对每条给出「修好 / 部分 / 没修好 / 修错了」并实际跑测试、做变异对照。它们抓到并已返工的
**回归**（本轮质量的主要来源）：

| 复核发现 | 后果 | 处置 |
|---|---|---|
| `purgeFinishedBefore` 的 CAST 缺失（既有缺陷，被新分支复用） | 真实 SQLite 上删掉所有终态历史，刚 DONE 的也没 | 两支统一 CAST + 真实 SQLite 脚本对照 |
| `formatXml` 放宽成 `isNotBlank()` | inline 子元素之间的空格被当排版丢掉（内容改写） | 只有含换行的空白才算排版 |
| `isExpandEntityReferences` 未包 `runCatching` | 平台不支持时所有 XML 校验误报失败 | 逐个加固调用 runCatching + 替身用例 |
| versionCode 校验跑在 exists 判定之前 | 没 bump 版本的 main push 被打红，与「只警告」矛盾 | 移到 exists=false 分支 |
| `android: needs` 加 lint | lint 环境问题会让 PR 连 debug APK 都拿不到 | 改成 `release: needs [android, lint]` |
| `git rev-parse refs/tags/X^{commit}` 在 tag 不存在时回显参数 | 首次发版被误判「陈旧 tag」而红 | 改 `show-ref --verify` + `rev-list` |
| `VfsCopy` 的 COPY 兜底仍写「不支持 MOVE/COPY」 | 401/507/断网被说成服务器不支持 | 把真因拼进文案并保留 cause |
| `NotFound/Conflict.userMessage` 未兜底路径 | SMB 未知路径仍显示「文件不存在：」空名 | `namedOrPath()` 统一兜底，测试改断言 userMessage |
| 从未绑定 ETag 的 200 被报「文件已变化」 | 断点续传/seek 重开的正常失败被误导 | 按是否绑定 ETag 分两句 |
| 弱 ETag 参与 `If-Range` | 每次续读都报「文件已变化」 | 弱 validator 不参与，靠总大小兜底 |
| `ArchiveVfs` 失败路径不清索引 | 同名包换成坏包后 `openRead` 返回上一版元数据 | 失败分支 `clearIndex()` + 用例 |
| `ArchiveVfs` 并发用例不与重建交错 | 回退旧代码仍绿，等于没测 | 改成 500 目录包 + 并发快照断言（回退必红） |
| TAR 收尾异常顶掉 0 读原因 | 用户看到「closed at N before M」而不是「读取无进展」 | 失败路径 runCatching 收尾 |
| 看门狗复位本体无断言 | 删掉复位逻辑测试仍全绿 | 抽 `resetOnNewLoad` + 5 条断言 + 变异对照 |
| 细化搜索文案与语义不符 | 提示写「在当前结果里再筛」，实际是对全量重筛 | 文案改「筛选当前搜索结果」，三处计数同源 |

## 本地验证（实际执行）

| 入口 | 结果 |
|---|---|
| `run-all-pure-jvm-tests.ps1`（HTTP/路由/Web UI + v2.7.0 + 传输 + 前台策略 + WebDAV） | 25 / 36 / 23 / 7 / 25 全过 |
| `run-recovery-record-tests.ps1` | **81** 项通过（原 77，+任务记录收敛与文案） |
| `run-text-zoom-tests.ps1` | **68** 项通过（原 62） |
| `run-preview-crash-tests.ps1` | **58** 项通过 |
| `run-ui-pure.ps1` | **27** 项通过（原 20） |
| `check-task-record-migration.py` | 6 项 PASS（v6→v7、v7→v8） |
| `check-browser-ext-imports.ps1` | 通过 |
| `actionlint ci.yml` | exit 0 |
| `check-kotlin-syntax-any.ps1` | 77 个改动/新增 Kotlin 文件，`syntax errors = 0` |

复核与修复单元另建的定向验证（不入库，跑完留在 `.panelfm-tools/runs/`）：vfs-api + vfs-webdav **106**、
vfs-smb + vfs-ftp **30**、vfs-archive + core/apk **122**、core/data 收敛与命名 **96**、
编辑器 **36**、预览策略与时间轴 **56**、浏览器纯逻辑 **22**、DnsKit 回环 **3**；
并对关键修复做了**变异对照**（回退单条实现 → 对应用例必红），确认新测试真的咬得住旧行为。
清理 SQL 另有真实 SQLite 脚本（从 `PanelDb.onCreate` 与 `purgeWhereFinished` 抽 DDL/WHERE）做前后对照。

## 未验证 / 已知项

**必须在 CI 或真机确认**（本机无 Android SDK、无设备）：

- `app` 模块编译、Compose 编译、`testDebugUnitTest` 全量、`assembleDebug/Release`、`:app:lintDebug`。
- 编辑器 EOL 转换的真实保存 → 重开、XML 加固在 Android Expat 上的实际行为（桌面 Xerox 已验证）。
- 播放器看门狗复位（连切 3 首，第 2 首应仍给满 8 s）、底栏时间列在 OEM 数字字体下是否仍等宽。
- 删除到回收站的进度/取消观感；传输进度框在页面切换后不再重弹。
- WebDAV 各服务器（nginx-dav / Nextcloud / Alist）对 `MOVE`（`Overwrite: F`）、`COPY`、`Range`、`If-Range`
  的具体状态码；弱 ETag 场景只剩总大小兜底。
- SMB `Permission` 分类在真实共享上的文案；FTP 上传期间 `connect()` 的「忙」提示。
- APK 转换在真实 `.apks/.xapk` 样本上的「N 个条目清单读不出来，已跳过」提示。
- DB 迁移与回收 SQL 在 Android SQLite 3.18/3.22 上的实际执行。

**已知项（本轮记录、未改）**：

- `TrashService.moveToTrashDetailed` 仍无逐条目进度/取消点（取消只在阶段之间生效）；删除与压缩等长操作现在互斥。
- `.apk` 判据是文件名后缀：改名为 `a.zip` 后仍可被整包重写（未做内容嗅探/签名块检测）。
- WebDAV 落位失败仍清掉已上传的临时件（应用不支持偏移续写，留下 `.part` 也无法复用）。
- `ArchiveVfs.close()` 仍不在锁内，`indexed` 非 `@Volatile`（本轮只消除「半个索引」与失败残留）。
- 非 WebDAV 协议的 reader 仍把原始 `IOException` 抛给 UI（S3/SFTP/SMB/FTP 未归一成 `VfsException.Network`）。
- 浏览器屏幕级状态（搜索作业）仍随页面移出组合而取消；只把 `autoOpenedTaskIds` 搬到控制器。
- 后台播放没有 `mediaPlayback` 前台服务与媒体通知（无前台服务时进程可能被回收）。
- `RetiredArchiveRecycler` 仍无 reader 引用计数；`IncomingCache` 的预览/编辑副本仍无独立租约。
- lint 仍只覆盖 `:app`，`core/**` 15 个模块不在 lint 门禁内。
- 底栏「等宽」只保证字符数恒定，没有强制 `tnum` 等宽数字。

**用户可见的行为变化**（已写进 CHANGELOG）：

- 安装包（`.apk/.apks/.xapk/.apkm`）不再允许包内改名/删除/加文件，会提示复制出来处理。
- 编辑器「转换为 LF/CRLF」现在真的生效；纯 CRLF 文件不再被谎报「已经是 LF」。
- 任务页会多出「上次中断（进程被结束后未跑完，断点已保留）」这类记录（每次进程被杀后的下次启动只提示一次）。
- 删除到回收站与压缩/校验等长操作互斥：有操作进行中时点删除会提示「已有操作进行中」。
- 长按多选后「打开方式…」只作用于第一项（文案已注明）。
