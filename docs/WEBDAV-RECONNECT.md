# WebDAV 超时 / 断链自动重连

移动网络切换、Wi-Fi 休眠、反向代理掐空闲连接都会让 WebDAV 的 TCP 连接在**请求中途**失效。
旧实现把这类故障直接当成致命错误：列表刷新失败、视频/文本读到一半报错，用户只能退出存储再重进。
现在 `core/vfs-webdav` 对**只读请求**和**流式读取**自动重连；写请求保持「明确失败、由上层重试」的语义。

## 重试范围与节奏

| 项目 | 行为 |
|---|---|
| 适用请求 | 只读请求：`PROPFIND` / `GET` / `HEAD` / `OPTIONS`（实现见 `WebDavVfs.retryingRead`） |
| 可重试故障 | `SocketTimeoutException`；连接被重置 / 中断（`SocketException` 的 reset / broken pipe / connection abort，含系统本地化文案）；`EOFException`、`unexpected end of stream`、`stream was reset` 等对端提前关流 |
| 次数 | 最多 3 次尝试 = 首次 + 2 次重试 |
| 退避 | 第 1 次重试前 200ms，第 2 次重试前 500ms（`DavReconnect.retryDelayMs`） |
| 连接 | 每次重试重新发起请求；失败的连接由 `close`/OkHttp 丢弃后新建。**不主动清空连接池**，避免误伤同时进行的传输 / 播放（只有 `connect()` 最终失败时清一次空闲连接） |

判定口径集中在 `DavReconnect.kt`（纯 Kotlin、不依赖 Android / OkHttp），已覆盖 cause 链：
`VfsException.Network` 包着真实 `IOException` 时也能识别。

## 绝不重试

- **HTTP 状态类结果**：401 / 403 / 404 / 409 / 507，以及其他 4xx/5xx 与 `VfsException.ProtocolError`
  （服务器已经明确答复，重试只会把原因拖成「白等 700ms 还是同一个错」）；
- `UnknownHostException`（域名 / 网络配置不正确）；
- 用户取消（`CancellationException`、`IOException("Canceled")`）；
- 编程错误（NPE、IllegalStateException 等）。

## DavReader：从断点续读

顺序读（`VfsReader.read`）中途断链时：

1. 丢弃当前 `response` / `stream`，用 `Range: bytes=<position>-` 重新 GET；
2. 连续失败达到 **3 次且期间没有任何字节进展** 才失败；任何一次成功读到字节都会清零计数；
   `seek()` 到新位置也会清零（新位置是全新一次读取）；
3. 已解析出的文件总大小（`size`）在重连后保留，不被新响应覆盖；
4. 服务器忽略 Range、对 `position > 0` 返回 200 时仍按原逻辑**明确报错**，绝不把从文件头开始的
   错位数据交给预览 / 编辑器；
5. 失败文案面向用户，例如
   `读取中断：已重连 2 次，可重试（…）`（`VfsException.Network`，Kind 为 `TIMEOUT` / `UNREACHABLE`）。

`readFullyAt`（固定 Range 的位置读）遇到可重试 IO 会自动**重试一次**，重新发 Range 请求；
它不移动共享读指针。

## 会话状态

- 网络失败后会话状态置为 `VfsState.Error(<面向用户的原因>)`；
- 之后任何成功的请求（连接探测 / 列表 / 读取 / 上传完成）把状态恢复为 `VfsState.Ready`；
- 浏览器刷新 / 导航会调用 `connect()`：状态为 Ready 时**不发请求**直接返回；为 Error 时重新探测。
  因此网络恢复后用户点一次刷新即可恢复，不需要退出重进。

## 测试

- `DavReconnectTest`：可重试分类（超时 / reset / 本地化文案 / EOF / UnknownHost / 取消 / 连接拒绝）、
  次数上限、退避递增与封顶。纯 JVM，可本地跑：
  `pwsh -File .panelfm-tools/run-webdav-tests.ps1`
- `DavReconnectRegressionTest`（MockWebServer）：`connect()` 只探测一次、首个 PROPFIND 断链后重试成功、
  Reader 断链后 `Range` 续读拼出完整内容、连续无进展 3 次才失败、401 不重试、
  `readFullyAt` 重试一次并恢复会话状态。由 CI 的 `testDebugUnitTest` 执行。

## 仍存在的限制

- **上传（PUT）不自动重试**：请求体是流式的，中途失败可能已在服务端留下半截临时文件；
  盲目重发会重复写数据。失败仍按原逻辑清理临时文件并报错，由传输引擎决定是否续传。
- **服务器不支持 Range 时只能报错**：流式续读依赖 `Range: bytes=<pos>-`；服务器忽略 Range
  （返回 200）或返回错误的 `Content-Range` 时，为避免错位读，会直接报协议错误。
- **未知总大小时的「干净截断」无法识别**：没有 `Content-Length` / `Content-Range` 时，对端正常
  `close` 与真正读到文件尾无法区分；只有已知总大小时才会把提前 EOF 当作断链重连。
- 重连只解决「连接级」故障；认证过期、服务器 5xx、权限变化仍按明确错误上报。
