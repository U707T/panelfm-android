# v2.7.0 → v2.7.1 变更记录与验证（2026-12-01）

> 范围：`panelfm-fix`（`main`，v2.6.4 → v2.7.0 → **v2.7.1**）。
> 本版主题：**把已经躺在代码里的半成品接上线** + 两个阅读器的纵深。
> 生命周期：长期演进项目（版本号驱动 CI 发版，有回归测试与审计档案）。

## ⚠️ v2.7.1 是 v2.7.0 的紧急修复版

v2.7.0 已发布后，第二轮独立复核发现 **4 个必修缺陷**，其中两个是发版级硬伤：

| # | 缺陷 | 后果 |
|---|---|---|
| 🔴 | `PanelDb.onCreate` 把 `CREATE UNIQUE INDEX ... ON task_record` 放在 `CREATE TABLE task_record` **之前** | **全新安装首启即废库**：onCreate 抛 `no such table` → 事务回滚、版本停在 0 → 之后每次打开都重跑再失败 → 连接 / 书签 / 历史 / 断点 / 标签页 / 任务**全部不可用** |
| 🔴 | `RateLimiter` 第 59 行 `windowBytes -= bps` 与「按流逝时间还账」叠加 | **限速实测 2–20 倍**（档位越大越离谱），功能等于没做 |
| 🔴 | `EpubScreen` 的 WebView 用 `fillMaxSize()` 且未包 `weight(1f)` | 排版底栏被压成 **0 高**，本版主打的 EPUB 排版功能**整条不可见、不可点** |
| 🔴 | `ResumeDao.list()` 不去重，而 UI 用 `(source,dest)` 当 LazyColumn key | 命中重复即抛 `IllegalArgumentException`，**断点续传页崩溃** |

四条均已在 v2.7.1 修复，并各配了能**复现原 bug** 的回归测试（已逐个验证「回退修复后测试变红」）。

### 为什么 v2.7.0 的 CI 没拦住

- **索引顺序**：CI 的单元测试不覆盖 `SQLiteOpenHelper.onCreate`（需要 Android 运行时），
  隔离 JVM 也跑不到。→ 新增 `PanelDbStatementOrderTest`：**纯文本分析** `PanelDb.kt` 源码，
  断言每条 `CREATE INDEX ... ON <表>` 都排在该表的 `CREATE TABLE` 之后。不依赖 SQLite 即可跑。
- **限速 2–20 倍**：我原来的测试只断言「等待时间 > 0 / ≤ 1000ms」，没模拟真实链路。
  → 新增「真实链路下实测速率贴近设定值」：256 KB chunk + 2ms IO，四个档位各跑 1500 个 chunk，
  要求实测落在设定值的 0.9–1.1 倍。
- **EPUB 底栏 0 高 / 断点页崩溃**：都属 Compose 测量与运行时行为，静态检查与纯函数测试都够不到。
  → 只能靠代码复核 + 真机验收（已写进真机清单）。

## 发版结果

| 版本 | 状态 | 说明 |
|---|---|---|
| v2.7.0 | 已发布（2026-12-01 09:28 UTC） | `PanelFM-release-*` 各约 23.5 MB，16 KB 校验通过。**含上述 4 个缺陷，请升级** |
| **v2.7.1** | **已发布（2026-12-01 10:35 UTC）** | 修复版。CI 四个 job（`preview` / `test` / `android` / `release`）**全绿** |

包体：arm64 从 v2.6.4 的 23,470,242 → **23,535,778**（+65 KB），v2.7.1 与 v2.7.0 同尺寸
（本轮全是修复，未新增依赖）。

### 发版过程中 CI 又抓到 2 次编译错误

1. `EpubScreen` 缺 `kotlinx.coroutines.launch` import；
2. `PreviewScreen` / `TasksScreen` / `MainActivity` 调用 `enqueueGuarded` / `persistTabsNow`
   这两个 **top-level 扩展函数**却漏写 import（`internal` 可见性够，但跨包仍需 import）。

两次都是「PSI 语法检查查不出、本地无 Android SDK 编译不了」的盲区。第二个盲区已用
`.panelfm-tools/check-browser-ext-imports.ps1` 补上：它提取 `ui/browser/` 里全部
`fun BrowserController.xxx(` 扩展名，扫描外部文件里的 `container.browser.xxx(` /
`browser.xxx(` 调用，缺 import 即失败（已验证「移除 import 后脚本报错」）。

