# 播放器图标与底栏（2026-12-15，v2.9.4）

## 结论

- 底栏 7 键 → **5 键**：随机 / 上一项 / 播放暂停（居中）/ 下一项 / 顺序播放或单曲循环。
  10 秒、15 秒快进按钮去掉，双击画面左右半边仍走 `MediaGestures.seekPlayerBy`（±10 秒）。
- 播放列表入口挪到顶栏 ⋮ 菜单，`canOpenPlaylist = playlist.isNotEmpty()` 时可用。
- 图标整套换成 [MediaPlayerIcons.kt](../app/src/main/kotlin/com/u707t/panelfm/ui/preview/MediaPlayerIcons.kt)
  的 24 网格矢量路径，替代 `MediaDraw.kt` 里按百分比现算的 8 个 `DrawScope` 画法（已删除）。

## 设计规则

| 类别 | 字形 | 规则 |
|---|---|---|
| 实心播放类 | Play / Pause / Previous / Next | 落在 y 4.2–19.8 的 **14 单位光学高度**；三角与竖条之间留 ≥2 单位呼吸位 |
| 线性开关类 | Shuffle / PlayOrder / RepeatOne | 1.85–2.0 描边、圆角端点与连接，外轮廓收在 x 2–22 |
| 状态类 | Lock / Unlocked / Volume / Muted | 同线性语言；`RepeatOne` 的「1」用 7 单位粗体字，居中在 24 网格 |
| 顶栏 | Back / More / Close | 不参与本轮重绘，保留原路径 |

统一入口是 `drawMediaGlyph`：填充与描边是两条独立分支，实心三角不会因为描边设置被吃成空心。

## 本轮重绘里踩到并修掉的两个问题

1. **暂停渲染成一根实心条**：手写暂停路径时 `a1.5 1.5 0 0 1 1.5 1.5` 的弧位移和 `h2.2` 的宽度不匹配，
  两条竖条实际宽度算成 5.2 且互相重叠（7.4–12.6 / 11.5–16.7），肉眼就是一整块。
  现在两条竖条由 `rounded_rect` 直接生成：3.2 宽、2.4 间距、1.6 圆角。
2. **播放三角比暂停矮一截**：圆角多边形的圆角会把锐角顶点往里拉，按「三角形外框 14 单位」直接生成，
   实际只有 ~10.2 单位。现在把未倒角的外框放大到 y 4.2–19.8，倒角后正好回到 14 单位。

## 改动方式（避免再手抄路径）

工具在 [tools/icons/](../tools/icons/)：

```powershell
python tools/icons/glyphs.py                  # 几何 -> tools/icons/spec.json（已入库，可 review diff）
python tools/icons/gen_kotlin.py              # spec.json -> MediaPlayerIcons.kt 的 MediaIcons
python tools/icons/extract_kotlin.py          # 反向从 Kotlin 抽一遍，有漂移 exit 1
pwsh -File tools/icons/render_sheet.ps1 -Out sheet.png   # 出预览图（不入库）
```

- 几何只写在 `glyphs.py`（`rounded_polygon` / `rounded_rect` 生成，24 网格），Kotlin 由脚本覆写，
  顶栏三个图标（Back / More / Close）按原样保留。
- 预览用 WPF `Geometry.Parse`，与 Compose `PathParser` 同一套 SVG 路径语法，画出来就是 App 里的形状。
- `gen_kotlin.py` 可重复执行，结果幂等；`extract_kotlin.py` 与 `spec.json` 逐字段相等才算没漂移。

## 未验证

- 本机没有 Android SDK / Gradle 可用缓存锁（见 `AI_WORKSPACE_GUIDE.md`），Compose 类型检查、Lint、
  APK 构建与真机观感都未执行，需要 CI + 真机确认。
- 底栏 5 键在 360dp 以下窄屏、超大字体和横屏下的实际间距未真机核对。
