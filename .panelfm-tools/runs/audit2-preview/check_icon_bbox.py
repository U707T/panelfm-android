"""MtIcons.kt 几何一致性检查（只读，带相对命令解析）。

对每个 MtIcon 的每条 pathData 求「端点的最小外接矩形」（控制点忽略，足够发现
「画在角落 / 超出视口」这类错位），再和声明的 viewport 比较。
"""
import re
import sys

SRC = r"core/ui/src/main/kotlin/com/u707t/panelfm/core/ui/MtIcons.kt"
text = open(SRC, encoding="utf-8").read()

ARGCOUNT = {"M": 2, "L": 2, "H": 1, "V": 1, "C": 6, "S": 4, "Q": 4, "T": 2, "A": 7, "Z": 0}

TOKEN = re.compile(r"[MmLlHhVvCcSsQqTtAaZz]|[-+]?(?:\d+\.?\d*|\.\d+)(?:[eE][-+]?\d+)?")


def bbox(pathdata):
    tokens = TOKEN.findall(pathdata)
    x = y = 0.0
    sx = sy = 0.0
    xs, ys = [], []
    cmd = None
    i = 0
    while i < len(tokens):
        t = tokens[i]
        if t.isalpha():
            cmd = t
            i += 1
            if cmd in "Zz":
                x, y = sx, sy
                continue
        else:
            # 隐式重复上一条命令
            if cmd is None:
                break
        if cmd is None:
            break
        n = ARGCOUNT[cmd.upper()]
        if n == 0:
            continue
        if i + n > len(tokens):
            break
        args = [float(v) for v in tokens[i:i + n]]
        i += n
        up = cmd.upper()
        rel = cmd.islower()
        if up == "M":
            x = x + args[0] if rel else args[0]
            y = y + args[1] if rel else args[1]
            sx, sy = x, y
        elif up == "L":
            x = x + args[0] if rel else args[0]
            y = y + args[1] if rel else args[1]
        elif up == "H":
            x = x + args[0] if rel else args[0]
        elif up == "V":
            y = y + args[0] if rel else args[0]
        elif up in ("C", "S", "Q", "T"):
            # 只取终点（C: 第 5/6，S/Q: 第 3/4，T: 第 1/2）
            end = args[-2:]
            x = x + end[0] if rel else end[0]
            y = y + end[1] if rel else end[1]
        elif up == "A":
            x = x + args[5] if rel else args[5]
            y = y + args[6] if rel else args[6]
        xs.append(x)
        ys.append(y)
    if not xs:
        return None
    return min(xs), min(ys), max(xs), max(ys)


blocks = re.finditer(
    r"val\s+(\w+)\s*=\s*MtIcon\(\s*(.*?)\n        \)",
    text,
    re.S,
)

rows = []
for m in blocks:
    name, body = m.group(1), m.group(2)
    vp = re.search(r"viewport\s*=\s*([\d.]+)f", body)
    viewport = float(vp.group(1)) if vp else 24.0
    paths = re.findall(r'"([^"]*)"', body)
    boxes = [b for b in (bbox(p) for p in paths) if b]
    if not boxes:
        continue
    x0 = min(b[0] for b in boxes)
    y0 = min(b[1] for b in boxes)
    x1 = max(b[2] for b in boxes)
    y1 = max(b[3] for b in boxes)
    w, h = x1 - x0, y1 - y0
    rows.append((name, viewport, x0, y0, x1, y1))

print(f"{'name':18} {'vp':>7} {'bbox':>34} {'fillX':>6} {'fillY':>6}  note")
issues = []
for name, vp, x0, y0, x1, y1 in sorted(rows, key=lambda r: -max((r[4] - r[2]) / r[1], (r[5] - r[3]) / r[1])):
    fx, fy = (x1 - x0) / vp, (y1 - y0) / vp
    note = ""
    if x1 > vp * 1.02 or y1 > vp * 1.02 or x0 < -vp * 0.02 or y0 < -vp * 0.02:
        note = "超出视口（会被裁）"
        issues.append((name, vp, (x0, y0, x1, y1), fx, fy, "overflow"))
    elif max(fx, fy) < 0.55:
        note = "明显小于视口（同尺寸下偏小）"
        issues.append((name, vp, (x0, y0, x1, y1), fx, fy, "small"))
    print(f"{name:18} {vp:7.0f} {f'({x0:.1f},{y0:.1f})-({x1:.1f},{y1:.1f})':>34} {fx:6.2f} {fy:6.2f}  {note}")

print()
print(f"图标总数 {len(rows)}；可疑 {len(issues)}")
for it in issues:
    print("  ", it)
