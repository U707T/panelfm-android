# v2.10.2 第三轮：状态持久化、数据安全边界与工程收口

基线：`b5ba0d3`（v2.10.1 / 167）。目标版本：v2.10.2 / 168。

前两轮把「读过的代码」里的问题基本收完；这一轮处理的是**跨页面状态、复合操作失败后的边界、以及工程卫生**。
6 个修复单元并行、2 个独立复核单元逐条读 diff，复核意见再驱动返工。仍按同一口径：
**本机没有 Android SDK / 设备，Gradle 构建与 Android/Compose 运行时以 CI 与真机为准**。

## 本轮修了什么

### 跨页面状态

- **搜索作业随页面销毁而中断**：`DualPaneScreen` 的搜索协程挂在 `rememberCoroutineScope()` 上，打开预览/编辑器就取消、结果清零；而菜单注释承诺「搜索继续中，可从 ⋮ →「搜索结果」重新打开」—— 这个承诺以前从来兑现不了。
  现：搜索状态与作业搬进应用级 `BrowserController.search`（`BrowserSearchStore` + `BrowserControllerSearch`），作业跑 `container.scope`；`visible` 由 `results + refineQuery` 派生，结果对话框 / ⋮ 菜单 / 提示条三处计数同源；停止保留结果、清除释放状态，代次守卫 + `searchWriteAllowed` 保证迟到批次不覆盖新结果（含「收尾窗口内清除后结果复活」这个只因搬去 IO 才显形的窗口）。
- **跨进程续跑逐个弹冲突框**：进程被杀后进程内已完成集合消失，重跑同一目录复制时每个已存在目标都问一次。现：由「可续跑记录」重跑且原策略是 `ASK` 时降级 `SKIP`，显式选过 `OVERWRITE`/`KEEP_BOTH` 的照旧；历史行与横幅按策略分叉说明（横幅不再写死某一种策略，避免对其它记录说谎）。

### 复合操作与数据安全

- **S3 目录改名/复制中途失败**：过去只抛裸异常，目标里留半份，重试第一件事 `stat(to)` 把它当冲突 → 用户只能手工删。现：记录本次真正写成功的 key 并回滚，错误文案带目标前缀与数量；**目标侧原本就存在的 key 不进回滚集合**（否则会把用户原有对象删掉），文案区分「已回滚新建的 N 个」与「M 个原本已存在、内容已被覆盖，未删除」；回滚自身失败如实报残留；源不存在报 `NotFound` 而不是「空复制成功」。
- **S3 删源失败改用 `SourceCleanupFailed`**：`TransferTask` 的 MOVE 快路径只认这个类型来标记「已复制、源还在」，之前抛 `Io` 把该语义丢了。
- **S3 断链续读绑定版本**：重开带 `If-Match`（无 ETag 时 `If-Unmodified-Since`），412 明确报「对象已在服务端变化，请重新打开」，总大小变化同报 —— 不再可能把两代内容拼成一个文件。
- **安装包写保护补内容嗅探**：只按后缀会被「改名成 `.zip`」绕过。现建索引时记录 `looksLikeApk`（同目录 `AndroidManifest.xml` + `classes.dex`，或清单 + `META-INF/*.SF`），写入口一并拒绝；普通 zip 内嵌的 `app.apk` 条目仍可写。**行为变更**：签过名的 `.aab`、以及把 apktool 解包产物重打的 zip 现在也会被当成安装包容器而拒写。
- **接收卷写保护补路径折返**：`local://app/../cache/incoming/x` 这类路径以前能绕过（只比 authority）。现先把与 `toFile` 同形的绝对路径折叠 `.`/`..` 再判是否落在接收目录下；符号链接不解析（有意），折返到别处仍可写。

### 常用操作

- **预览页 SYSTEM 模式**：旧页面只写「已交给系统应用打开」，但 `openWithSystem` **从未被调用** —— 选择器根本没弹；同时 ⋮ 菜单里唯一的页内逃生口被删掉了。现：进入时真的拉起系统选择器（失败原因直接显示），并给出按类型计算的「用内置查看器打开（编辑文本 / 渲染预览 / SQLite 浏览…）」入口 + 「再试一次」。
- **底栏时间**：左右时间列改用等宽数字（`fontFeatureSettings = "tnum"`），字符数由 `elapsedLabel` 保证，跨 9:59 / 59:59 不再挤动进度条。
- **书签抽屉拖动**：不再每个 delta 起一个协程互相取消，改为同步累积 + 松手吸附；落点夹取与「没动就不写库」不变。
- **回收站进度不变量**：远端项不再推进 `done`（它不在 `total` 里），保证 `done <= total`；`total` 只累加本批 local 项，local 枚举失败仍为「未知」。