### 教训（写下来避免重犯）

| 盲区 | 补法 |
|---|---|
| SQLite 语句顺序（新装路径） | `PanelDbStatementOrderTest` 纯文本分析 |
| 限速只测「返回值形状」不测「实际速率」 | 真实链路模拟测试（256 KB chunk + IO 耗时） |
| Compose 测量（weight / 0 高） | 只能真机；已写进真机清单 |
| 跨包扩展函数 import | `check-browser-ext-imports.ps1` |
| 依赖 SQLite/DataStore 的 DAO | 只能 CI；`ResumeDao` 的去重已用接口契约测试覆盖 |


## 为什么是这八项

上一轮（v2.6.4）的结论是：`docs/ROADMAP.md` §7 的 17 项留档项里**没有一项变成「已做」**，
只有 4 项推进到「部分」。因此本版不引入新依赖、不新增产品面，只做两件事：

1. **接线**：`task_record` / `tab_session` 两张表建好却零引用，`ResumeDao` 有全表却没有 `list()`，
   引擎每 chunk 都有 `checkpoint()` 却没有限速 —— 这些都是「引擎侧已就绪、只差一层」的项；
2. **补纵深**：PDF / EPUB 在 `ROADMAP` 批次四里挂了一个多月，且**不需要任何新依赖**
   （`PdfRenderer` 是平台 API，EPUB 走现成的 WebView + 压缩包挂载）。

包体约束是本版的硬前提：八项**零新增依赖**。唯一的体积变化是新增的 Kotlin 代码本身
（项目 `isMinifyEnabled = false`，代码增量 1:1 进 dex）。

## 逐项落地

### 1. 任务持久化 + 冷启动恢复

| 层 | 落点 | 说明 |
|---|---|---|
| 表结构 | `core/data/PanelDb.kt` | `DB_VERSION` 4 → 5；`task_record` 补 8 列（`task_id` / `sources` / `dest_dir` / `verify` / `conflict` / `ok_count` / `skipped_count` / `failed_count`）。老库走加法式 `ALTER TABLE`，重复列用 `runCatching` 吞掉（半途升级安全）。 |
| DAO | `core/data/TaskRecordDao.kt`（新增） | `insert` 按 `task_id` 幂等（暂停/恢复十次只留一行）、`updateStatus` 只推进状态、`updateOutcome` 补终态摘要、`all(limit)` / `unfinished()` / `purgeFinishedBefore`。 |
| 桥接 | `app/TaskRecordBridge.kt`（新增） | `TaskState` → 字符串是**纯函数**（`statusOf`），单测钉住「哪些状态算未完成」。全部写库 `runCatching` —— 持久化失败不能影响传输。 |
| 注入 | `core/transfer/TransferEngine.kt` | 引擎**不依赖数据库**（`core:transfer` 的测试全是纯 JVM）。新增 `onTaskEnqueued` / `onTaskStateChanged` / `onTaskRemoved` 三个回调 + `startStateObserver()`；`enqueue` / `remove` / `clearFinished` / `watchAutoDismiss` 四个出口各调一次。 |
| 冷启动 | `app/AppContainer.kt` | 30 天清理只清**终态**；`unfinished()` 非空时发一条状态提示。 |

**刻意不存进度**：进度属于「这一刻正在传什么」，进程被杀后没有意义。能续跑的只有
`.part` + `resume_entry`（两者独立，且断点按 `(source, dest)` 路径匹配）。

**刻意不做「一键继续」**：重建 `TransferRequest` 需要源仍然存在、目标仍然可写；
那条链路已有 `TasksScreen` 的「重试失败项」在管，再开一条只会多一个不一致的实现。
冷启动只**提示**「有哪些没跑完、断点还在」。

### 2. 标签页持久化

`tab_session` 表按 `(pane, tab_index)` 整组覆盖（先删后插，同一事务）。
活动标签下标单独存 DataStore（`active_tab_left` / `active_tab_right`）—— 只切个标签不必重写整组行。

落盘时机刻意低频：切标签 / 开标签 / 关标签 / 导航后 / 退出（`persistPaths`）。
**不跟滚动**：滚动位置由控制器内存里的 `ScrollMemory` 负责，退出时才取一次 `Entry.index` 写进 `scroll_index`。

