# 全量审计（第二批）+ 缓存发布修复（v2.6.4，2026-11-30）

> 范围：`panelfm-fix`（`fix/audit-20261127`，v2.6.3 / 243 个主源码文件 · 约 5.55 万行，测试 163 文件 · 1.75 万行）。
> 生命周期：**长期演进项目**（版本号驱动 CI 发版，有回归测试与审计档案）。
> 接续 [`AUDIT-2026-11-28-FULL-v2.6.0.md`](AUDIT-2026-11-28-FULL-v2.6.0.md) 的覆盖缺口。
> **未读 ≠ 已审**：本机没有 Android SDK、Gradle 9.7 wrapper 分发不可用（只有 `.lck` 与半截 `.part`），
> 因此**没有跑 `testDebugUnitTest`**；下面「已读」与「未读」严格按实际阅读列出。

## 模块分诊

| 模块 | 等级 | 本批依据 | 结论 |
|---|---|---|---|
| `app/ui/tools`（已安装应用 / 缓存 / 提取） | 🟡 | 缓存发布路径失败回退会就地覆盖旧缓存 | **修 1 处**（见下） |
| `core/transfer` | 🟡 | 取消闸门、checkpoint、MOVE 删源顺序 | 复查未见缺陷 |
| `app/ui/preview` + `ui/editor` | 🟡 | 保存/重载 revision、播放器释放、WebView 销毁 | 复查未见缺陷 |
| `core/vfs-archive` + `core/apk` | 🟡 | 整包重写、临时文件、路径穿越、输出发布 | 复查未见缺陷 |
| `app/tools`（远程管理 HTTP） | 🟡 | 能力 token、客户端上限、超时回收、路径限定 | 抽读通过 |
| `app/ui/browser` 控制器 | 🟡 | 状态写入 CAS、长操作单飞、选择/导航 | 抽读通过 |
| 网络 VFS（webdav/ftp/sftp/smb/s3） | 🟡 | 上传/取消/资源释放 | **本批未逐行读** |

## 问题清单

### 🟡 建议修复

**1. 应用列表缓存「原子替换失败 → 就地覆盖」会破坏旧缓存**

- 位置：`app/src/main/kotlin/com/u707t/panelfm/ui/tools/AppListCache.kt:87-96`（修复前）
- 问题：`resolve → renameTo(tmp, file)` 失败后回退 `tmp.copyTo(file, overwrite = true)`。
  旧文件先被截断再写入字节；若进程在复制中途被杀（或存储写满），`apps-cache.json`
  留下**半截 JSON**，下次启动 `read()` 解析失败 → 缓存丢失，页面重新白屏 1–2 秒。
- 原因与影响：缓存本来只影响首帧，但「文件系统不支持原子 rename」正是最需要保护旧值的场景；
  回退路径把保证丢掉了。仅影响缓存，不碰用户文件与 APK 原件，所以是 🟡 而非 🔴。
- 修复：**已修**（v2.6.4）。同目录 `File.createTempFile` 写完整内容 →
  `Files.move(..., ATOMIC_MOVE, REPLACE_EXISTING)`；不支持原子替换时**保留旧缓存并返回 false**，
  由调用方（`AppsScreen.kt:130` 只检查返回值/用于首帧）自然降级；临时文件在 `finally` 删除。
  加了可注入 `publish` 的 `internal write` 重载，便于 JVM 单测。
- 验证：`AppListCacheTest` 新增「发布失败时保留旧缓存并清理临时文件」——
  8 例全过（隔离 JDK 21 + Kotlin 2.4.10 + JUnit 4.13.2 实际执行，见下）。

### ✅ 做得好的地方（本批复核到的既有保护）

- `core/transfer`：MOVE 先复制、checkpoint 后才删源；取消/暂停竞态有回归用例
  （`TransferRegressionTest` 550–603），`openWrite` 失败路径不泄漏 reader。
- `app/ui/editor`：保存前取文本快照 + revision 校验（`EditorScreen.kt:319-350`），
  写入中继续输入不会被误清 dirty；重载同样校验（354–388）。
- `core/vfs-archive` / `core/apk`：zip 重写先落系统临时文件、`commit` 才发布；
  APK 转换在私有临时目录组装，失败删自己的输出，外部看不到半成品。
- `app/tools/RemoteHttpServer`：能力 token（32 字节随机）+ 客户端数上限 + 10s 头超时 /
  30s 停滞回收 + `toRealPath` 前缀限定；启动失败会关 socket 与调度器。

## 覆盖与验证（诚实边界）

**已读（本批实际逐行/抽读）**
`AppListCache.kt`、`AppListModel.kt`、`AppListCacheTest.kt`、`AppsScreen.kt`（提取/缓存段）、
`BatchRename.kt`（全文）、`BrowserController.kt`（全文）、`AppContainer.kt`（压缩包挂载段）、
`RemoteHttpServer.kt`（启动/停止/客户端段）。

**已由并行只读审查覆盖、结论为「未确认缺陷」但未逐行复核**
`core/transfer`、`core/data`（ResumeDao/ConnectionDao）、`app/ui/preview`、`app/ui/editor`、
`core/vfs-archive`、`core/apk`。这些结论是「在限定关注点内未找到证据充分的缺陷」，
不等于模块已全量审完。

**未覆盖（下批建议）**
1. `core/vfs-webdav|ftp|sftp|smb|s3` 的读写与取消路径；
2. `core/data` 的 PrefsStore 迁移与并发写；
3. `ui/settings` 设置项生效链；
4. `core/apk` 的 AXML 补丁细节。

**实际执行的验证**
- 隔离 JDK 21 + Kotlin 2.4.10 编译 `AppListCache`/`AppListModel`/`AppListCacheTest` 并通过
  **8 例**（`JUnit 4.13.2`，0.198 s）。序列化依赖取自本机 Gradle 8.10.2 自带的 1.6.2 jar，
  与项目声明的 1.11.0 版本不同——**只用于这次 JVM 验证的 classpath**，不进入项目构建。
- `.panelfm-tools/run-ui-pure.ps1`：**6 例通过**（连接意图、编辑器文档操作、媒体播放意图）。
- PSI 语法检查：改动的 2 个 Kotlin 文件 **0 语法错误**。
- **未执行**：`./gradlew testDebugUnitTest`、Compose/AGP 编译、真机验证
  （本机无 Android SDK，wrapper 分发不完整）。

## 优先级

1. 本批修复可直接合入（缓存发布改为原子替换，失败保留旧值）。
2. 下批先读网络 VFS 的写路径与 `PrefsStore`——前者的半成品风险最高，后者影响设置是否生效。
3. 建议在 CI 补一条 `AppListCacheTest` 的门禁（已随 `:app:testDebugUnitTest` 自动执行，无需额外配置）。
