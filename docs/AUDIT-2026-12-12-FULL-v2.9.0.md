# v2.9.0 全量审计、修复与复核

基线：`57d2d65`（v2.8.9 / 157）。目标版本：v2.9.0 / 158。

这是一次**全仓全量审计 + 全量修复 + 独立复核**，不是定向排查。审计用 11 个并行审查单元覆盖 456 个
Kotlin 文件（约 7.75 万行、14 个 Gradle 模块），修复由 9 个并行单元在互不重叠的写入范围内完成，
再由 7 个独立复核单元逐条读 diff 验收。所有结论按「静态阅读 + 定向测试」给出：**本机没有 Android
SDK / 设备，构建、Compose、Android 运行时行为一律以 CI 与真机为准**。

## 分诊

| 功能链 | 审计结论 | 本轮处置 |
|---|---|---|
| 回收站 `TrashService` | 🔴 自包含搬运可毁库 | 修：归属守卫（fail-closed）+ 拒绝计数 + UI 文案 |
| S3 `vfs-s3` | 🔴 桶根删除发 DeleteBucket | 修：桶根拒绝 + 错误上下文 + 分页守卫 + query 签名同源 |
| 压缩包 `vfs-archive` | 🟡 静默截断 / 误判口令 / 句柄泄漏 | 修：0 读约定、AES 判定、退役回收器、重复条目编辑 |
| 传输 `core/transfer` | 🟡 降级与入队竞态 | 修：`EnqueueOutcome`、部分写入降级、去重、上限、状态推进 |
| 协议 ftp/sftp/smb/webdav | 🟡 锁与失败原因 | 修：`fstat`、`ConcurrentHashMap`、真实上传原因、S3 query |
| 本地 VFS / 打开方式 | 🟡 链接语义 + 缓存策略 | 修：`copyTreeNoFollow`、保护收窄、字节级截断 |
| 编辑器 / 预览 | 🟡 口径不一致 | 修：替换门禁、备份轮换、PDF OOM、租约就绪驱动 |
| 浏览页控制器 | 🟢→🟡 并发正确，热点在状态可见性 | 修：包内路径冻结、保留列表、活动标签映射 |
| 数据层 / 设置 | 🟡 异常路径无兜底 | 修：`recoverIo`、`write()`、`reified as?`、回收策略 |
| 远程管理 / 工具箱 | 🟡 生命周期与网络感知 | 修：槽位解耦、503、accept 分类、状态同步 |
| APK `core/apk` | 🟡 解析边界 / 空间预检 | 修：Long 区间校验、峰值空间、进度、v1 兜底 |
| 构建 / CI / CrashLog | 🟡 lint 从未执行 | 修：lint job、签名拆分、并发日志、FileProvider 收窄 |

## 已确认并修复（节选，按后果排序）

### 🔴 数据安全

- **删除回收站自身或其祖先目录会自包含递归复制**：`MoveToTrash` 不校验 `src` 与 `trashDir` 的包含关系，
  `renameTo` 移进自己子树失败后走 `copyTreeNoFollow`，逐层把副本拷进副本直到路径超长/分区写满；
  若“成功”，`deleteTreeNoFollow(src)` 会连刚写出的副本一起删掉。现：canonical 归属校验（解析失败即拒绝）
  + `TrashMoveResult.rejected` 一路透传到浏览器提示。
- **S3 连接根删除「Bucket 文件夹」发出 DeleteBucket**：`deleteRecursive(bucket, "")` 对空 key 判为文件 →
  `DELETE /<bucket>`，连桶策略/生命周期/版本化一起删（非空桶 409 还被映射成「同名冲突」）。现：桶根一律
  `Unsupported`，一个请求都不发，且 409 带真实 `s3://bucket/key` 与服务端 `<Code>`。
- **加密 ZIP 打包把一次空读当 EOF**：`if (n <= 0) -1` 让条目静默少一截且回读不报错。现：0 读只计数、
  连续 3 次才失败；声明大小不符硬失败（`-1` 未声明仍跳过校验）。
- **备份轮换是「先删后写」**：升级后首次保存若复制失败会删掉唯一的历史备份而源文件已被覆盖。现：
  腾位 → 改命 → 写新备份 → 才删溢出/legacy 代。