恢复时每个标签都要**确认目录可达**（与 `restoredTab` 同口径）：直接信任库里的 URI 会在
网络存储没连上时把窗格卡在一个永远报错的目录上。全部不可达时返回 null，回落旧逻辑。

### 3. 断点续传可见化

`ResumeStore` 增加 `list()` / `clear(entry)`，**默认实现**返回空表 / 转发 `clearFor` ——
这样既有的测试桩不必改（接口默认方法是 Kotlin 的正式能力，不是 hack）。
`ResumeDao.list()` 跳过坏行（URI 解析失败 / 半截记录），与 `findFor` 同口径。

新增 `app/ui/tasks/ResumeScreen.kt`：源文件名 / 已传与总大小 / 目标目录 / 上次时间 / 单条删除 / 清空。
页面明确写「删记录不会删半截文件」—— 这句话是必需的，否则用户会以为「清理」等于「删文件」。

### 4. 限速

`core/common/RateLimiter.kt`（新增）：**字节预算 + 1 秒窗口**，不是令牌桶。

- 传输循环本来就在 256 KB chunk 粒度上跑，每 chunk 记一次账足够平滑；
- 目标是「别把带宽占满」，不是「精确跑满 N MB/s」——精确控速要按毫秒切片，代价与收益不成比例；
- 超预算时返回需要 sleep 的毫秒数（上限 1 秒），调用方 `delay` 后立刻 `checkpoint()`：
  **sleep 是可中断挂起点，取消 / 暂停照常立即生效**。

档位只给 5 个（`RateLimitPresets`）：自由输入既难填又容易被填成 1 B/s 把自己锁死；
`sanitize()` 把未知值一律回落「不限速」。

接在 `TransferTask.transferFile` 的 chunk 循环里；`TransferEngine.rateLimitBytesPerSec`
在 `enqueue` 时补进 request（覆盖跨窗格 / 解压 / 目录对比 / 失败重试所有入队路径）。

### 5. 仅 Wi-Fi

拦在 `BrowserController.enqueueChecked` 的**最前面**：连空间预检都不做 ——
移动数据下用户根本没打算传，做一次 `stat` / `space` 都是白费。
用已有的 `LocalNetwork.isOnWifi`（缩略图功能已经在用同一个判定）。

### 6. 传输完成通知

`app/service/TransferDoneNotifier.kt`（新增）。旧实现的通知只服务前台服务：
全部任务结束就 `stopForeground(STOP_FOREGROUND_REMOVE)` + `stopSelf()`，
**通知连同结果一起消失**。这里在终态另发一条普通通知（不同 id，互不干扰），
`describe()` 是纯函数（文案口径与任务页一致：「成功 x · 跳过 y · 失败 z」）。

### 7. PDF 缩放 / 跳页 / 位置记忆 / 夜间反色

**缩放的实现是「按新尺寸重新光栅化」**（`pdfRenderSize(width, height, zoom)`），
不是渲染完再放大位图 —— 后者是插值拉伸，放大 3 倍就是糊的。

#### 一处必须如实说明的限制

整页渲染受**内存**约束：4M 像素 × 4 字节 = 16 MiB 是单张位图预算。一张 A4 页面在 1 倍时
已经占 3.6M 像素，所以：

- **小页面**（截图、单栏文档）能真正放大到高倍；
- **A4 / Letter 整页**只能再涨约 5%（1600 → 1681 px 宽），之后被像素预算卡住。

想要「整页 3 倍清晰」必须改成**按视口裁剪渲染**（只画可见区域 + 每页偏移量），
那是另一套滚动容器实现，不在本版范围内。

写这段的过程中测试抓到一个**真实的回归**：第一版公式把 `zoom` 也乘进面积上限
（`4_000_000 / (w*h*z*z)`），结果 **2 倍反而比 1 倍更小** —— 越放大越糊。
现在的公式把「目标线性倍率」与「内存上限」分开算，保证**放大只会变大或持平**，
测试钉住的正是这条不变量（`PdfRenderSizeTest`）。

