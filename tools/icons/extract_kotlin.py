"""从 MediaPlayerIcons.kt 反抽 MediaIcons，用来验证源码与 spec.json 没有漂移。

    python tools/icons/extract_kotlin.py [out.json]

和 spec.json 逐字段比较（忽略 Back / More / Close），相等说明 gen_kotlin.py 的结果可信。
"""
import json
import re
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
KT = REPO / "app/src/main/kotlin/com/u707t/panelfm/ui/preview/MediaPlayerIcons.kt"
CHROME = {"Back", "More", "Close"}


def main() -> None:
    text = KT.read_text(encoding="utf-8")
    body = text[text.index("internal object MediaIcons") :]
    glyphs = []

    for m in re.finditer(r"val (\w+) = MediaGlyph\(", body):
        name = m.group(1)
        i = m.end() - 1
        depth = 0
        while i < len(body):
            if body[i] == "(":
                depth += 1
            elif body[i] == ")":
                depth -= 1
                if depth == 0:
                    break
            i += 1
        args = body[m.end() : i]
        if name in CHROME:
            continue

        paths = re.findall(r'"([^"]*)"', args)
        digit_m = re.search(r'digits\s*=\s*"(\w+)"', args)
        digits = digit_m.group(1) if digit_m else None
        if digits:
            paths = [p for p in paths if p != digits]

        fill = bool(re.search(r"\bfill\s*=\s*true", args))
        strokes = bool(re.search(r"\bstrokes\s*=\s*true", args))
        sw_m = re.search(r"strokeWidth\s*=\s*([\d.]+)f", args)
        ds_m = re.search(r"digitSize\s*=\s*([\d.]+)f", args)

        g = {
            "name": name,
            "paths": paths,
            "mode": "stroke+fill" if (fill and strokes) else ("fill" if fill else "stroke"),
            "sw": float(sw_m.group(1)) if sw_m else 1.85,
            "digits": digits,
        }
        if ds_m:
            g["digitSize"] = float(ds_m.group(1))
            g["digitY"] = 12.5
        glyphs.append(g)

    spec = json.loads((HERE / "spec.json").read_text(encoding="utf-8"))["glyphs"]
    drift = [s["name"] for s in spec if s not in glyphs]
    if len(sys.argv) > 1:
        Path(sys.argv[1]).write_text(
            json.dumps({"glyphs": glyphs}, ensure_ascii=False), encoding="utf-8"
        )
    print(f"extracted {len(glyphs)} glyphs from {KT.relative_to(REPO)}")
    print("spec entries missing from source:", drift or "none")
    raise SystemExit(1 if drift else 0)


if __name__ == "__main__":
    main()
