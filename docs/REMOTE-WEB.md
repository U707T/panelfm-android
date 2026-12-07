# 远程管理 Web UI（只读文件浏览器）

> 范围：PanelFM 内置「远程管理」HTTP 服务在电脑浏览器里打开的页面。
> 应用内的 `RemoteScreen`（启动/停止/复制链接）由同一版本的另一项界面改动负责，**本文不含 App 内界面**。
>
> 实现文件：`app/src/main/kotlin/com/u707t/panelfm/tools/RemoteUi.kt`（新增）、
> `app/src/main/kotlin/com/u707t/panelfm/tools/RemoteHttpServer.kt`（重构目录页/资源路由/错误页）。
> 不新增依赖；不使用外部字体、CDN、图标库。

---

## 1. 设计基线（PanelFM MT 蓝）

| 类别 | 浅色 | 深色 |
|---|---|---|
| 强调色 | `#1976D2` | `#42A5F5` |
| 页面底色 | `#F7F7F7` | `#121212` |
| 卡片 / 表头 | `#FFFFFF` / `#F2F2F2` | `#1B1B1B` / `#212121` |
| 主文字 / 次文字 | `rgba(0,0,0,.93)` / `rgba(0,0,0,.60)` | `#d0d0d0` / `rgba(196,196,196,.66)` |
| 描边 | `#E0E0E0`（发丝线）/ `#BBBBBB` | `#3A3A3A` / `#505050` |
| 错误 | `#D93025` | `#FF6B5F` |

- 风格：MT/NP 式紧凑信息密度；白卡 + 发丝线；圆角 12–14px；无重阴影、无渐变；中文文案简洁。
- 字体：系统字体栈（`-apple-system` / `Segoe UI` / `Noto Sans SC` / `PingFang SC` / `Microsoft YaHei`）；
  路径、大小、时间用系统等宽字体 + `tabular-nums`。
- 跟随系统深浅色：只用 `@media (prefers-color-scheme: dark)` 与 `color-scheme: light dark`，
  不做主题切换按钮；`<meta name="theme-color">` 同步浏览器地址栏。
- 文件类型图标为**内联 SVG 雪碧图**（一次定义、每行只放 `<use>`），10 类：
  文件夹 / 图片 / 视频 / 音频 / 压缩包 / 文档 / 代码 / APK / 数据库 / 其他。
  图标只做描边（强调色描边 + 克制辅助色），不做彩色大底板。

---

## 2. 路由与资源清单

所有请求（包括静态资源）都必须先通过 `authorizedRemotePath` 的 capability token 校验；
未授权一律 403 且**不触碰 VFS**。

| 方法 | 路由 | 说明 |
|---|---|---|
| GET | `/{token}/` | 共享根目录 |
| GET | `/{token}/<百分号编码路径>` | 目录页（服务端渲染）或文件响应 |
| GET | `/{token}/<目录>?sort=name\|size\|time&order=asc\|desc` | 服务端排序（无 JS 回退；非法值回退 `name asc`） |
| GET | `/{token}/<文件>?download=1` | 强制 `Content-Disposition: attachment`（也接受 `?download` / `?download=true`） |
| GET | `/{token}/__panelfm/ui.css` | 内置样式，`text/css; charset=utf-8` |
| GET | `/{token}/__panelfm/ui.js` | 内置脚本，`text/javascript; charset=utf-8`，页面用 `defer` 加载 |
| GET | 其它 `/{token}/__panelfm/...` | 404，不落到 VFS |
| — | 非 GET | 405（保持原行为） |

- **保留命名空间**：`/{token}/__panelfm/` 只提供内置资源。共享根目录里真实存在的同名文件/目录
  不会出现在页面里，也无法通过该 URL 访问（已知限制，见 §7）。
- 静态资源先做 token 校验、不读 VFS；`Cache-Control: no-store`（token 每次启动轮换，避免旧资源缓存）。
- 目录页的排序链接、面包屑链接、下载链接全部由服务端生成；目录页本身**不依赖 JS**。
- 文件响应同样带 `Content-Security-Policy`（inline 预览时尤其重要）；下载流沿用原有 64 KiB 分块与
  并发/超时/撤销逻辑（`Client.job`、`progressAt`、`MAX_CLIENTS=8`、10s 头超时、30s 停滞撤销均未改变）。

---

## 3. CSP 与安全边界

### 3.1 响应头

所有 HTML/CSS/JS/错误页响应统一带：

```text
Content-Security-Policy: default-src 'none'; style-src 'self'; script-src 'self'; img-src 'self' data:; base-uri 'none'; form-action 'none'; frame-ancestors 'none'
X-Content-Type-Options: nosniff
Cache-Control: no-store
Referrer-Policy: no-referrer
Connection: close
```

