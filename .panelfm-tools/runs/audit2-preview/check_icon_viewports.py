"""MtIcons.kt 视口一致性检查（只读）：估算每条 pathData 的坐标范围，与声明的 viewport 比较。

输出两类线索：
  - 坐标明显小于视口（图标画在角落、显示很小时会糊成一团）
  - 坐标明显大于视口（会被裁掉）
"""
import re
import sys

SRC = r"core/ui/src/main/kotlin/com/u707t/panelfm/core/ui/MtIcons.kt"
text = open(SRC, encoding="utf-8").read()

# 抓 name = MtIcon( paths = listOf(...), viewport = Xf, ) 这种块
blocks = re.finditer(
    r"(?:val\s+(\w+)\s*=\s*|val\s+(\w+)\s+get\(\)\s*=\s*)(?:MtIcon)\((.*?)\n        \)",
    text,
    re.S,
)

NUM = re.compile(r"[-+]?(?:\d+\.?\d*|\.\d+)")


def coords(pathdata: str):
    nums = [float(m.group()) for m in NUM.finditer(pathdata)]
    return nums


rows = []
for m in blocks:
    name = m.group(1) or m.group(2)
    body = m.group(3)
    vp = re.search(r"viewport\s*=\s*([\d.]+)f", body)
    viewport = float(vp.group(1)) if vp else 24.0
    paths = re.findall(r'"([^"]*)"', body)
    allnums = []
    for p in paths:
        # 去掉命令字母后取数字；含 a/A 弧命令的参数里含 rx/ry/rotation/sweep 噪声，粗估足够
        allnums += coords(re.sub(r"[A-Za-z]", " ", p))
    if not allnums:
        continue
    mx = max(abs(v) for v in allnums)
    rows.append((name, viewport, mx, len(paths)))

print(f"{'name':22} {'viewport':>9} {'maxAbs':>9} {'ratio':>7} paths")
issues = []
for name, vp, mx, n in sorted(rows, key=lambda r: r[2] / (r[1] or 1)):
    ratio = mx / vp if vp else 0
    flag = ""
    if ratio < 0.55:
        flag = "  <== 坐标远小于视口"
        issues.append((name, vp, mx, ratio, "small"))
    elif ratio > 1.30:
        flag = "  <== 坐标超出视口"
        issues.append((name, vp, mx, ratio, "large"))
    print(f"{name:22} {vp:9.1f} {mx:9.1f} {ratio:7.2f} {n:5}{flag}")

print()
print("可疑条目：", len(issues))
for it in issues:
    print("  ", it)