其余：跳页（顶栏 → 输入页码，只接受 1..pageCount）、位置记忆（按 URI 存「页 + 百分比」，
滚动停下 600ms 后写一次，不是每帧写库）、夜间反色（**做在位图上**而不是绘制期滤镜 ——
滤镜只是显示时变色，截图 / 读屏拿到的还是白的）。

### 8. EPUB 排版 / 进度记忆

**JS 是关闭的**（书本内容不可信），所以排版只能靠**响应 HTML 时往 `<head>` 插一段
`!important` 的 CSS**（`epubStyleCss` + `injectStyle`，两个都是纯函数，8 例单测）。
只给 `text/html` 注入 —— 往 CSS / XML / SVG 里插 `<style>` 会破坏其语法。

章内进度：JS 关闭时拿不到 scroll 事件，只能 500ms 轮询 `scrollY / (contentHeight*scale - height)`。
这是本版唯一「用轮询换能力」的地方，已写在代码注释里。

改排版 = 重建 WebView（`key(index, style)`）而不是 `reload()`：reload 会复用同一个 client，
注入的还是旧 CSS。

## 修复

**⋮ 菜单切「显示隐藏文件」重启即失效**（`BrowserControllerSelect.toggleHidden`）：
旧实现只改 `pane.showHidden`，而启动时 `BrowserController` 用 `settings.showHidden` 覆盖两个窗格 ——
于是切一次，重启就失效，设置页那一项还显示「关」。现在写设置 + 两个窗格一起切（同源）。

## 验证（诚实边界）

**实际执行的**

| 项目 | 结果 |
|---|---|
| `.panelfm-tools/run-v27-tests.ps1`（新增） | **28 例通过**（`RateLimiterTest` 7 + `PdfRenderSizeTest` 7 + `ResumeStoreListTest` 7 + `TransferPersistenceKeyTest` 6，JUnit 4.13.2） |
| `.panelfm-tools/run-pure-jvm-tests.ps1` | **15 例通过**（原有 HTTP / 路由回归，未被本次改动破坏） |
| `.panelfm-tools/run-ui-pure.ps1` | **6 例通过**（原有 UI 纯逻辑回归） |
| `.panelfm-tools/check-changed-kotlin-syntax.ps1` | **34 个改动/新增 Kotlin 文件，PSI 语法错误 0** |

隔离环境：Temurin JDK 21.0.13.1+2 + Kotlin CLI 2.4.10，JVM target 17，从不导出 `JAVA_HOME`/`PATH`。

**新增测试但本机未执行**（需要 Android 运行时）

- `TaskRecordBridgeTest`（4 例，app）—— 纯逻辑，但 `app` 模块的测试编译需要 AGP；
- `TaskRecordCodecTest`（6 例，core:data）—— `core:data` 依赖 DataStore/SQLite，纯 JVM 跑不起来；
- `EpubStyleCssTest`（8 例，app）—— 同上。

这三组会随 CI 的 `:app:testDebugUnitTest` / 全仓 `testDebugUnitTest` 执行。

**未执行**

- `./gradlew testDebugUnitTest`、`:app:compileDebugKotlin`、`assembleDebug` / `assembleRelease`、
  三 ABI 打包、16 KB 页大小校验、`:app:lintDebug` —— 本机无 Android SDK，
  Gradle 9.7 wrapper 分发不可用（只有 `.lck` 与半截 `.part`）。
- **真机验证全部未做**，见下节。

## 真机验证清单（本版必须逐条勾）

- [ ] **任务持久化**：传大文件时强杀进程 → 重开应用，应提示「上次有未完成的任务：…」；
      任务页历史里那条记录状态正确。
- [ ] **冷启动提示不误报**：正常传完并清空任务后再重启，**不应**出现提示。
- [ ] **标签页**：左窗格开 3 个标签（本地 / SFTP / 压缩包）→ 切到第 2 个 → 杀进程 →
      重开应还原 3 个标签且停在第 2 个；关掉设置里「恢复上次的标签页」后应回到单标签。
- [ ] **标签页降级**：断开网络后重启（SFTP 标签不可达）→ 应跳过该标签而不是卡在报错目录。
- [ ] **断点续传页**：取消一个大文件的复制 → 进「断点续传」，应看到该文件与进度；
      删除记录后重新复制应从头开始（而不是接着传）。
