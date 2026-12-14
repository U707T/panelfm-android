"""PanelFM 播放器控制图标（24×24 网格）—— 几何源。

改图标只改这里，然后：

    python tools/icons/glyphs.py          # -> tools/icons/spec.json
    python tools/icons/gen_kotlin.py      # -> 覆写 MediaPlayerIcons.kt 的 MediaIcons
    pwsh -File tools/icons/render_sheet.ps1 -Spec tools/icons/spec.json -Out sheet.png

设计规则见 docs/PLAYER-ICONS-2026-12-15.md：实心播放类统一 14 单位光学高度，
线性开关类统一 1.85–2.0 描边。不要手抄路径到 Kotlin —— v2.9.3 的暂停竖条就是
手抄时把圆弧位移和条形宽度写岔，两条重叠成了一根实心条。
"""
import json
import math
from pathlib import Path


def _n(v: float) -> str:
    return f"{v:.2f}".rstrip("0").rstrip(".")


def _norm(x: float, y: float):
    m = math.hypot(x, y)
    return (x / m, y / m)


def rounded_polygon(points, r: float) -> str:
    """多边形 + 圆角；输入是**未倒角**的外框，圆角会把锐角顶点往里收。"""
    n = len(points)
    segs = []
    for i in range(n):
        prev, v, nxt = points[(i - 1) % n], points[i], points[(i + 1) % n]
        u1 = _norm(prev[0] - v[0], prev[1] - v[1])
        u2 = _norm(nxt[0] - v[0], nxt[1] - v[1])
        ang = math.acos(max(-1.0, min(1.0, u1[0] * u2[0] + u1[1] * u2[1])))
        d = r / math.tan(ang / 2)
        t1 = (v[0] + u1[0] * d, v[1] + u1[1] * d)
        t2 = (v[0] + u2[0] * d, v[1] + u2[1] * d)
        k = 4.0 / 3.0 * math.tan(ang / 4.0)
        c1 = (t1[0] + (v[0] - t1[0]) * k, t1[1] + (v[1] - t1[1]) * k)
        c2 = (t2[0] + (v[0] - t2[0]) * k, t2[1] + (v[1] - t2[1]) * k)
        segs.append((t1, c1, c2, t2))

    out = [f"M{_n(segs[0][0][0])} {_n(segs[0][0][1])}"]
    for i in range(n):
        _, c1, c2, t2 = segs[i]
        out.append(f"C{_n(c1[0])} {_n(c1[1])} {_n(c2[0])} {_n(c2[1])} {_n(t2[0])} {_n(t2[1])}")
        nxt = segs[(i + 1) % n][0]
        out.append(f"L{_n(nxt[0])} {_n(nxt[1])}")
    out.append("Z")
    return "".join(out)


def rounded_rect(x0, y0, x1, y1, r) -> str:
    return (
        f"M{_n(x0 + r)} {_n(y0)}H{_n(x1 - r)}"
        f"A{_n(r)} {_n(r)} 0 0 1 {_n(x1)} {_n(y0 + r)}V{_n(y1 - r)}"
        f"A{_n(r)} {_n(r)} 0 0 1 {_n(x1 - r)} {_n(y1)}H{_n(x0 + r)}"
        f"A{_n(r)} {_n(r)} 0 0 1 {_n(x0)} {_n(y1 - r)}V{_n(y0 + r)}"
        f"A{_n(r)} {_n(r)} 0 0 1 {_n(x0 + r)} {_n(y0)}Z"
    )


# ---- 实心播放类：未倒角外框故意超出 14 单位，倒角后回到 14 单位光学高度 ----
PLAY = rounded_polygon([(8.0, 4.2), (8.0, 19.8), (19.6, 12.0)], 2.0)
PAUSE = rounded_rect(7.6, 5.2, 10.8, 18.8, 1.6) + rounded_rect(13.2, 5.2, 16.4, 18.8, 1.6)
PREVIOUS = (
    rounded_polygon([(18.2, 4.8), (18.2, 19.2), (9.4, 12.0)], 1.9)
    + rounded_rect(5.3, 5.4, 7.5, 18.6, 1.1)
)
NEXT = (
    rounded_polygon([(5.8, 4.8), (5.8, 19.2), (14.6, 12.0)], 1.9)
    + rounded_rect(16.5, 5.4, 18.7, 18.6, 1.1)
)

