# PanelFM · Android 双窗格文件管理器

MT 管理器风格的**双窗格文件管理器**，Kotlin + Jetpack Compose 原生实现，专注「文件管理 + 查看预览」。

**边界**：不含逆向工程能力（DEX / Arsc / AXML 编辑、加固、插件、Root / Shizuku 注入）。
唯一涉及安装包内部的是 **APKS / XAPK / APKM → APK**（合并 base 与 ABI 分包、补清单、内置测试证书重签，
见 [`docs/APKS-TO-APK.md`](docs/APKS-TO-APK.md)）。

[最新版本与下载](https://github.com/U707T/panelfm-android/releases/latest)

```
包名      com.u707t.panelfm
版本      3.0.0 (171)
minSdk    26（Android 8.0）
targetSdk 37
产物      PanelFM-release-{arm64-v8a, armeabi-v7a, x86_64}.apk
```

## 功能

- **双窗格**：左右独立目录 / 交换 / 各自记忆滚动位置；标签页与书签底部抽屉；6 套配色主题
  （MT 蓝 / 墨笺 / 黛青 / 松烟 / 赭石 / Linear），深色模式独立配色。
- **浏览**：路径栏层级菜单与长按复制；多选 / 滑动区间选择；通配符过滤、按名或内容搜索
  （通配符 / 正则）；列表缩略图（图片采样、视频首帧、本地 APK 图标）。
- **文件操作**：复制 / 移动 / 删除（回收站）/ 重命名 / 批量重命名 / 新建 / 压缩 / 解压 /
  修改权限；APK 单击信息卡片，长按「转为 APK」。
- **传输**：进度模态框（暂停 / 取消 / 后台）、独立任务页、限速五档、仅 Wi-Fi、断点续传页；
  任务记录在进程被杀后可恢复，标签页重启还原，完成 / 失败发系统通知。
- **预览**（只读、不联网、不写回）：图片缩放与翻页；音视频播放器（进度 / 音量 / 亮度手势、
  播放列表、倍速、后台播放）；PDF 缩放 / 跳页 / 阅读位置记忆 / 夜间反色；EPUB 排版与进度；
  Office（docx / xlsx / xls / pptx / ods / fods）、Markdown、CSV；SQLite 表浏览；
  字体、SVG、压缩包；文本交给编辑器。
- **编辑器**：sora-editor，22 种语言语法着色；查找替换、编码识别与转码、格式化、行操作、
  JSON / XML 校验；大文件自动流畅模式与打开档位。
- **工具箱**：Ping / DNS / HTTP、摘要与编解码、文本对比、局域网扫描与端口探测、已安装应用、
  远程管理（只读网页分享，见 [`docs/REMOTE-WEB.md`](docs/REMOTE-WEB.md)）。
- **打开方式**：其他应用的 `content://` 文件可直接交给 PanelFM 预览；编辑只改缓存副本，
  可保存到当前窗格（见 [`docs/OPEN-WITH.md`](docs/OPEN-WITH.md)）。

### 存储与协议

| 类型 | 说明 |
|---|---|
| 本地 | 外部存储直访与「接收文件」缓存卷（不含 SAF 目录挂载） |
| 网络 | WebDAV；FTP / FTPS；SFTP（密钥 / 口令）；SMB；S3（自实现 SigV4，兼容 MinIO / OSS） |
| 压缩包 | zip / tar / tar.gz / tar.bz2 / tar.xz / 7z / rar 只读挂载；zip 可读写 |

## 构建

环境：JDK 21、Android SDK（compileSdk 37）。

```bash
./gradlew testDebugUnitTest --offline        # 全仓单测
./gradlew :app:compileDebugKotlin --offline  # 改 UI 时最快的语法检查
./gradlew assembleDebug --offline            # 本地出包（三 ABI）
```

前端预览测试（Node.js 24 / pnpm 11）：
`pnpm --dir tools/preview-tests install --frozen-lockfile --ignore-scripts && pnpm --dir tools/preview-tests test`。

`key.properties`（且 `storeFile` 指向的 keystore 真实存在）缺失时：`assembleDebug`、单测、lint 都不受影响；
`assembleRelease` / `bundleRelease` / `installRelease` 等**出 release 产物的任务当场失败**（本地与 CI 同口径，
见 `app/build.gradle.kts` 的 `taskGraph.whenReady`）—— **不会回落 debug 签名**，也拿不到未签名的 release 包。
**release 一律由 CI 构建**，不在本地出包。

## 发版

改 `app/build.gradle.kts` 的 `versionName`（带 `-rc` 后缀 → prerelease）→ 顶部加 `CHANGELOG.md` 版段 → push `main`。
CI 依次执行单测、preview 测试、lint、三 ABI release 构建、**16 KB 页大小校验**，然后创建 tag 与 Release
（Release 备注由 CI 从 `CHANGELOG.md` 对应版段自动截取）。
发布是幂等的：tag 已存在且就指在本次提交上 → 补传 / 覆盖附件并刷新备注；tag 指向别的提交（改了代码没 bump 版本）
→ 只给 `::warning::`，不覆盖已发布版本。真要创建 Release 时，`versionCode` 必须大于上一个 tag 的 `versionCode`
（只在「本次要新建 Release」这条路径上校验；Release 已存在、走补传时跳过）。
`core/**` 的 14 个模块另有 `lint-core` job，目前只「收集基线」（`continue-on-error`，不进 `release` 门禁）。

## 工程结构

```
app/            Compose UI 与业务编排（browser · preview · editor · tools · settings）
core/vfs-*      VFS 抽象与本地 / WebDAV / FTP / SFTP / SMB / S3 / 压缩包
core/           公共层：common · model · data · transfer · apk · ui
```

## 文档

- [选择 / 多选模型](docs/SELECTION-MODEL.md) · [编辑器架构](docs/EDITOR-ENGINE.md) · [预览适配](docs/PREVIEW-UX-2026-12-07.md)
- [Office / Markdown / CSV](docs/OFFICE-PREVIEW.md) · [SQLite / EPUB 阅读器](docs/READERS.md) · [打开方式](docs/OPEN-WITH.md)
- [APK 信息卡片](docs/APK-INFO.md) · [APKS / XAPK / APKM → APK](docs/APKS-TO-APK.md) · [远程管理 Web](docs/REMOTE-WEB.md)
- [WebDAV 超时 / 断线重连](docs/WEBDAV-RECONNECT.md)
- [v2.10.0 全量审计与修复](docs/AUDIT-2026-12-22-FULL-v2.10.0.md)
- [v2.10.1 第二轮审计与修复](docs/AUDIT-2026-12-22-ROUND2-v2.10.1.md)
- [v2.10.2 第三轮审计与修复](docs/AUDIT-2026-12-22-ROUND3-v2.10.2.md)
- [v2.10.3 第四轮审计与修复](docs/AUDIT-2026-12-22-ROUND4-v2.10.3.md)
- [v2.10.4 第五轮审计与修复](docs/AUDIT-2026-12-22-ROUND5-v2.10.4.md)
- [v3.0.0 连接级「允许写入管理共享」开关](docs/FIX-2026-12-23-SMB-ADMIN-WRITE-v3.0.0.md)
- [审计归档与索引](docs/archive/README.md) · [变更记录](CHANGELOG.md)

## 第三方与声明

sora-editor（LGPL-2.1）、TextMate 语法（MIT）、docx-preview / SheetJS / pptx-renderer / marked /
DOMPurify（宽松许可）；来源、版本与许可证全文见
[`third_party/THIRD-PARTY-NOTICES.md`](third_party/THIRD-PARTY-NOTICES.md)。

仅供个人学习与自用，请自行确认符合当地法律法规。与 MT 官方无任何关联；回收站为 PanelFM 自加能力。