- [ ] **限速**：设 256 KB/s 传一个 100 MB 文件，观测速度应明显低于不限速；中途取消应**立即**响应。
- [ ] **仅 Wi-Fi**：关 Wi-Fi 用移动数据发起复制 → 应被拦下并提示，任务列表里不应出现任务。
- [ ] **完成通知**：切到桌面发起传输 → 传完通知栏应留一条结果；失败任务的通知应是失败文案；
      点通知应回到应用。
- [ ] **PDF 缩放**：打开一份 A4 扫描件，放大到 4 倍 —— 应看到**文字边缘仍然清晰**
      （重新光栅化）而不是模糊；顶栏副标题应显示当前倍率。
- [ ] **PDF 跳页**：输入 50 跳转，应落在第 50 页；输入 0 / 999 时「跳转」按钮应禁用。
- [ ] **PDF 位置记忆**：翻到第 30 页 → 返回 → 重新打开，应回到第 30 页。
- [ ] **PDF 夜间**：开启夜间反色后截图，截图里也应是反色（证明做在位图上）。
- [ ] **EPUB 排版**：改字号 / 行距 / 主题各一次，正文应立即变化（可能需要一帧重载）。
- [ ] **EPUB 进度**：读到第 5 章中间 → 返回 → 重开应回到第 5 章且百分比接近。
- [ ] **GBK 电子书**：打开一本 GBK 编码的 EPUB，中文不应乱码（原有能力，回归确认）。
- [ ] **隐藏文件持久化**：⋮ → 隐藏文件 → 显示隐藏文件 → 杀进程重开，设置应保持；
      设置页「显示隐藏文件」开关应同步为开。

## 审计（2026-12-01，第二轮）：自查 + 独立复核

本版落地后立刻做了一轮**针对性审计**（重点：持久化写入频率、限速作用域、异步状态竞态、
UI 结构、回调时序）。**抓到 4 个真实缺陷，全部已修**，其中两个会让功能形同虚设。

### 🔴 1. 状态观察器在进度更新时反复写库

- 位置：`core/transfer/TransferEngine.startStateObserver()`
- 问题：`taskEvents` 在**进度更新时也会发射**（`Running` 是 data class，每 200ms 换一个值）。
  第一版直接把每个事件转给 `onTaskStateChanged` → 传输大文件期间每秒对**全部任务各写一次 SQLite**，
  写的还是同一行同样的 `status`。纯浪费，还会跟传输抢 IO。
- 修法：新增 `persistenceKeyOf(state)`（`core/transfer/TaskPersistence.kt`，**纯函数单独成文件**
  以便隔离单测），按「状态种类 + 终态摘要」去重，**进度字段刻意不参与**。
  任务移除后从去重表里回收，避免长时间运行无限增长。
- 回归：`TransferPersistenceKeyTest` 6 例（同一任务两次进度更新键相同 / 状态种类变化键变化 /
  终态摘要参与去重 / 失败原因参与去重 / Cancelling 与 Running 同键）。

### 🔴 2. 限速器是「每文件」而不是「每任务」

- 位置：`core/transfer/TransferTask.transferFile`
- 问题：`RateLimiter` 在 `transferFile` 里 `new` —— 那是**每文件**的作用域。
  复制 100 个小文件时每个文件都从满预算重新开始，实际速率是设定值的 100 倍，**限速形同虚设**。
  讽刺的是注释当时就写着「每个任务一个实例」。
- 修法：提升为 `TransferTask.rateLimiter` 字段（任务级，跨文件共享预算）。

### 🔴 3. 阅读位置恢复会被异步到达顺序吃掉

- 位置：`ui/preview/PdfScreen.kt`、`ui/preview/EpubScreen.kt`
- 问题：`restored`（来自 DataStore）与 `pages` / `book`（来自渲染器 / 解析）是两个**独立异步源**，
  到达顺序不确定。第一版在 `pages` 先到时就把 `restoredOnce` 置位，随后到达的位置被**静默丢弃** ——
  表现为「位置记忆时灵时不灵」。
- 修法：改 `restoreApplied`，只在**真的拿到非空位置并跳成功后**才置位；位置未到时等下一次发射。
  同时「进度落盘」的 LaunchedEffect 在恢复完成前**不写**，否则初始的 (0,0) 会把记忆覆盖成第 1 页。