### 工程

- **长操作临时文件**：归档 / APK 转换的临时产物改到 `cache/tmp/zipwork`、`cache/tmp/apkwork`，进程被杀后的残留由启动后 5 秒的后台清理按「mtime < 本进程启动时刻 + 不删本进程登记在用」回收；清理改用 `deleteTreeNoFollow`（不跟随符号链接），并从主线程移走（GB 级残留不再有 ANR 风险）。
- **CI 新增 `lint-core`**：14 个 `core:*` 模块的 lint 基线 job，`continue-on-error`、不进 `needs`、不拖慢发布；等连续几次全绿后再并入门禁（判断标准写在 job 注释里）。
- 清理了 v2.10.1 误提交进仓库的 `.panelfm-tools/runs/**` 工具脚本，并把 `.panelfm-tools/` 加进 `.gitignore`。

## 复核（独立单元读 diff + 变异对照）

| 复核发现 | 后果 | 处置 |
|---|---|---|
| `refineResults` 少传 `nameOf` 实参 | **app 编不过**（尾随 lambda 只绑最后一个参数） | 改全命名实参；把 `BrowserSearchStore` 依赖收窄为 `CoroutineScope`，本机 runner 现在真编译它 |
| `startSearch` 短路（正则错 / 目录内过滤）也开结果对话框 | 旧结果带旧 rootPath 重弹，还盖掉「正则表达式有误」 | `startSearch` 返回 Boolean，仅真起作业时开框 |
| 续跑脚注一律写「将跳过」 | 对 `OVERWRITE` 记录反向说谎 | 按 `record.conflict` 分叉文案，横幅改中性措辞 |
| SYSTEM 模式删掉了唯一页内入口 | 设为系统默认的文件无法在页内查看 | 恢复入口（按类型给具体模式）并真正调用 `openWithSystem` |
| `searchResultsDismissed` 7 写 0 读 | 死状态、KDoc 与实现不符 | 删除 |
| 抽屉松手先清累积值再 `snapTo` | 松手一帧回退 | `snapTo` 成功后才清 |
| `clearSearch` 只在 `searching` 时推进代次 | 收尾窗口内清除后结果复活 | 无条件推进代次 + 统一的写回判据 |
| S3 回滚会删目标侧原有对象 | **用户原有数据消失** | 复制前快照目标 key，回滚只删本次新建 |
| S3 删源失败抛 `Io` | 丢失「已复制、源还在」语义 | 改抛 `SourceCleanupFailed` |
| `sweepWorkDirs` 在 `init` 主线程跑 | GB 级残留可能 ANR | 移到启动后 5 秒的后台清理 |
| 「按龄 3 天」注释与实现相反 | 语义误导 | 改成真实语义（本进程启动前）并删死常量 |
| stdlib `deleteRecursively` 跟随符号链接 | 与项目口径不一致 | 换 `deleteTreeNoFollow` |
| 路径常量 `cache/zipwork` 与注释 `cache/tmp/zipwork` 不一致 | 文档漂移 | 目录真放到 `tmpDir` 下，注释对齐 |
| 远端项推进 `done` | `done > total`，进度条先满 | 远端项不推进 |
| SFTP「两入口同文案」只在测试可达、`mkdir` 里还有第二份状态集 | 纸面契约 | 删死参数、复用 `sftpFailureKind`，测试改为断言真实路径 |

## 本地验证（实际执行）

| 入口 | 结果 |
|---|---|
| `run-all-pure-jvm-tests.ps1`（HTTP/路由/Web UI + v2.7.0 + 传输 + 前台策略 + WebDAV） | 25 / 36 / 23 / 7 / 25 全过 |
| `run-recovery-record-tests.ps1` | **99** 项通过 |
| `run-text-zoom-tests.ps1` | **68** 项通过 |
| `run-preview-crash-tests.ps1` | **58** 项通过 |
| `run-ui-pure.ps1` | **37** 项通过 |
| `check-task-record-migration.py` | 6 项 PASS |
| `check-browser-ext-imports.ps1` | 153 个扩展函数，无缺失 import |
| `actionlint ci.yml` | exit 0 |
| `check-kotlin-syntax-any.ps1` | 43 个改动/新增 Kotlin 文件，`syntax errors = 0` |

定向 runner（不入库，日志在 `.panelfm-tools/runs/`）：协议层 **82**（S3/SFTP 全量）、归档+APK **138**、收件+本地卷 **78**、数据/安装 **121**、预览 **87**、浏览器纯逻辑 **33**、回收站/断点 **15**、连接 **54**；
关键修复均有「回退旧实现必红」的变异对照（含本轮的 S3 回滚、版本续读、内容嗅探、接收卷折返、搜索代次、续跑降级、抽屉累积等）。