- **EPUB 读到任一章末尾会删整本续读点**：`fraction` 是章内比例，却被当成整书进度。现：`finished`
  显式参数 + `epubFinished/pdfFinished` 纯判定（只有最后一章/最后一页才算读完）。

### 🟡 常用操作与状态一致

- 同卷/跨卷移动：快路径只写一半时降级慢路径不再把引擎自己写的文件当冲突逐个询问；撞上已存在目标时
  降级而不是整批失败；显式「全部跳过」优先于降级覆盖。
- 入队：`lastRejection` 共享单值 → `EnqueueOutcome` 返回值；相同请求只产生一个任务（只对 `Queued/Running`
  去重，`Paused/Cancelling` 不合并）；合并提示不再被「已开始」覆盖。
- 压缩包内删除/改名按条目自身 URI 推导路径，重下载窗口内切换目录不再删错条目；切出压缩包明确提示。
- 目录刷新失败不再清空列表与选择集；`Ready` 之外的接口不再永久豁免清理；超长中文名按 UTF-8 字节截断。
- 设置：读侧 IOException 回落到默认值（`settingsReady` 不再悬挂）、单键类型不符只回落该键（reified `as?`）、
  写失败有全局提示；`设为首页` 同时开启 `startAtHome`；路径含 `|` 的文件夹排序规则保留。
- 冷启动：活动标签按 `tab_index → 紧凑列表下标` 映射恢复，滚动位置写回 `ScrollMemory`；`onStop` 落库
  改到专用线程 + 1.2s 上限 + 失败写崩溃日志。
- 协议：SFTP 用 handle `fstat`；SMB 共享用 `computeIfAbsent`；WebDAV 上传失败报真实原因；
  S3 query 与签名共用同一个编码函数。
- 远程管理：槽位与线程解耦、超上限回 503、accept 失败分「主动停止 / 重试 / 放弃」、失败原因进 UI
  （`RemoteStatusCard`），网络变化提示重启；退役压缩包句柄有界回收。
- 编辑器/预览：`replaceAll` 与格式化同口径体积门禁；`.bak` 最多保留 3 份；PDF 渲染 `catch (Throwable)`
  + 单页 3M 像素 + 失败落 `CrashLog`；预览租约改为「等就绪（30s 保底）→ 就绪后再守 2s」。
- APK：AXML 全部偏移走 Long 区间校验、统一「清单结构异常：…」；转换前按 3× 峰值预检空间；进度不再
  回落或提前到顶；读不到 minSdk 时按 21 补 v1；签名后写盘阶段恢复可取消。
- 工程：CI 增加 `lint` job（`NewApi`/`MissingPermission`/`UnspecifiedRegisterReceiverFlag` 为 error）；
  debug 固定用 debug key、release 缺 keystore 时本地也硬失败；`CrashLog` 改 `DateTimeFormatter` + 锁 +
  单调文件名；`file_paths.xml` 收窄到 `external` + `cache/incoming` + `cache/apk`。

## 复核（独立单元逐条读 diff）

七个复核单元对每一条给出「修好 / 部分修好 / 没修好 / 修错了」并实际跑测试。它们抓到并已返工的
**回归**（这部分是本轮质量的主要来源）：

| 复核发现 | 后果 | 处置 |
|---|---|---|
| 预览租约对非编辑器查看器 1~2 帧就撤 | 比旧版 5 秒更弱，PDF 渲染 OOM 的崩溃循环会复活 | 就绪后再守 2s |
| 备份轮换先删后写 | 写失败会丢掉唯一历史备份 | 改为先写后删 |
| 加密压缩把 `size = -1` 折成 0 | 未知大小的源 100% 硬失败 | 传 `-1`，跳过校验 |
| AES 包连条目名都不给浏览 | 比修复前的「可浏览不可读」更差 | 探测返回 OK，读取时才拒绝 |
| 入队去重合并进 `Paused/Cancelling` | 用户请求被静默吞掉 | 只对 `Queued/Running` 去重 |
| `LocalVfsSafetyTest` 断言方向写反 | CI 必红 | 改成「不是实体目录 / 读回链接目标」 |
| `read()` 的 `as T` 转型在 `try` 外 | 键类型变更仍会打死整条设置流 | 改 reified `as?` |
| `failureReason` 只在「未运行」分支且不触发重组 | 新提示真机不可达 | 轮询同步 running/failure，提示移出分支 |
| accept 的 `SocketException` 一律 break | 分享静默死亡但 UI 仍显示运行中 | 主动停止 / 重试 / 放弃 三分类 |
| commit 后取消但 `signing` 不复位 | 写盘阶段无法取消且文案说谎 | 转换返回即复位 |
| 活动标签用原始 `tab_index` 夹取紧凑列表 | 有标签被跳过时停错标签 | 引入 `resolveActiveIndex` 映射 |