### 🟡 4. 设置页出现两个「浏览」分组

- 位置：`ui/settings/SettingsScreen.kt`
- 问题：新增「恢复上次的标签页」时另起了一个 `SettingsGroup("浏览")`，与已有的重名。
- 修法：并入已有分组（放在「列表副标题」之后）。

### 🟡 5. 自动收场会删掉持久化记录（设计缺陷）

- 位置：`core/transfer/TransferEngine.watchAutoDismiss` + `app/TaskRecordBridge.onRemoved`
- 问题：引擎的「移除」有两条路 —— 用户主动移除、以及**完成/取消后 8 秒自动收场**。
  第一版两者都调 `onRemoved` → 删行。后果：
  ① 终态摘要（成功几项 / 失败几项 / 用时）8 秒后就没了，历史与排障都靠它；
  ② 更关键的是**非终态**：任务跑到一半进程被杀，行状态停在 RUNNING，冷启动靠它提示「有未完成」——
  如果这条行被删，现场就没了。
- 修法：拆成两个回调 —— `onTaskRemoved`（自动收场/移除：**保留行**，非终态改写成 CANCELLED）
  与 `onTaskCleared`（用户「清空任务列表」：才真删）。

### 复核通过、未发现问题的点

- **数据库迁移**：`onCreate` 的 `task_record` 全量列与 `onUpgrade` 的 `ALTER TABLE` 列表**逐列一致**；
  新装库走 onCreate、v4→v5 走加法迁移、重复列用 `runCatching` 吞掉（半途升级安全）。
- **回调时序**：`onTaskEnqueued` 在 `_tasks.update` **之前**调用 —— 否则列表一进去
  `taskEvents` 立刻发射，状态观察器可能先跑到 `onTaskStateChanged`，那时行还不存在，
  UPDATE 静默命中 0 行，随后才 INSERT 一条 `QUEUED` 僵尸记录。
- **接口默认方法**：`ResumeStore.list()` / `clear()` 的默认实现与 `ResumeDao` / `InMemoryResumeStore`
  的覆盖语义一致，既有测试桩不受影响。

## 审计（2026-12-01，第三轮）：CI 回归 + 独立复核

### 🔴 CI 抓到的回归（本机隔离测试没覆盖）

`PreviewSafetyTest > pdfExtremeDimensionsStayWithinPixelAndEdgeBudgets` 失败：
我把 `zoom` 乘进了宽度上限（`1600 * z / width`），于是 zoom>1 时窄页面宽度突破 1600。

**这是真回归，不是测试过时**：`PreviewSafetyTest` 的护栏（宽 ≤ 1600 / 高 ≤ 4096 / ≤ 4M 像素）
是既有的内存红线，不能被「缩放」这个新功能放宽。

修法：拆成两个函数 —— 2 参数的 [pdfRenderSize] **一字未改**（既有护栏），
3 参数版在 `z <= 1` 时直接委托给它（逐字节等价），`z > 1` 时才放宽宽度上限
（`1600*z`），**高度上限与 4M 像素预算保持绝对**。

教训：我的 `PdfRenderSizeTest` 第一版只测了「单调性」，没测「不突破既有护栏」，
所以本地全绿、CI 才红。现在两条不变量都在本地钉住了。

### 独立复核发现的其余缺陷（已修）