# ---- 线性开关类 ----
SHUFFLE = [
    "M4 6.6h2.2c2.4 0 3.9 2.0 5.7 5.4C13.5 15.2 15 17.4 17.4 17.4",
    "M4 17.4h2.2c2.4 0 3.9-2.0 5.7-5.4C13.5 8.8 15 6.6 17.4 6.6",
    "M17.4 4.6 19.6 6.6 17.4 8.6",
    "M17.4 15.4 19.6 17.4 17.4 19.4",
]
PLAY_ORDER = [
    "M4 6.4h8.4",
    "M4 12h7.2",
    "M4 17.6h8.4",
    "M14.2 12h5.4",
    "M17.4 9.8 19.8 12l-2.4 2.2",
]
REPEAT_ONE = [
    "M17.2 3.4 20.4 6.6 17.2 9.8",
    "M3.6 12.6V11a4.4 4.4 0 0 1 4.4-4.4h12",
    "M6.8 20.6 3.6 17.4 6.8 14.2",
    "M20.4 11.4V13a4.4 4.4 0 0 1-4.4 4.4h-12",
]

# ---- 状态类 ----
_BODY = rounded_rect(6.2, 10.6, 17.8, 19.4, 2.4)
LOCK = [_BODY, "M8.9 10.6V9.9a3.1 3.1 0 0 1 6.2 0v.7", "M12 13.8v2.8"]
UNLOCKED = [_BODY, "M9.3 10.6V8.9a3.1 3.1 0 0 1 6.2 0", "M12 13.8v2.8"]
_SPEAKER = (
    "M11 4.7a.7.7 0 0 0-1.2-.5L6.4 7.6a1.4 1.4 0 0 1-1 .4H3a1 1 0 0 0-1 1v6"
    "a1 1 0 0 0 1 1h2.4a1.4 1.4 0 0 1 1 .4l3.4 3.4a.7.7 0 0 0 1.2-.5z"
)
VOLUME = [_SPEAKER, "M16 9a5 5 0 0 1 0 6", "M19.4 18.4a9 9 0 0 0 0-12.8"]
MUTED = [_SPEAKER, "M22 9l-6 6", "M16 9l6 6"]

# name -> (paths, mode, strokeWidth, digits, digitSize)
GLYPHS = {
    "Play": ([PLAY], "fill", 1.85, None, None),
    "Pause": ([PAUSE], "fill", 1.85, None, None),
    "Previous": ([PREVIOUS], "fill", 1.85, None, None),
    "Next": ([NEXT], "fill", 1.85, None, None),
    "Shuffle": (SHUFFLE, "stroke", 2.0, None, None),
    "PlayOrder": (PLAY_ORDER, "stroke", 2.0, None, None),
    "RepeatOne": (REPEAT_ONE, "stroke", 1.85, "1", 7.0),
    "Lock": (LOCK, "stroke", 1.85, None, None),
    "Unlocked": (UNLOCKED, "stroke", 1.85, None, None),
    "Volume": (VOLUME, "stroke", 1.85, None, None),
    "Muted": (MUTED, "stroke", 1.85, None, None),
}


def build():
    glyphs = []
    for name, (paths, mode, sw, digits, dsize) in GLYPHS.items():
        g = {"name": name, "paths": paths, "mode": mode, "sw": sw, "digits": digits}
        if dsize:
            g["digitSize"] = dsize
            g["digitY"] = 12.5
        glyphs.append(g)
    return {"glyphs": glyphs}


if __name__ == "__main__":
    out = Path(__file__).with_name("spec.json")
    out.write_text(json.dumps(build(), ensure_ascii=False), encoding="utf-8")
    print(f"{out} : {len(GLYPHS)} glyphs")