## 本地验证（实际执行）

| 入口 | 结果 |
|---|---|
| `check-changed-kotlin-syntax.ps1` | 86 个改动/新增 Kotlin 文件，`syntax errors=0` |
| `run-all-pure-jvm-tests.ps1`（HTTP/路由/Web UI + v2.7.0 + 传输 + 前台策略 + WebDAV） | 全部通过（HTTP 25 / v27 36 / 传输 23 / 前台策略 / WebDAV 14） |
| `run-recovery-record-tests.ps1` | **77** 项通过 |
| `run-text-zoom-tests.ps1` | **62** 项通过 |
| `run-preview-crash-tests.ps1` | **58** 项通过 |
| `run-ui-pure.ps1`（含新的 `BrowserPureLogicTest`） | **20** 项通过 |
| `check-task-record-migration.py`（DB v6→v8） | 3 项 PASS |
| `check-browser-ext-imports.ps1` | 145 个扩展函数，无缺失 import |
| `actionlint ci.yml` | exit 0 |

复核单元另外自建的定向验证（不在仓库内，跑完即删）：`core/apk` 10 个测试类 **59** 项、
`CrashLogConcurrencyTest` 2 项、`TrashServiceTest` 14 项、`IncomingCache/Names` 16 项、
`PrefsRecords/RetentionPolicies` 18 项、`BrowserPureLogicTest` 14 项、协议四模块（S3 36 / WebDAV 40 /
SFTP 10 / SMB 9），并做了**变异检查**（还原单条修复后对应用例失败），确认新测试真的咬得住旧行为。

## 未验证 / 已知项

**必须在 CI 或真机确认**（本机无 Android SDK、无设备）：

- `app` 模块编译、Compose 编译、`testDebugUnitTest` 全量、`assembleDebug/Release`。
- 断链符号链接可见性（Windows 语义与 ext4 不同）、删除 `files/trash` 的拒绝提示、
  `LocalVfsSafetyTest` 的链接断言。
- 预览租约时序、PDF 3M 预算观感、`.bak` 轮换落盘顺序、EPUB/PDF 续读点。
- 远程管理换网络提示、EMFILE 下的 accept 分类、SMB 卡顿时的槽位回收。
- DB v8 在 Android SQLite 3.18/3.22 上的 `ALTER TABLE` 与回收 SQL（本机用 3.51 验过）。
- 真实 `.apks` 转换产物的 v1/v2 双方案安装（API 26 与 API 34）。

**已知项（本轮记录、未改）**：

- `RetiredArchiveRecycler` 的 30s 宽限与 `maxRetired=2` 超限即刻关，仍可能关掉后台还在读的实例
  （`ArchiveVfs` 没有 reader 引用计数）。
- `IncomingCache` 保护收窄后，「正在预览/编辑中的副本」没有独立租约，连续接收 + 超配额时可能被清理。
- `sweep/retire` 在持锁期间做阻塞 `close()`。
- accept 失败后 UI 的同步是 2 秒轮询（服务侧没有 `StateFlow` 回调）。
- lint job 未加入 `android.needs`：lint 红会让整次 run 变红，但不会阻断发布。等它在 main 上稳定绿一次
  后再改成 `needs: [test, preview, lint]`。
- 发布任务名白名单是精确匹配，将来打开 universal APK 或加发布插件时需要同步补名。

**用户可见的行为变化**（已写进 CHANGELOG）：

- debug 包从「发布密钥签名」改为「debug 密钥签名」：覆盖旧 debug 包需先卸载。
- `设为首页` 会同时打开「启动时进入首页」，因此下次冷启动两个窗格都进首页。
- 刷新失败不再清空目录（只有换目录失败才清空）。