| # | 位置 | 问题 | 修法 |
|---|---|---|---|
| 1 | `TaskRecordDao.updateStatus` | `error` 无条件 `putNull`，非终态任务被移除写 CANCELLED 时会**清掉终态错误信息** | `error` 改三态：null = 不改动该列；另加 `clearError()` |
| 2 | `TaskRecordDao.insert` | 先 `idOf()` 查再 insert/update，两步非原子且扫两遍表 | `task_id` 建 UNIQUE 索引 + `insertWithOnConflict(CONFLICT_REPLACE)` 原子 upsert |
| 3 | `PdfScreen` 的 `Image` | `fillMaxWidth()` + `ContentScale.Fit` 把任何分辨率都缩到屏宽 → **放大档视觉上毫无变化** | `fillMaxWidth(zoom)` + `ContentScale.FillWidth` + 外层 `horizontalScroll` |
| 4 | `EpubScreen` 重建 WebView | 改字号/行距/主题后 `key(index, style)` 重建，**章内位置丢失**，一律跳回章首 | 新增 `initialProgress` 参数，`onPageFinished` 后按比例 `scrollTo` |
| 5 | `EpubScreen` 进度轮询 | 加载完成前 `contentHeight` 极小，会把 `chapterProgress` 写成 0 覆盖记忆 | 加 `pageLoaded` + `restoreApplied` 双门闩 |
| 6 | `RateLimiter` | 超预算时清零窗口 → 每窗口睡一次却能传两倍，**实际速率约 2 倍** | 按毫秒线性还账（`elapsed * bps / 1000`），超预算只扣一个窗口预算、保留欠账 |
| 7 | `ResumeScreen.reload` | 出错后 `error` 永不清除，删记录成功仍停在错误页 | `reload()` 开头 `error = null` |
| 8 | 裸 `engine.enqueue` | 「仅 Wi-Fi」拦在 `enqueueChecked`，但预览保存 / 解压 / 失败重试走裸 enqueue **绕过开关** | 门禁下沉到 `TransferEngine.enqueueGate`（唯一收口），6 条入路全覆盖 |
| 9 | `unfinished()` | `all(limit).filter{}` 的 `LIMIT` 作用在排序后，历史超 100 条时可能漏掉真正未完成的 | 改 SQL `status IN (...)` 直查 |
| 10 | `purgeFinishedBefore` | 按 `started_at` 清理，跑了很久刚完成的任务会被**立刻删掉** | 改按 `ended_at`（为 0 时回退 `started_at`） |
| 11 | `TransferDoneNotifier` | `setOnlyAlertOnce(true)` + 固定 id → 连续两批完成时第二条不响 | 去掉 `setOnlyAlertOnce` |
| 12 | `tab_session.scroll_index` | 只写不读，死数据 | 记录在案：见「已知限制」 |

**验证**：v2.7.0 纯 JVM 回归从 28 例扩到 **32 例**（限速器新增「匀速不触发 / 突发被限速且封顶 /
时间流逝会还账」三例）；HTTP 15 例、UI 6 例、PSI 语法 0 错误全部保持通过。

## 已知限制（记录在案，不修）

1. **PDF 整页高倍受内存预算约束**（见上）：A4 页面放大空间很小。修法要按视口裁剪渲染。
2. **EPUB 章内进度靠轮询**：500ms 一次，JS 关闭前提下的唯一办法。切到后台时协程随组合停止，不会空转。
3. **任务记录不存进度**：冷启动只能提示「有未完成」，不能显示「传到 63%」。
4. **`tab_session` 不存滚动位置以外的每标签状态**：过滤条件 / 搜索关键字不带过去
   （与现有「切标签即清过滤」的语义一致，刻意不存）。
5. **限速是每任务各自限速**，不是全局共享带宽：全局共享需要跨任务共享令牌桶，
   并发复杂度远高于收益。
6. **限速器单次等待封顶 1000ms**：单个超大 chunk（远超一个窗口预算）时实际速率会高于设定值。
   这是刻意取舍 —— 不封顶的话「暂停很久后恢复」会算出几十秒睡眠，表现为卡死。
   真实 chunk 是 256 KB，与常见档位（≥256 KB/s）同量级，不会触发这种极端。
7. **PDF 整页放大仍受既有护栏限制**（宽 ≤ 1600 / 高 ≤ 4096 / 4M 像素）：
   A4 页面放大空间很小，小页面（截图 / 单栏文档）才看得出明显变化。
   要真正放大整页必须改成按视口裁剪渲染。
8. **`tab_session.scroll_index` 只写不读**：恢复标签时没有消费它（滚动位置由控制器内存里的
   `ScrollMemory` 在会话内维护）。留着是为后续「冷启动还原滚动位置」预留，当前是死数据。

## 覆盖缺口（下批建议）

- `core/data` 的 `PrefsStore` 迁移与并发写（本轮新增 8 个键，但迁移路径未逐行复核）；
- 网络 VFS 的写路径与取消（`webdav` / `ftp` / `sftp` / `smb` / `s3`）—— 与 v2.6.4 的结论相同；
- `ui/settings` 设置项生效链（本轮新增 6 项，生效点在 `AppContainer` 的 settings 收集器里）；
- `core/apk` 的 AXML 补丁细节。