## 未验证 / 已知项

**必须 CI 或真机确认**：`app` 编译、Compose/Media3 运行时、`:app:lintDebug` 与新增 `lint-core` 的首次结果；搜索跨页面存活的真机观感；SYSTEM 模式的选择器拉起与「用内置查看器打开」；S3 条件续读在各兼容实现上的行为；回收站在 FUSE/外置卡上的跨卷与 ENOSPC；后台安装通知与国产 ROM 的后台启动策略。

**已知项**：
- S3 `serverSideCopy` 的目标快照是复制开始前的一次扫描：并发第三方在此期间写入的新 key 仍可能被当作「本次新建」而回滚删除（要彻底消除需逐 key `head`，请求数翻倍）。
- S3 无 `onProgress`，大批量复制只有首尾摘要。
- `.aab` / apktool 重打包 zip 现在会被内容嗅探判成安装包容器（有意收紧）；不含 `classes.dex` 也没有 v1 签名的分包（v2/v3-only split）改名成 `.zip` 仍可写。
- `SourceCleanupFailed` 没有 `cause` 形参，原始原因只能写进文案。
- 接收卷写保护的折返判定是词法折叠，经符号链接指向接收目录的写不会拦（有意）。
- 读取链路仍有个别手写循环未统一（`ArchiveVfs` 已收口，其余在预览/编辑器路径）。
- 后台播放仍无 `mediaPlayback` 前台服务与媒体通知；`core/**` 的 lint 目前只是基线 job。
- `cache/apk-digest` 无过期清理（每份约 100 字节）。

**用户可见变化**：
- 搜索会跨页面继续（这是修复本身）；APP 切到后台时搜索仍会继续耗 IO（未加「仅前台搜索」开关）。
- 由「上次中断」记录重跑时，已存在的目标默认跳过（不弹冲突框）；显式覆盖过的记录仍按原策略。
- SYSTEM 模式下打开文件会真的拉起系统选择器，并提供「用内置查看器打开」。
- `.aab` 与 apktool 重打包 zip 在应用内的包内改名/删除/加文件会被拒绝。

## 发布过程中 CI 抓到并修掉的三处

这一轮本地检查（PSI + 六个纯 JVM runner + actionlint）全绿，CI 仍然抓出三条 —— 两条是「本机工具看不见的层」，一条正是本轮新加的 `lint-core` 首次运行就兑现了价值：

| 现象 | 真因 | 处置 |
|---|---|---|
| `:app:compileDebugKotlin` 失败：`Unresolved reference 'item'`（PreviewScreen:188） | 把 `effective` 从 `val` 改回可变时，`remember(item.uri)` 引用了当时还没声明的 `item`（形参只有 `uri`/`request`）。PSI 只做语法解析，查不出作用域。 | 改成 `remember(uri)`，并新增 `check-preview-scope.ps1`：对 preview 下每个 `remember(...)`/`LaunchedEffect(...)` 键的首个标识符检查「是否在更早处声明」，当前 33 个文件 0 嫌疑，自测能复现该 bug |
| `:core:vfs-s3:testDebugUnitTest` 8/8 失败（NPE at `S3Client.kt` 的 parserFactory） | Android 单测里 `android.util.Xml.newPullParser()` 是桩、返回 null；仓库既有 S3 测试都在 `@Before` 把 `S3Client.parserFactory` 换成 kxml2，新写的两个测试类漏了这一步。**本机 runner 给的是 kxml2 实现，所以一直是绿的**。 | 两个测试类补 `@Before/@After`；并加 `-CiStub` 模式（把 `android.util.Xml` 换成「返回 null」的 CI 形态桩）做 A/B：有 setup 13 绿、去掉 setup 8 红，与 CI 报错一一对应 |
| `lint-core` 首次运行报 `NewApi`：`OutputStream.nullOutputStream()` 需要 API 33（ArchiveVfs:1410） | `minSdk = 26`，该 API 在 API 26–32 上会 `NoSuchMethodError`；JDK 21 提供这个方法，所以 138 条纯 JVM 用例全绿也发现不了。 | 换成 companion 里的空 sink，注释写明原因；顺带确认全仓已无 `nullOutputStream` 调用 |

结论写进纪律：**PSI 语法通过 ≠ 能编译；纯 JVM 用例全绿 ≠ Android minSdk 可用。** 前者要靠真实 `compileDebugKotlin`，后者要靠 `lint` 的 `NewApi` —— 这正是本轮把 `lint-core` 作为基线 job 加进来的理由（它第一次运行就抓到了真机崩溃级 bug）。
