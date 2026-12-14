"""把 tools/icons/spec.json 写进 MediaPlayerIcons.kt 的 MediaIcons。

顶栏三个图标（Back / More / Close）不属于设计稿，按原样保留；其余 11 个由 spec 覆盖。
生成后可以跑 tools/icons/extract_kotlin.py 再反抽一遍，JSON 相等即源码与设计稿一致。
"""
import json
import re
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
KT = REPO / "app/src/main/kotlin/com/u707t/panelfm/ui/preview/MediaPlayerIcons.kt"

ORDER = [
    "Back", "More",
    "Play", "Pause", "Previous", "Next",
    "Shuffle", "PlayOrder", "RepeatOne",
    "Lock", "Unlocked", "Volume", "Muted",
    "Close",
]
KEEP_AS_IS = {"Back", "More", "Close"}
DEFAULT_SW = 1.85


def fmt(v: float) -> str:
    s = f"{v:.2f}".rstrip("0").rstrip(".")
    return s or "0"


def parse_existing(text: str) -> dict:
    entries = {}
    for m in re.finditer(r"^(    val (\w+) = MediaGlyph\()", text, re.M):
        start = m.start()
        i = m.end() - 1
        depth = 0
        while i < len(text):
            if text[i] == "(":
                depth += 1
            elif text[i] == ")":
                depth -= 1
                if depth == 0:
                    break
            i += 1
        entries[m.group(2)] = text[start:text.index("\n", i) + 1]
    return entries


def render_entry(name: str, g: dict) -> str:
    paths = ",\n".join(f'            "{p}"' for p in g["paths"])
    args = [f"listOf(\n{paths},\n        )"]
    if g["mode"] in ("stroke", "stroke+fill"):
        args.append("strokes = true")
    if g["mode"] in ("fill", "stroke+fill"):
        args.append("fill = true")
    if g["mode"] != "fill" and abs(g["sw"] - DEFAULT_SW) > 1e-6:
        args.append(f"strokeWidth = {fmt(g['sw'])}f")
    if g.get("digits"):
        args.append(f'digits = "{g["digits"]}"')
    if g.get("digitSize"):
        args.append(f"digitSize = {fmt(g['digitSize'])}f")
    body = ",\n        ".join(args)
    return f"    val {name} = MediaGlyph(\n        {body},\n    )\n"


def main() -> None:
    spec = {g["name"]: g for g in json.loads((HERE / "spec.json").read_text(encoding="utf-8"))["glyphs"]}
    text = KT.read_text(encoding="utf-8")
    existing = parse_existing(text)

    missing = [n for n in ORDER if n not in existing and n not in spec]
    if missing:
        raise SystemExit(f"no source for glyphs: {missing}")

    blocks = []
    for name in ORDER:
        if name in KEEP_AS_IS:
            blocks.append(existing[name])
        elif name in spec:
            blocks.append(render_entry(name, spec[name]))

    new_object = "internal object MediaIcons {\n" + "".join(blocks) + "}\n"
    start = text.index("internal object MediaIcons {")
    end = text.index("\n}\n", start) + len("\n}\n")
    KT.write_text(text[:start] + new_object + text[end:], encoding="utf-8", newline="\n")
    print(f"rewrote {len(blocks)} entries in {KT.relative_to(REPO)}")


if __name__ == "__main__":
    main()
