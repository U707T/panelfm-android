# v3.0.0：连接级「允许写入管理共享」开关（第五轮收尾）

基线：`a899215`（v2.10.4 / 170）。目标版本：v3.0.0 / 171。

## 起因

第五轮把 SMB 管理共享（`C$` / `D$` / `ADMIN$`）改成默认只读，只留了一个连接选项
`smbAllowAdminWrite` 作为出口（见[第五轮记录](AUDIT-2026-12-22-ROUND5-v2.10.4.md)）。
问题是**界面上没有任何地方能填这个键**：用户撞到只读护栏后，提示让他「在连接选项里填
`smbAllowAdminWrite=true`」，而连接编辑页里没有对应入口 —— `D$` 这类纯数据盘的写入
对普通用户等于不存在。第五轮记录里也把它列为待办（「勾选框待 UI 批次」）。

另外工作树里留了一次只写了一半的改动：`ConnectionFormLogic.kt` 里有两个
`smbAdminWrite*` 纯函数，没有任何调用点。本次把这一批补完。

## 改动

### 1. 开关本身（app）

| 位置 | 内容 |
|---|---|
| `ConnectionEditState` | 新增 `smbAdminWrite`，初值经 `smbAdminWriteEnabled` → core `SmbConfig.optionFlag`。**不是** `== "true"`：库里手填 `1` / `yes` / `on` 的连接必须回填成打开，否则保存一次就把键丢掉 |
| `buildOptions()` | SMB 分支只在打开时写 `"true"`；关闭不写键（`SmbConfig` 默认 false，不留无意义的 `"false"`），非 SMB 连接一律不写 |
| `SmbSection` | `SwitchRow`「允许写入管理共享（C$ / D$ / ADMIN$）」+ 说明：默认关闭、管理共享直连系统盘、普通共享不需要 |
| `SmbVfs` 护栏文案 | 改为指向这个开关，同时保留等效选项名，便于排障 |

### 2. 复核抓到、本次一并修掉的两处

| 发现 | 后果 | 处置 |
|---|---|---|
| `SmbWriter.abort()` 未过护栏 | 未授权写入在 open 阶段就被拒时并不存在 part，但 abort 仍无条件 `rm` —— 会删掉管理共享里**同名既有文件**，是护栏的旁路写操作 | abort 同样走 `isSmbAdminShare` 判断，未授权直接跳过 |
| 改选项保存后旧会话 | `sessionKey` 含 options，保存会断开旧会话；浏览器窗格仍指向它，改完立刻删除 / 改名先报「会话不可用」（第二次才自恢复） | 保存时若该连接曾挂载，后台按新配置重开会话；失败不拦保存，仍回落到原有自恢复路径 |

### 3. token 表只留一份

原来 app 侧镜像 core 的 `1/true/yes/on` 判定，两边一旦漂移就会重现「库里写 1、界面显示关闭、
保存丢键」。现在 core 的 `SmbConfig.optionFlag` 由 `internal` 改 `public`，app 直接委托，
镜像表删除，app 侧单测继续锁 token 表。

## 复核

独立复核单元逐条读 diff 并核对调用链，确认：

- **编译面**：`SwitchRow` 签名与既有 S3 开关一致；`ConnectionEditState` 已 import `SmbConfig`
  与 `setValue`；`"C$ / D$ / ADMIN$"` 里的 `$` 后跟空格 / 全角括号，是普通字符不是模板。
- **状态初始化顺序**：`smbAdminWrite` 调的是顶层纯函数，不依赖其它状态字段。
- **关掉会真的删键**：`ConnectionDao.toValues` 把整份 options 序列化进 `options_json`，
  `updateWithSecret` 整行覆盖，没有合并逻辑；另一处会改写 options 的
  `BrowserControllerSelect.setAsConnectionInitialPath` 先复制原 map，不会丢键。
- **缓存会话不会沿用旧值**：`sessionKey` 含 options，registry 按 `sessionKey|secret` 分桶，
  保存又会断开旧激活；正在跑的传输仍持有旧会话，但新配置取不到它。
- **护栏覆盖全部写入口**：mkdir / touch / setModified / delete / rename / 写入 / commit rename，
  `setPermissions` 走接口默认的 Unsupported，`serverSideCopy` 返回 false 后落到受护栏的流复制。
- **不误伤普通共享**：`allowAdminWrite` 只在 `requireMutableShare` 里被读。

## 本地验证（实际执行）

| 入口 | 结果 |
|---|---|
| `run-ui-pure.ps1`（本轮扩入 `ConnectionFormLogic` + core `Connection`/`SmbConfig`） | **45** tests OK |
| `runs/fix-smb/run-smb.ps1 -Tag v3` / `-Tag v3b` | **81** tests OK（含 `SmbAdminShareTest` 与 abort 改动后的复跑） |
| `run-all-pure-jvm-tests.ps1` | 5/5 聚合套件通过 |
| `check-kotlin-syntax-any.ps1` | 8 个 Kotlin 文件，`syntax errors = 0` |
| 变异对照 | `optionFlag` 只认 `"true"` → 读口径用例红；关闭时写 `"false"` → 写口径用例红 |

## 未验证 / 已知项

**必须 CI 或真机确认**：`:app:compileDebugKotlin`（本轮改了 `ConnectionEditScreen` 与
`ConnectionFormSection` 的 Compose 部分）、`:app:lintDebug`、`testDebugUnitTest`（新增 4 条
state 用例 + 2 条纯函数用例）；真机上管理共享开关的保存与重连、`C$` 上的删除 / 改名 / 上传、
弱网下后台重开的时序。

**已知项**：

- 开关是**连接级**，没有全局默认：每条 SMB 连接各自决定（这正是选项语义；设置页那种全局开关
  需要 `SmbConfig.from` 增加默认值来源，本轮不做）。
- 改任何会换 `sessionKey` 的选项都会断开旧会话并重开；后台重开失败时窗格仍要等下一次操作自恢复。
- 第五轮遗留的其它已知项（SMB 半开连接只靠 keepalive、批量删除 O(n²) 等）不变。
