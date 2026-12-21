# 第三方组件与许可（PanelFM）

> 本文件记录仓库内**非自研代码 / 资源**的来源与许可证。发布的 APK 里同样包含这些组件。
> 最后更新：v2.0.7（Markdown/CSV 预览：marked + DOMPurify）。

## 1. sora-editor —— 文本编辑器引擎

| 项 | 值 |
|---|---|
| 来源 | https://github.com/Rosemoe/sora-editor |
| 版本 | `io.github.rosemoe:editor:0.24.6`、`io.github.rosemoe:language-textmate:0.24.6`（Maven Central） |
| 许可证 | **LGPL-2.1**（全文见 `third_party/sora-editor/LICENSE-LGPL-2.1.txt`） |
| 使用范围 | 编辑器页面的编辑区：文本渲染 / 输入法 / 滚动 / 查找替换 / 语法着色（`EditorScreen.kt`、`EditorLanguages.kt`） |
| 传递依赖 | `gson`、`jcodings`、`joni`、`snakeyaml-engine`、`jdt.annotation`（随 `language-textmate` 引入，均为其上游许可证） |

**LGPL-2.1 合规说明**：PanelFM 的完整源码公开在
https://github.com/U707T/panelfm-android —— 任何人都可以拿到本仓库源码后，
用自行修改的 sora-editor 版本重新构建 APK（依赖坐标见上表，未做二次封装遮蔽）。
许可证全文随仓库与本目录一并提供。

## 2. TextMate 语法与语言配置（`app/src/main/assets/textmate/**`）

编辑器高亮使用的语法文件与语言配置，全部来自开源编辑器生态（MIT 类许可）：

| 文件 | 来源 |
|---|---|
| `kotlin/` `java/` `javascript/` `python/` `xml/` `html/` `markdown/` | 取自 sora-editor 示例工程 `app/src/main/assets/textmate/`（其上游为 VS Code 生态语法，MIT） |
| `json/` `css/` `typescript/` `shellscript/` | 取自 https://github.com/microsoft/vscode （`extensions/<语言>`，MIT） |
| `c/` `cpp/` `csharp/` `go/` `rust/` `php/` `ruby/` `lua/` `bat/` `diff/` | 取自 https://github.com/microsoft/vscode （`extensions/<语言>`，MIT）；`language-configuration.json` 已按本仓库要求清洗为**严格 JSON**（去注释 / 尾逗号） |
| `yaml/` | 取自 https://github.com/redhat-developer/vscode-yaml （MIT） |
| `darcula.json` `ayu-dark.json` `quietlight.json` `solarized_dark.json`（主题） | 取自 sora-editor 示例工程（对应上游 VS Code 主题：Darcula / Ayu / Quiet Light / Solarized，各自 MIT / Apache-2.0 许可） |

> 说明：这些语法文件只影响编辑器着色；删除它们不会影响其它功能（会退化为纯文本）。
> 若上游许可证有变动，请同步更新本表。

## 3. Office 文档预览（`app/src/main/assets/office/**`）

「文档预览」页（`ui/preview/OfficeScreen.kt`）里的 WebView 渲染栈，全部为宽松许可（无 copyleft）：