- 页面**没有内联 `<style>`、内联 `<script>`、`style="..."` 属性或 `onclick/onerror` 等内联事件处理器**；
  不用 `<form>` 提交（`form-action 'none'`），搜索靠 JS 在已渲染 DOM 上过滤。
- 唯一的内联资源是 favicon：`data:image/svg+xml`（静态 logo）。它避免浏览器去请求不带 token 的
  `/favicon.ico`（那会被 403 并产生控制台噪音）；`img-src 'self' data:` 已放行。
- 不引用任何外部源；`default-src 'none'` 兜底，`style-src`/`script-src`/`img-src` 只放行 same-origin 与 data: 图片。

### 3.2 注入与转义

- 文件名、路径、面包屑、错误页路径全部经 `escapeHtml`（`& < > " '`）后写入 HTML；
  `href` 先按路径分段做 `urlEncodePath`（`URLEncoder` UTF-8，`+`→`%20`）再 `escapeHtml`。
- 不使用字符串拼接构造 SQL/正则；URL 解码后仍走 `normalizeRemotePath`（拒绝 `..`、`\`、NUL、控制字符），
  再落到 VFS。`authorizedRemotePath` 的 token 比较使用 `MessageDigest.isEqual`，且 token 校验先于路径解析。
- `Content-Disposition` 的文件名：ASCII 回退 + RFC 5987 `filename*=UTF-8''...` 百分号编码；
  CR/LF/控制字符在回退中被替换、在 `filename*` 中被 `%0D%0A` 编码，**不可能注入响应头**。
- 错误页只展示请求路径，不展示异常消息、VFS 绝对路径或堆栈；未授权 403 返回空 body。

### 3.3 inline 预览白名单（按扩展名，不信任 VFS mimeType）

| 类型 | 扩展名 | Content-Type | Disposition |
|---|---|---|---|
| 图片 | png / jpg / jpeg / gif / webp / bmp / avif / ico / heic / heif | `image/*` | inline |
| PDF | pdf | `application/pdf` | inline |
| 纯文本 | txt / log / md / markdown / csv / tsv / ini / cfg / conf / yaml / yml | `text/plain; charset=utf-8` | inline |
| 音频 | mp3 / m4a / aac / ogg / oga / wav / flac / opus | `audio/*` | inline |
| 视频 | mp4 / m4v / webm / ogv / mov | `video/*` | inline |
| 其它（含 HTML / SVG / JS / XML / APK / 压缩包 / 未知） | — | `application/octet-stream` | **attachment** |

- **SVG 不在图片白名单**（可携带脚本），HTML/JS/XML 等一律附件；`?download=1` 可对任意白名单类型强制附件。
- 视频/PDF 是否能在浏览器内播放/阅读取决于浏览器自身解码器；不支持时浏览器会回退为下载。
- 服务端不支持 Range/206，因此 inline 视频的拖动进度条能力有限（见 §7）。

---

## 4. 页面结构与交互

```
品牌头部（PanelFM · 远程浏览 · 只读共享）
面包屑（可点，含根目录；移动端横向滚动）
页面标题（当前目录名）+ 等宽路径（超长省略，title 可看全）+ 项数徽标
工具条：搜索过滤 | 排序（名称/大小/时间）+ 升降序按钮
文件列表卡片：表头（名称/大小/修改时间/操作）+ 数据行
  - 目录行：文件夹图标、名称带 `/`、进入箭头
  - 文件行：类型图标、名称、右对齐等宽大小、右对齐修改时间、下载按钮
空目录状态 / 过滤无结果状态 / 错误页
页脚（PanelFM · 只读共享 · 仅限可信网络）
```

- **服务端渲染**：目录行本身就是数据源（`data-name` / `data-dir` / `data-size` / `data-time`），
  不额外注入整目录 JSON；几千项目录不会产生第二份数据副本。
- **基础浏览不依赖 JS**：目录/面包屑/下载链接均为真实 `<a href>`；排序链接带
  `?sort=&order=`，禁用 JS 时点击表头或工具条会由服务端重新排序。
- **JS 增强**（`ui.js`）：
  - 搜索框在已渲染行上即时过滤（60ms 防抖，匹配名称；`/` 聚焦搜索框，`Esc`/清除按钮清空）；
  - 点击表头或工具条排序：DOM 内重排（不刷新、不发请求），`history.replaceState` 同步 URL，
    同时更新 `aria-sort`、`aria-current`、排序方向图标与“x / N 项”计数；
  - JS 与 Kotlin 使用**同一条逐字符名称比较**（大小写不敏感 + 数字自然排序，`file2` 在 `file10` 前），
    保证“点击排序”和“无 JS 刷新排序”结果一致；
  - 过滤无结果时显示独立空态与“清空筛选”，不影响 `hidden` 行的下载链接。
- 移动端（`max-width: 720px`）：表头隐藏，每行降级为卡片（名称占整行，大小/时间在第二行，
  操作按钮右侧固定），不产生横向滚动；搜索框独占一行，排序组换行。
- 无障碍：`<table><caption class="sr-only">`、`th scope`、`aria-sort`、`aria-current`、跳过链接、
  `:focus-visible` 焦点环、`prefers-reduced-motion` 降级。

---

## 5. 改动文件

| 文件 | 改动 |
|---|---|
| `app/src/main/kotlin/com/u707t/panelfm/tools/RemoteUi.kt` | **新增**：CSS/JS 字符串资源、SVG 雪碧图、目录页/错误页渲染、排序与查询参数解析、文件类型/预览白名单、`Content-Disposition`、HTML/URL 转义、时间格式化 |
| `app/src/main/kotlin/com/u707t/panelfm/tools/RemoteHttpServer.kt` | 目录页改为结构化渲染；新增 `__panelfm` 资源路由；CSP 扩展 style/script/img；错误页；inline/attachment 策略；`?download=1`；`escapeHtml`/`urlEncodePath` 迁到 `RemoteUi` |
| `app/src/test/kotlin/com/u707t/panelfm/tools/RemoteWebUiTest.kt` | **新增** 8 个回归测试 |
| `.panelfm-tools/run-pure-jvm-tests.ps1` | 源文件列表加入 `RemoteUi.kt` / `RemoteWebUiTest.kt`，JUnit 类列表加入 `RemoteWebUiTest` |
| `docs/REMOTE-WEB.md` | 本文档 |

本文的 Web 侧重做未改动 `ui/tools/ToolsScreens.kt` 的应用内页面、`CHANGELOG.md`、
`app/build.gradle.kts`、`.github/**`、`assets/**`；版本号、变更日志与提交由根任务统一完成。

---

## 6. 测试与人工验收

### 6.1 纯 JVM 回归（必须跑）

```powershell
# 从工作区根目录
pwsh -File .panelfm-tools/run-pure-jvm-tests.ps1
```

- 真实 `RemoteHttpServer` 通过 loopback socket 收发，MemoryVfs 桩不复制业务代码。
- 当前结果：**23 tests passed, 0 failed**（原 15 项 + 新增 8 项）：
  - `RemoteHttpServerTest` / `RemoteHttpPathTest`：原授权、token 轮换、live reader 撤销、行解析边界、
    解码与穿越拒绝全部保持通过；
  - `RemoteWebUiTest`：
    1. 授权后 CSS/JS 200 + 正确 Content-Type + CSP（无 `unsafe-inline`/`unsafe-eval`），且不触碰 VFS；
    2. 未授权（资源/页面/错误 token）一律 403 且 VFS 计数为 0；
    3. 目录页含条目/面包屑/排序表头，危险文件名 `<script>...` 被转义、href 百分号编码、无内联事件；
    4. `?sort=size&order=desc` 等行序正确，非法参数回退名称升序；
    5. 白名单类型 inline、HTML/SVG/JS/ZIP 强制附件、`?download=1` 强制附件、中文文件名 RFC 5987；
    6. 缺失路径 / 目录读取失败 / 文件读取失败 / 权限拒绝返回可读错误页（权限拒绝为 403 且不泄露异常原文），
       保留命名空间 404 不触碰 VFS；
    7. 转义/响应头注入防护、预览白名单、排序参数、时间格式；
    8. 目录优先、数字自然排序、5000 行上限与名称长度预算截断。
- PSI 语法检查：`pwsh -File .panelfm-tools/check-changed-kotlin-syntax.ps1` → 0 syntax errors。

### 6.2 Playwright 渲染验收（本机 Chrome）

方法（仅本地，不提交）：编译上述测试源得到 `http-regressions.jar`，另写一个一次性 Kotlin main
（真实 `RemoteHttpServer` + MemoryVfs 目录树，`preview-fmt` 目录用真实 `Fmt.kt` 影子覆盖测试桩，
使大小显示与 App 一致），启动 loopback 服务后用 Python Playwright 1.62 + 本机 Chrome
（`channel="chrome"`）访问真实 URL 截图/取值。临时文件与截图在
`.panelfm-tools/runs/remote-web-a1ed8a8b85cc495e97c5c324a93bc480/`（**不在仓库内**）。

截图清单（同目录）：

| 文件 | 内容 |
|---|---|
| `desktop-light.png` / `desktop-dark.png` | 桌面 1440 宽，浅/深色根目录 |
| `mobile-light.png` / `mobile-dark.png` | 390×844，浅/深色卡片式行 |
| `desktop-subdir-light.png` | 子目录（面包屑 / 当前目录） |
| `desktop-light-filter.png` | 搜索“报告”后 1/18 项 |
| `desktop-light-sorted-size-desc.png` | 点击“大小”降序（目录优先、文件按大小降序） |
| `nojs-desktop-light.png` | 禁用 JS：18 行、18 个文件链接、14 个下载链接正常渲染 |
| `empty-light/dark.png` | 空目录状态 |
| `error-light/dark.png` | 404 错误页（含返回根目录按钮） |

实测指标（`render-results.json` / `render-states.json`）：

- 根目录 18 行；CSS/JS 均 200；控制台错误 0；无失败请求；桌面/移动端 `scrollWidth <= innerWidth`（无横向溢出）。
- 行高：桌面 46px；移动端卡片约 58.75px；浅色 `body` 背景 `rgb(247,247,247)`，深色 `rgb(18,18,18)`。
- 搜索过滤：1 / 18 项；无结果空态出现；点击“大小”两次在升序/降序间切换，URL 同步为 `?sort=size&order=...`。
- 深色/浅色截图中强调色分别为 `#42A5F5` / `#1976D2`；图标按类型着色（图片绿、视频红、音频紫、
  压缩包橙、代码蓝、数据库青、APK 绿）。
- 截图只用于观感验收；分辨率/缩放与真实设备可能不同。

### 6.3 真机 / 浏览器验收清单

- [ ] Chrome / Edge / Firefox 桌面：浅色 + 深色系统主题各看一遍。
- [ ] 手机浏览器（Android Chrome / iOS Safari）：390px 左右无横向滚动，行卡片可点，长文件名省略。
- [ ] 禁用 JavaScript：目录可进入/返回、面包屑可点、文件可下载；表头排序仍可切换。
- [ ] 中文、空格、`+`、`#`、`&`、引号、emoji 文件名可正常显示与下载；`<script>` 文件名不执行。
- [ ] 搜索：中文、大小写、数字（`file2`/`file10`），`/` 聚焦、`Esc` 清空。
- [ ] 排序：名称/大小/时间 × 升/降序；目录始终优先；无大小/时间的项排在最后。
- [ ] 图片/PDF/txt/mp4 直接 inline 预览；HTML/SVG/JS/XML/APK/ZIP 下载；`?download=1` 对图片强制下载。
- [ ] 下载中文文件名在浏览器中显示正确（非乱码）。
- [ ] 停止/重启服务后旧 token 链接 403；未授权访问静态资源 403。
- [ ] 打开包含 5000+ 项的目录：页面有截断提示，搜索/排序只作用于已显示项，滚动流畅。
- [ ] 浏览器控制台无 CSP 违规、无 4xx（错误页本身的 404 除外）。

---

## 7. 已知限制

1. **超大目录渲染策略**：单页最多 5000 行，另有约 100 万字符的文件名总预算；超过时页面提示
   “仅显示前 N 项（共 M 项）”。筛选/排序只在已渲染行内生效；未显示的文件仍可通过直接 URL 访问。
   这是“响应体有界 + 浏览器可承受”的折中，不做服务端分页（保持无状态、无后端目录缓存）。
2. **无 Range/206**：沿用原有整文件流式下载；inline 视频拖动进度条受限，浏览器断点续传也不支持。
   文件响应仍按 64 KiB 分块流式写出，不会把大文件读进内存。
3. **inline 预览取决于浏览器**：PDF 依赖内置阅读器，mkv/avi 等未列入白名单格式会直接下载；
   文本预览统一 `text/plain`，无语法高亮。
4. **保留命名空间遮蔽**：共享根目录下真实名为 `__panelfm` 的条目不会被列出/访问。
5. **仅 GET**：HEAD/OPTIONS/POST 返回 405；无上传/删除/重命名等写操作（只读共享）。
6. **时间格式固定** `yy-MM-dd HH:mm`（与 MT 列表默认一致），不读取 App 的“显示秒”设置。
7. **名称排序不做本地化 collation**：中文按 Unicode 码位、数字按数值；Kotlin 与 JS 使用同一算法，
   因此点击排序与无 JS 刷新排序一致，但与“拼音排序”不同。
8. **错误状态语义**：授权路径的符号链接/越界检查失败会返回 404 错误页（有意隐藏存在性）；
   `meta.isSymlink` 直接命中（竞态）时仍是空 body 403；未授权始终 403 空 body。
9. **安全边界不变**：URL 中的 capability token 即访问凭据，页面 `Referrer-Policy: no-referrer` 且不写入
   日志；仍应只在可信局域网使用、不转发链接。
