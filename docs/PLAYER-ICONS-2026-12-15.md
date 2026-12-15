# 播放器图标与底栏（2026-12-15，v2.9.4）

## 五键控制

- 左侧切换模式，右侧打开列表；中间是上一项、播放暂停、下一项。顶栏菜单保留倍速和画面比例，锁定和静音仍在两侧。
- 主按钮触控区最大 54dp，白色圆底 42dp，三个实心控制键绘制区 32dp。两端图标绘制区 26dp，非顺序模式使用主题强调色。
- 双击左右三分之一区域快退/快进 10 秒，中间播放暂停。横滑使用底部时间和进度预览，释放后跳转，取消时清空预览。

## 播放队列

- [MediaQueue.kt](../app/src/main/kotlin/com/u707t/panelfm/ui/preview/MediaQueue.kt) 定义互斥模式与前后项边界，手动切换和自动续播共用相邻项判定。
- 顺序和随机到末尾停止；列表循环可首尾双向切换；单曲循环交给播放器处理，仍可手动切换。少于两项时只在顺序与单曲之间切换。
- 进入随机时当前项置顶，退出时恢复原顺序，按 URI 保持当前文件。窗格内优先沿用打开时的可见顺序，只接续同目录同类媒体。无匹配窗格时列目录，排除隐藏项。

## 矢量源

[MediaPlayerIcons.kt](../app/src/main/kotlin/com/u707t/panelfm/ui/preview/MediaPlayerIcons.kt) 使用 24 网格，路径首次解析后缓存。实心上一项和下一项镜像生成。列表循环和单曲循环共用外圈，「1」与箭头的上下净距各为 1.55，竖笔略向右以平衡左侧斜笔。

只在 `tools/icons/glyphs.py` 改几何，然后从仓库根目录运行：

```powershell
python tools/icons/glyphs.py
python tools/icons/gen_kotlin.py
python tools/icons/extract_kotlin.py
pwsh -File tools/icons/render_sheet.ps1 -Out ../sheet.png
```

反抽校验不含保留的 Back / More / Close。WPF 预览用于核对几何，不能代替 Android 渲染和真机手势验收。