| 文件 | 组件 | 版本 | 许可证 | 体积 |
|---|---|---|---|---|
| `vendor/jszip.min.js` | [JSZip](https://github.com/Stuk/jszip) | 3.10.2 | MIT **或** GPL-3.0（本仓库按 **MIT** 使用） | 96 KB |
| `vendor/docx-preview.min.js` | [docx-preview](https://github.com/VolodymyrBaydalka/docxjs) | 0.4.1 | Apache-2.0 | 76 KB |
| `vendor/xlsx.full.min.js` | [SheetJS CE](https://git.sheetjs.com/SheetJS/sheetjs) | 0.20.3（[官方分发](https://cdn.sheetjs.com/xlsx-0.20.3/package/dist/xlsx.full.min.js)，修复旧版原型污染/ReDoS） | Apache-2.0 | 930 KB |
| `vendor/pptx-renderer.es.js` | [@aiden0z/pptx-renderer](https://github.com/aiden0z/pptx-renderer)（浏览器版，自带 JSZip + ECharts） | 1.3.0 | Apache-2.0 | 1.8 MB |
| `vendor/marked.min.js` | [marked](https://github.com/markedjs/marked)（Markdown 解析） | 12.0.2 | MIT | 35 KB |
| `vendor/purify.min.js` | [DOMPurify](https://github.com/cure53/DOMPurify)（Markdown/表格 HTML 清洗） | 3.4.18（官方 npm 包，下载验证 SHA-512 integrity） | Apache-2.0 **或** MPL-2.0 | 28 KB |
| `index.html` / `viewer.js` / `viewer.css` | PanelFM 自写（粘合与样式） | — | 本仓库 | ~9 KB |

许可证全文见本目录（`LICENSE-*.txt` / `LICENSE-jszip-MIT.markdown`）。

**更新步骤**：SheetJS CE 从其[官方 CDN](https://cdn.sheetjs.com/)获取维护版本（旧 npm `xlsx` 包仍停在受影响版本）；其他库从各自官方发行包获取。下载后核对版本、许可证与包完整性，更新 `third_party/office-web/asset-manifest.json` 的来源和 SHA-256，并运行 `tools/preview-tests`。
替换后按 `docs/OFFICE-PREVIEW.md` 的检查清单做一次真机抽验，并同步更新上表版本号。

> 说明：曾评估 `pptx-preview`（体积接近），但其授权条款限定「源码不开放、不得改源码转自有项目」，
> 不符合「开源依赖」的要求，故改用 Apache-2.0 的 `@aiden0z/pptx-renderer`。

## 4. junrar —— RAR 解压（核心库 `core/vfs-archive`）

| 项 | 值 |
|---|---|
| 来源 | https://github.com/junrar/junrar |
| 版本 | `com.github.junrar:junrar:8.1.1`（Maven Central，纯 Java、无原生依赖） |
| 许可证 | **UnRAR License**（宽松但有一条限制：**不得**用它开发 RAR（WinRAR）兼容的压缩器） |
| 使用范围 | `ArchiveVfs`（`core/vfs-archive`）：`.rar` 的列目录 / 浏览 / 解压（RAR4 / RAR5 / RAR7、带口令、分卷），**只读** |
| 传递依赖 | `org.slf4j:slf4j-api`（项目已有 2.0.20） |

**与许可一致的用法**：PanelFM 只把 junrar 用于**读取 / 解压** `.rar`；**不提供也不计划提供
.rar 的创建**（压缩入口保持 zip / 7z / tar 系）。这也与格式现状一致 —— 没有任何开源实现能生成 .rar。

## 5. AndroidSVG —— SVG / SVGZ 渲染（App 模块）

| 项 | 值 |
|---|---|
| 来源 | https://github.com/BigBadaboom/androidsvg |
| 版本 | `com.caverock:androidsvg-aar:1.4`（Maven Central；jar 约 200 KB，纯 Java、无原生依赖） |
| 许可证 | **Apache-2.0**（全文见 `third_party/androidsvg/LICENSE-Apache-2.0.txt`） |
| 使用范围 | 图片查看器里的 `.svg` / `.svgz`：渲染成位图（`ui/preview/SvgDecode.kt`）。只解析与绘制，不执行脚本、不联网 |

> 说明：`BitmapFactory` 不支持 SVG —— 在此之前 `.svg` 分到图片类却打不开。选 AndroidSVG 而不是
> WebView 方案，是为了复用现有的「缩放 / 翻页 / 双击放大」图片查看器，且启动更快、无 JS 引擎成本。


## 6. apksig —— APK 重签（核心库 `core/apk`）

| 项 | 值 |
|---|---|
| 来源 | https://android.googlesource.com/platform/tools/apksig（AOSP） |
| 版本 | `com.android.tools.build:apksig:9.3.1`（Maven Central；jar 约 500 KB，纯 Java、**零传递依赖**，只用 `java.base`） |
| 许可证 | **Apache-2.0**（全文同 `third_party/androidsvg/LICENSE-Apache-2.0.txt`） |
| 使用范围 | 「APKS / XAPK / APKM → APK」合并后的重签：v2 + v3（`minSdk < 24` 时补 v1），并把 `.so` 按 16 KB 页对齐 |
| 备注 | 只做签名，不做验签之外的任何解析；签名材料是本机生成的自签测试证书（见 `docs/APKS-TO-APK.md` §5），仓库里没有任何 keystore |

## 7. Bouncy Castle（bcprov）—— 自签证书与 SSH / SMB 加密

| 项 | 值 |
|---|---|
| 来源 | https://www.bouncycastle.org/java.html |
| 版本 | `org.bouncycastle:bcprov-jdk18on:1.85`（Maven Central；纯 Java） |
| 许可证 | **Bouncy Castle License**（MIT 式宽松许可，允许商用与再分发） |
| 使用范围 | ① `core/vfs-sftp` / `core/vfs-smb` 的加密与密钥处理（既有）；② `core/apk` 里用其 ASN.1 API 直接产出 X.509 自签证书（避免再引 1 MB 的 bcpkix） |

## 8. Maven 运行时依赖（网络协议 / 压缩 / 播放器）

除上面逐条说明的库之外，APK 里还有一批**直接打进包**的 Java/Kotlin Maven 依赖（协议客户端、压缩编解码、
媒体播放、日志门面）。它们全部是**宽松许可（Apache-2.0 / MIT / Public Domain），无 copyleft**，
不涉及源码披露义务。坐标与版本以 [`gradle/libs.versions.toml`](../gradle/libs.versions.toml) 为准，
各模块的实际引用见 `core/vfs-*` 与 `app/build.gradle.kts` 的 `dependencies`。

| 坐标（版本来自 libs.versions.toml） | 许可证 | 用在哪 / 干什么 | 随 APK 分发 |
|---|---|---|---|
| `org.apache.sshd:sshd-core`、`org.apache.sshd:sshd-sftp`（2.20.0） | **Apache-2.0** | `core/vfs-sftp`：SFTP 客户端（口令 / 密钥认证） | 是 |
| `com.hierynomus:smbj`（0.13.0） | **Apache-2.0** | `core/vfs-smb`：SMB2/3 客户端 | 是 |
| `commons-net:commons-net`（3.13.0） | **Apache-2.0** | `core/vfs-ftp` + `app`：FTP / FTPS 客户端 | 是 |
| `com.squareup.okhttp3:okhttp`（5.4.0） | **Apache-2.0** | `core/vfs-webdav`、`core/vfs-s3`、`app`：HTTP(S) 传输层 | 是 |
| `org.apache.commons:commons-compress`（1.27.1） | **Apache-2.0** | `core/vfs-archive`：zip / tar / 7z 读写（与 §4 的 junrar 互补） | 是 |
| `org.tukaani:xz`（1.12） | **Public Domain** | `core/vfs-archive`：`.xz` / 7z 的 xz 编码支持 | 是 |
| `org.apache.commons:commons-lang3`（3.21.0） | **Apache-2.0** | `core/vfs-archive`：commons-compress 的运行时依赖；显式抬到修复版本（3.16.0 有递归类 GHSA 告警，见 toml 注释） | 是 |
| `androidx.media3:media3-exoplayer`、`androidx.media3:media3-ui`（1.10.1） | **Apache-2.0** | `app`：音视频播放器（播放列表 / 倍速 / 后台播放） | 是 |
| `org.slf4j:slf4j-api`（2.0.20，由 sshd / smbj / junrar 传递）、`org.slf4j:slf4j-nop`（2.0.20） | **MIT** | 上述库的日志门面；面板里用 nop 实现，日志不外泄 | 是 |

另外，AndroidX（core-ktx / activity-compose / lifecycle / documentfile / datastore / compose-bom 全家桶）、
Kotlin 标准库与 `kotlinx-coroutines` / `kotlinx-serialization` 也随包分发，均为 **Apache-2.0**；数量多且
版本由 BOM 统一管理，不在此逐一列举，向上游 Apache-2.0 声明即可。

上述库各自还有一层**传递依赖**（清单由它们的 POM 决定，如 sshd / smbj 带入的 slf4j-api、okhttp 带入的 okio），
同样随包分发、同样走上游宽松许可（slf4j MIT、okio Apache-2.0）；这里不钉每个传递依赖的版本 ——
要确认真实清单，以 `./gradlew :app:dependencies --configuration releaseRuntimeClasspath` 的解析结果为准。

**打包规则会去掉上游的声明文件（事实说明）**：`app/build.gradle.kts` 的 `packaging.resources.excludes`
排除了 `META-INF/LICENSE`、`META-INF/LICENSE.txt`、`META-INF/NOTICE`、`META-INF/NOTICE.txt`、
`META-INF/{AL2.0,LGPL2.1}`、`META-INF/DEPENDENCIES`、`META-INF/INDEX.LIST` 等 —— 这些库各自带同名文件，
不排除会在合并 APK 时直接冲突。因此 **上游自带的 LICENSE / NOTICE 文本不进 APK**，归属信息统一记录在本文件
（以及 §1–§7 里逐条给出的来源链接与许可证全文路径）；本文件本身随仓库公开。

> 维护提示：升级 `libs.versions.toml` 里上述任一版本、或新增 Maven 依赖（尤其是 copyleft 许可的）时，
> 同步更新本表；判断依据是各模块 `build.gradle.kts` 的 `implementation(...)`，不是「看起来会用到」。
