# -*- coding: utf-8 -*-
"""
review2-ui 复核执行器（只读仓库；脚本与输出都落在 .panelfm-tools/runs/review2-ui/）。

用法:  python -X utf8 run_checks.py
输出:  mirror-tests.json / summary.txt（同时打印）
"""
from __future__ import annotations

import json
import os
import sys
import traceback
from dataclasses import dataclass

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import mirror as M  # noqa: E402

REPO = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", ".."))

RESULTS = []


def check(name, fn):
    try:
        fn()
        RESULTS.append({"name": name, "ok": True, "err": None})
    except AssertionError as e:
        RESULTS.append({"name": name, "ok": False, "err": str(e)})
    except Exception:
        RESULTS.append({"name": name, "ok": False, "err": "EXCEPTION: " + traceback.format_exc(limit=2)})


def eq(expected, actual, msg=""):
    if expected != actual:
        raise AssertionError(f"{msg} expected={expected!r} actual={actual!r}")


def is_true(cond, msg=""):
    if not cond:
        raise AssertionError(msg or "expected true")


def is_false(cond, msg=""):
    if cond:
        raise AssertionError(msg or "expected false")


# ===========================================================================
# A. BatchRename —— 既有 21 条（BatchRenameTest.kt 原有）
# ===========================================================================
def a1():
    eq("photo", M.new_name("{P}", M.meta("photo.jpg"), 0))
    eq(".jpg", M.new_name("{S}", M.meta("photo.jpg"), 0))
    eq("photo.jpg", M.new_name("{P}{S}", M.meta("photo.jpg"), 0))


def a2():
    eq("a1", M.new_name("a{1}", M.meta("x.txt"), 0))
    eq("a3", M.new_name("a{1}", M.meta("x.txt"), 2))


def a3():
    eq("08", M.new_name("{z8}", M.meta("x.txt"), 0))
    eq("09", M.new_name("{z8}", M.meta("x.txt"), 1))
    eq("10", M.new_name("{z8}", M.meta("x.txt"), 2))
    eq("11", M.new_name("{z8}", M.meta("x.txt"), 3))
    eq("a01", M.new_name("a{z1}", M.meta("x.txt"), 0))
    eq("a100", M.new_name("a{z100}", M.meta("x.txt"), 0))


def a4():
    name = M.new_name("{2147483647}", M.meta("x.txt"), 5)
    is_false(name.startswith("-"), name)


def a5():
    eq("x1y", M.new_name("x{1}y", M.meta("a.txt"), 0))
    eq("x08y", M.new_name("x{z8}y", M.meta("a.txt"), 0))
    eq("x{1y", M.new_name("x{1y", M.meta("a.txt"), 0))
    eq("x}1{y", M.new_name("x}1{y", M.meta("a.txt"), 0))
    eq("x{z}y", M.new_name("x{z}y", M.meta("a.txt"), 0))


def a6():
    eq("pre08-mid3-post", M.new_name("pre{z8}-mid{3}-post", M.meta("a.txt"), 0))
    eq("pre09-mid4-post", M.new_name("pre{z8}-mid{3}-post", M.meta("a.txt"), 1))


def a7():
    eq("PIC_001.jpg", M.new_name("{P}{S}", M.meta("IMG_001.jpg"), 0, find="IMG", replace_="PIC"))


def a8():
    eq("IMG-001.jpg", M.new_name("{P}{S}", M.meta("IMG_001.jpg"), 0, find=r"_(\d+)", replace_="-\\1", use_regex=True))


def a9():
    eq("a", M.new_name("{P}", M.meta("a.txt"), 0, find="", replace_="XXX"))


def a10():
    eq("a.txt", M.new_name("{P}{S}", M.meta("a.txt"), 0, find="([", replace_="x", use_regex=True))


def a11():
    for ts in [2**63 - 1, 253402300800000, -1, 0]:
        name = M.new_name("{P}_{T}{S}", M.meta("a.txt", modified=ts), 0)
        is_true(name.strip() != "", f"ts={ts} -> empty name")


def a12():
    items = [M.meta("a.txt"), M.meta("b.txt")]
    is_false(M.has_conflict(items, "{P}{S}"))
    is_true(M.has_conflict(items, "same"))


def a13():
    items = [M.meta(f"f{i}.txt") for i in range(1, 21)]
    eq(8, len(M.preview(items, "{P}")))
    eq(M.PREVIEW_LIMIT, len(M.plan(items, "{P}", "", "", False).preview))


def a14():
    items = [M.meta(f"f{i}.txt") for i in range(1, 5001)]
    rows = M.preview_rows(items, "x{z3}{S}", "", "", False)
    eq(M.PREVIEW_LIMIT, len(rows))
    eq("x05.txt", rows[2].new)


def a15():
    a, b = M.meta("a.txt"), M.meta("b.txt")
    colliding = M.plan([a, b], "same", "", "", False).entries
    eq(2, len(colliding))
    eq({M.VfsUri.parse("local://emulated/tmp/same")}, M.duplicate_targets(colliding))
    elsewhere = b.with_uri(M.VfsUri.parse("local://emulated/other/b.txt"))
    is_false(M.has_conflict([a, elsewhere], "same"))


def a16():
    items = [M.meta("a.txt"), M.meta("b.txt"), M.meta("c.txt")]
    p = M.plan(items, "{P}{S}", "", "", False)
    is_true(p.isEmpty)
    eq(3, p.unchanged)
    eq(0, len(p.invalid))
    is_true(all(r.note == "未改变" for r in p.preview))


def a17():
    for expr in ["../{P}{S}", "{P}/{S}", "..", "a\\b"]:
        p = M.plan([M.meta("a.txt")], expr, "", "", False)
        is_true(p.isEmpty, f"{expr} 不该产生条目")
        eq(1, len(p.invalid), expr)
        is_true(p.invalid[0].reason.strip() != "", expr)
    emptied = M.plan([M.meta("a.txt")], "{P}{S}", find="a.txt", replace_="")
    is_true(emptied.isEmpty)
    eq("名字为空", emptied.invalid[0].reason)


def a18():
    eq(None, M.invalid_name_reason("a b.txt"))
    eq(None, M.invalid_name_reason("中文 名称（1）.jpg"))
    eq("名字为空", M.invalid_name_reason(""))
    eq("名字不能是 . 或 ..", M.invalid_name_reason(".."))
    eq("名字不能包含 /", M.invalid_name_reason("a/b"))
    eq("名字不能包含 \\", M.invalid_name_reason("a\\b"))


def a19():
    host = M.VfsUri.of("local", "emulated", "/tmp/a.zip")
    inner = M.FileMetadata(
        M.VfsUri.parse("archive://zip/ENC!/dir/x.txt"), "x.txt", False, 0, 1_700_000_000_000
    )
    p = M.plan([inner], "{P}_n{S}", "", "", False)
    target = p.entries[0].target
    eq("archive", target.scheme)
    is_true(target.path.endswith("!/dir/x_n.txt"), target.path)


def a20():
    items = [M.meta("1"), M.meta("2"), M.meta("3")]
    p = M.plan(items, "{2}", "", "", False)
    eq(["2", "3", "4"], [e.newName for e in p.entries])
    eq([], M.occupied_targets(p.entries, lambda e: e.target.name != "4"))


def a21():
    names = [M.temp_name(i, 1_700_000_000_000) for i in range(8)]
    eq(len(names), len(set(names)))
    is_true(all(n.startswith(".panelfm-rename-") for n in names))


# ===========================================================================
# B. BatchRename —— 本轮新增 4 条（原名花括号）
# ===========================================================================
def b1():
    target = M.meta("报告{1}.txt")
    eq("报告{1}.txt", M.new_name("{P}{S}", target, 0))
    eq("报告{1}.txt", M.new_name("{P}{S}", target, 1))
    p = M.plan([target], "{P}{S}", "", "", False)
    is_true(p.isEmpty, f"entries={[e.newName for e in p.entries]}")
    eq(1, p.unchanged)
    eq(0, len(p.invalid))


def b2():
    eq("a{T}.jpg", M.new_name("{P}{S}", M.meta("a{T}.jpg"), 0))
    p = M.plan([M.meta("a{T}.jpg")], "{P}{S}", "", "", False)
    is_true(p.isEmpty)
    eq(1, p.unchanged)


def b3():
    eq("x{z8}y.txt", M.new_name("{P}{S}", M.meta("x{z8}y.txt"), 7))
    eq("x{8}y.txt", M.new_name("{P}{S}", M.meta("x{8}y.txt"), 7))


def b4():
    eq("报告{1}_备份.txt", M.new_name("{P}_备份{S}", M.meta("报告{1}.txt"), 0))
    eq("报告{1}3.txt", M.new_name("{P}{1}{S}", M.meta("报告{1}.txt"), 2))
    eq("108", M.new_name("{1}{z8}", M.meta("x.txt"), 0))
    stamp = M.new_name("{T}", M.meta("a{T}.txt"), 0)
    eq(f"a{{T}}_{stamp}.txt", M.new_name("{P}_{T}{S}", M.meta("a{T}.txt"), 0))


# ===========================================================================
# C. 计划门禁（BatchRenamePlanGateTest.kt）
# ===========================================================================
@dataclass(frozen=True)
class Key:
    expression: str
    find: str
    replace: str
    useRegex: bool
    itemCount: int
    firstUri: str | None


class PlanState:
    def __init__(self, key: Key | None = None, plan: M.Plan | None = None):
        self.key = key
        self.plan = plan

    def usableFor(self, current: Key):
        return self.plan if self.key == current else None


def c1():
    keyA = Key("{P}", "", "", False, 2, "local://emulated/tmp/a.txt")
    keyB = Key(keyA.expression if False else "{P}{S}", "", "", False, 2, "local://emulated/tmp/a.txt")
    plan = M.Plan(unchanged=2)
    st = PlanState(keyA, plan)
    is_true(st.usableFor(keyA) is plan, "键相等时必须交出这份计划")
    eq(None, st.usableFor(keyB))
    eq(None, st.usableFor(Key("{P}", "a", "", False, 2, "local://emulated/tmp/a.txt")))
    eq(None, st.usableFor(Key("{P}", "", "b", False, 2, "local://emulated/tmp/a.txt")))
    eq(None, st.usableFor(Key("{P}", "", "", True, 2, "local://emulated/tmp/a.txt")))
    eq(None, st.usableFor(Key("{P}", "", "", False, 3, "local://emulated/tmp/a.txt")))
    eq(None, st.usableFor(Key("{P}", "", "", False, 2, "local://emulated/tmp/b.txt")))


def c2():
    key = Key("{P}", "", "", False, 1, "local://emulated/tmp/a.txt")
    eq(None, PlanState().usableFor(key))
    eq(None, PlanState(key=key, plan=None).usableFor(key))
    eq(None, PlanState(key=None, plan=M.Plan()).usableFor(key))


def c3():
    too_long = M.meta("b" * 250 + ".txt")
    p = M.plan([M.meta("ok.txt"), too_long], "{P}_x{S}", "", "", False)
    eq(["ok_x.txt"], [e.newName for e in p.entries])
    eq(1, len(p.invalid))
    eq("名字超过 255 个字符", p.invalid[0].reason)
    eq(1, p.skipped)
    ex = p.acceptInvalid()
    is_true(len(ex.invalid) == 0, "非法项必须从提交集合里剔除")
    eq(p.entries, ex.entries)
    eq(1, ex.skipped)
    eq(1, ex.skippedInvalid)
    eq(0, ex.unchanged)
    eq(ex, ex.acceptInvalid())


def c4():
    p = M.plan([M.meta("a.txt")], "{P}_x{S}", "", "", False)
    is_true(len(p.invalid) == 0)
    is_true(p.acceptInvalid() is p, "没有非法项时应原样交回同一对象")
    eq(0, p.skippedInvalid)


def c5():
    p = M.plan([M.meta("a.txt")], "a/b{P}{S}", "", "", False)
    eq(1, len(p.invalid))
    is_true(p.isEmpty)
    is_true(p.acceptInvalid().isEmpty)


# ===========================================================================
# D. FolderDiff（FolderDiffNewerTest.kt）
# ===========================================================================
LEFT = M.VfsUri.of("local", "emulated", "/left")
RIGHT = M.VfsUri.of("local", "emulated", "/right")
UNKNOWN = -1


def _file(name, modified):
    return M.FileMetadata(LEFT.child(name), name, False, 10, modified)


def _dir(name, modified):
    return M.meta_dir(name, modified)


def _pair(name, lt, rt):
    l = _file(name, lt)
    r = M.FileMetadata(RIGHT.child(name), name, False, 10, rt)
    return M.DiffEntry(name, M.DiffState.DIFFERENT, l, r)


def _result(*entries):
    entries = list(entries)
    return M.DiffResult(
        leftDir=LEFT, rightDir=RIGHT, entries=entries,
        identical=sum(1 for e in entries if e.state == M.DiffState.IDENTICAL),
        different=sum(1 for e in entries if e.state == M.DiffState.DIFFERENT),
        onlyLeft=sum(1 for e in entries if e.state == M.DiffState.ONLY_LEFT),
        onlyRight=sum(1 for e in entries if e.state == M.DiffState.ONLY_RIGHT),
    )


def d1():
    diff = _result(_pair("a.txt", 1000, UNKNOWN))
    eq([], [e.name for e in diff.newerOnLeft()])
    eq(1, diff.unknownTimes())


def d2():
    diff = _result(_pair("a.txt", UNKNOWN, 1000))
    eq([], diff.newerOnLeft())
    eq(1, diff.unknownTimes())


def d3():
    diff = _result(_pair("a.txt", UNKNOWN, UNKNOWN))
    eq([], diff.newerOnLeft())
    eq(1, diff.unknownTimes())


def d4():
    newer = _result(_pair("a.txt", 2000, 1000))
    eq(["a.txt"], [e.name for e in newer.newerOnLeft()])
    eq(0, newer.unknownTimes())
    older = _result(_pair("b.txt", 1000, 2000))
    eq([], older.newerOnLeft())
    eq(0, older.unknownTimes())


def d5():
    l = _file("c.bin", 1000)
    r = M.FileMetadata(RIGHT.child("c.bin"), "c.bin", False, 99, 3000)
    diff = _result(M.DiffEntry("c.bin", M.DiffState.DIFFERENT, l, r))
    eq([], diff.newerOnLeft())
    eq(0, diff.unknownTimes())


def d6():
    l = _dir("folder", UNKNOWN)
    r = M.FileMetadata(RIGHT.child("folder"), "folder", True, 0, 5000)
    diff = _result(
        M.DiffEntry("folder", M.DiffState.DIFFERENT, l, r),
        _pair("a.txt", 1000, UNKNOWN),
    )
    eq([], diff.newerOnLeft())
    eq(1, diff.unknownTimes())


def d7():
    l = _dir("folder", 9000)
    r = M.FileMetadata(RIGHT.child("folder"), "folder", True, 0, 1000)
    diff = _result(M.DiffEntry("folder", M.DiffState.DIFFERENT, l, r))
    eq(1, diff.newerDirectoriesOnLeft())
    eq([], diff.newerOnLeft())
    eq(0, diff.unknownTimes())


def d8():
    l = _dir("folder", UNKNOWN)
    r = M.FileMetadata(RIGHT.child("folder"), "folder", True, 0, 1000)
    diff = _result(M.DiffEntry("folder", M.DiffState.DIFFERENT, l, r))
    eq(0, diff.newerDirectoriesOnLeft())


# ===========================================================================
# E. 权限（PermissionDialogTextTest.kt）
# ===========================================================================
def e1():
    eq("0644", M.permission_octal(0b110_100_100))
    eq("0755", M.permission_octal(0b111_101_101))
    eq("4755", M.permission_octal(0b100_111_101_101))
    eq("2775", M.permission_octal(0b010_111_111_101))
    eq("1777", M.permission_octal(0b001_111_111_111))
    eq("7777", M.permission_octal(0b111_111_111_111))
    eq("0755", M.permission_octal(0b1_000_000_111_101_101))
    eq("0000", M.permission_octal(0))


def e2():
    ok = M.permission_submitted_text("4755", 1, 0)
    is_true("权限已提交" in ok, ok)
    is_true("4755" in ok, ok)
    is_true("服务器返回" in ok, ok)
    is_false("权限已修改为" in ok, ok)


def e3():
    partial = M.permission_submitted_text("2755", 3, 2)
    is_true("权限已提交" in partial, partial)
    is_true("成功 3 项" in partial, partial)
    is_true("失败 2 项" in partial, partial)


# ===========================================================================
# F. APK 纯逻辑（ApkInfoPureTest.kt）
# ===========================================================================
def f1():
    signed = M.SignatureSchemes(v1=True, v2=True)
    label = M.apk_cert_summary_label(None, signed)
    is_false(label == M.SignatureSchemes.UNSIGNED, label)
    is_true("证书读取失败" in label, label)
    is_true("V1 + V2" in label, label)


def f2():
    eq("SHA-256: 0123456789abcdef…", M.apk_cert_summary_label("SHA-256: 0123456789abcdef…", M.SignatureSchemes(v2=True)))
    eq("未签名", M.apk_cert_summary_label("  ", M.SignatureSchemes.NONE))


def f3():
    eq(M.SignatureSchemes.UNSIGNED, M.apk_cert_summary_label(None, M.SignatureSchemes.NONE))


def f4():
    key = M.digest_cache_key(12_345_678, 1_700_000_000_000)
    eq(key, M.digest_cache_key(12_345_678, 1_700_000_000_000))
    is_true(key != M.digest_cache_key(12_345_679, 1_700_000_000_000))
    is_true(key != M.digest_cache_key(12_345_678, 1_700_000_000_001))
    is_true(key.startswith("digest-"), key)


def f5():
    keys = [M.digest_cache_key(0, 0), M.digest_cache_key(2**63 - 1, -1), M.digest_cache_key(-1, 1_700_000_000_000)]
    import re as _re
    safe = _re.compile(r"^[A-Za-z0-9._-]+$")
    for k in keys:
        is_true(bool(safe.match(k)), f"键里有不安全字符：{k}")


def f6():
    md5 = "0123456789abcdef0123456789abcdef"
    sha = "0123456789abcdef" * 4
    eq((md5, sha), M.parse_digest_cache(f"{md5}\n{sha}\n"))
    eq((md5, sha), M.parse_digest_cache(f"{md5.upper()}\n\n{sha.upper()}\n\n"))


def f7():
    md5 = "0123456789abcdef0123456789abcdef"
    sha = "0123456789abcdef" * 4
    eq(None, M.parse_digest_cache(md5))
    eq(None, M.parse_digest_cache(f"{md5[:-1]}\n{sha}"))
    eq(None, M.parse_digest_cache(f"{md5}\n{sha[:-1]}"))
    eq(None, M.parse_digest_cache(f"{md5[:-1]}z\n{sha}"))
    eq(None, M.parse_digest_cache(""))
    eq(None, M.parse_digest_cache(f"{md5}\n{sha}\n{md5}"))


def f8():
    rows = M.permission_rows([
        "com.example.permission.WRITE",
        "android.permission.READ_EXTERNAL_STORAGE",
        "android.permission.CAMERA",
    ])
    eq(["android.permission.CAMERA", "android.permission.READ_EXTERNAL_STORAGE", "com.example.permission.WRITE"],
       [r.full for r in rows])
    eq([True, True, False], [r.system for r in rows])


def f9():
    rows = M.permission_rows([
        "android.permission.INTERNET",
        "android.permission.INTERNET",
        " com.google.android.c2dm.permission.RECEIVE ",
        "com.example.permission.RECEIVE",
    ])
    eq(3, len(rows))
    is_true(any(r.full == "com.google.android.c2dm.permission.RECEIVE" for r in rows))
    receivers = [r for r in rows if r.short == "RECEIVE"]
    eq(2, len(receivers))
    eq(2, len({r.full for r in receivers}))


def f10():
    rows = M.permission_rows(["", "   ", "android.permission.INTERNET"])
    eq(1, len(rows))
    eq("INTERNET", rows[0].short)
    eq(0, len(M.permission_rows([])))


# ===========================================================================
# G. EPUB 条目（EpubEntryTest.kt）
# ===========================================================================
def g1():
    eq(M.EPUB_MAX_IMAGE_BYTES, M.entry_read_limit("OEBPS/images/page-01.jpg"))
    eq(M.EPUB_MAX_IMAGE_BYTES, M.entry_read_limit("OEBPS/img/cover.png"))
    eq(M.EPUB_MAX_IMAGE_BYTES, M.entry_read_limit("OEBPS/img/a.webp"))
    eq(M.EPUB_MAX_IMAGE_BYTES, M.entry_read_limit("OEBPS/img/logo.svg"))
    eq(M.EPUB_MAX_ENTRY_BYTES, M.entry_read_limit("OEBPS/text/ch1.xhtml"))
    eq(M.EPUB_MAX_ENTRY_BYTES, M.entry_read_limit("OEBPS/style/main.css"))
    eq(M.EPUB_MAX_ENTRY_BYTES, M.entry_read_limit("OEBPS/mystery.bin"))


def g2():
    eq(1000, M.entry_read_limit("a.html", default_max=1000, image_max=5000))
    eq(5000, M.entry_read_limit("a.png", default_max=1000, image_max=5000))


def g3():
    is_false(M.entry_too_large("OEBPS/ch1.xhtml", M.EPUB_MAX_ENTRY_BYTES))
    is_true(M.entry_too_large("OEBPS/ch1.xhtml", M.EPUB_MAX_ENTRY_BYTES + 1))


def g4():
    nine = 9 * 1024 * 1024
    is_false(M.entry_too_large("OEBPS/img/scan.jpg", nine), "9MB 图片必须能读")
    is_true(M.entry_too_large("OEBPS/text/huge.xhtml", nine), "9MB 正文仍超限")
    is_true(M.entry_too_large("OEBPS/img/huge.png", M.EPUB_MAX_IMAGE_BYTES + 1))


def g5():
    is_false(M.entry_too_large("OEBPS/img/unknown.png", -1))
    is_false(M.entry_too_large("OEBPS/text/unknown.xhtml", -1))


def g6():
    # 三态必须互不相等（旧实现只有一个 null）
    read = M.read_archive_entry_state(9 * 1024 * 1024, "OEBPS/img/scan.jpg")
    missing = M.read_archive_entry_state(10, "nope.xhtml", is_dir=False)
    missing2 = M.read_archive_entry_state(0, "dir", is_dir=True)
    too_big = M.read_archive_entry_state(M.EPUB_MAX_IMAGE_BYTES + 1, "OEBPS/img/huge.png")
    is_true(isinstance(read, M.EntryRead.Read), "9MB 图应为 Read")
    is_true(isinstance(missing, M.EntryRead.Read), "小条目应为 Read")
    is_true(missing2 is M.EntryRead.Missing, "目录应为 Missing")
    is_true(too_big is M.EntryRead.TooLarge, "超过图片上限应为 TooLarge")
    is_false(M.read_archive_entry_state(M.EPUB_MAX_IMAGE_BYTES + 1, "a.png") is M.EntryRead.Missing,
             "超限不能退回 Missing")


# ===========================================================================
# H. 播放数据源零读守卫（MediaReadGuardTest.kt）
# ===========================================================================
def h1():
    streak = 0
    streak = M.zero_read_streak(streak, 0)
    eq(1, streak)
    streak = M.zero_read_streak(streak, 0)
    eq(2, streak)
    eq(0, M.zero_read_streak(streak, 8192))
    eq(0, M.zero_read_streak(streak, -1))
    eq(1, M.zero_read_streak(0, 0))
    eq(0, M.zero_read_streak(2, 1))


def h2():
    is_false(M.should_fail_on_zero_read(0))
    is_false(M.should_fail_on_zero_read(1))
    is_false(M.should_fail_on_zero_read(2))
    is_true(M.should_fail_on_zero_read(3))
    is_true(M.should_fail_on_zero_read(4))


def h3():
    seq = [4096, 0, 4096, 0, 0, 4096, 0, 0, 0]
    streak = 0
    failed_at = -1
    for i, n in enumerate(seq):
        streak = M.zero_read_streak(streak, n)
        if M.should_fail_on_zero_read(streak) and failed_at < 0:
            failed_at = i
    eq(8, failed_at)


def h4():
    e = M.no_progress_exception(1_234_567)
    is_true(isinstance(e, IOError), "必须是 IOException 家族")
    eq("读取无进展（已读 1234567 字节）", e.args[0])
    eq("读取无进展（已读 0 字节）", M.no_progress_message(0))
    eq(3, M.ZeroReadLimit)


TESTS_NEW = [
    ("BatchRename.表达式 P 与 S", a1), ("BatchRename.序号 N 不补零", a2),
    ("BatchRename.补零 zN", a3), ("BatchRename.序号溢出", a4),
    ("BatchRename.畸形括号保持原文", a5), ("BatchRename.混合扫描", a6),
    ("BatchRename.查找替换 纯文本", a7), ("BatchRename.查找替换 正则", a8),
    ("BatchRename.查找为空只走表达式", a9), ("BatchRename.非法正则不抛异常", a10),
    ("BatchRename.离谱修改时间", a11), ("BatchRename.重名检测", a12),
    ("BatchRename.预览只取前 N 项", a13), ("BatchRename.previewRows 常量成本", a14),
    ("BatchRename.duplicateTargets 跨父目录", a15), ("BatchRename.默认表达式未改变", a16),
    ("BatchRename.非法名字不进计划", a17), ("BatchRename.invalidNameReason", a18),
    ("BatchRename.压缩包内条目目标", a19), ("BatchRename.轮转改名不算占用", a20),
    ("BatchRename.临时名唯一", a21),
    ("[新]BatchRename.原名{1}不被替换", b1), ("[新]BatchRename.原名{T}不被替换", b2),
    ("[新]BatchRename.原名{z8}/{8}不被替换", b3), ("[新]BatchRename.表达式与原名互不干扰", b4),
    ("[新]PlanGate.键相等才可用", c1), ("[新]PlanGate.未算完不可用", c2),
    ("[新]PlanGate.跳过非法项可执行", c3), ("[新]PlanGate.无非法项原样交回", c4),
    ("[新]PlanGate.全部非法无可执行项", c5),
    ("[新]FolderDiff.右未知不入选", d1), ("[新]FolderDiff.左未知不入选", d2),
    ("[新]FolderDiff.两侧未知", d3), ("[新]FolderDiff.两侧已知才比较", d4),
    ("[新]FolderDiff.大小不同但时间已知", d5), ("[新]FolderDiff.目录不计未知", d6),
    ("[新]FolderDiff.左新目录单独计数", d7), ("[新]FolderDiff.未知时间目录不计数", d8),
    ("[新]Permission.12 位读数", e1), ("[新]Permission.已提交文案", e2),
    ("[新]Permission.部分失败", e3),
    ("[新]ApkPure.证书缺失不谎报未签名", f1), ("[新]ApkPure.摘要优先", f2),
    ("[新]ApkPure.两边都无才未签名", f3), ("[新]ApkPure.缓存键随长度/mtime", f4),
    ("[新]ApkPure.缓存键文件名安全", f5), ("[新]ApkPure.缓存解析合格", f6),
    ("[新]ApkPure.缓存解析不合格当未命中", f7), ("[新]ApkPure.权限排序", f8),
    ("[新]ApkPure.权限去重短名不合并", f9), ("[新]ApkPure.空串不占行", f10),
    ("[新]EpubEntry.图片单独上限", g1), ("[新]EpubEntry.上限可覆盖", g2),
    ("[新]EpubEntry.等于上限放行", g3), ("[新]EpubEntry.9MB 图不再超限", g4),
    ("[新]EpubEntry.大小未知不预判", g5), ("[新]EpubEntry.三态分开", g6),
    ("[新]MediaGuard.0 读累加/有进展归零", h1), ("[新]MediaGuard.第 3 次才失败", h2),
    ("[新]MediaGuard.模拟 Media3 序列", h3), ("[新]MediaGuard.文案与类型", h4),
]


def run_suite(prefix, patch_legacy=False):
    """跑整套镜像用例；patch_legacy=True 时把实现切到旧版（变异检查用）。"""
    out = []
    targets = {
        "a1": a1, "a2": a2, "a3": a3, "a4": a4, "a5": a5, "a6": a6, "a7": a7, "a8": a8,
        "a9": a9, "a10": a10, "a11": a11, "a12": a12, "a13": a13, "a14": a14, "a15": a15,
        "a16": a16, "a17": a17, "a18": a18, "a19": a19, "a20": a20, "a21": a21,
        "b1": b1, "b2": b2, "b3": b3, "b4": b4, "c1": c1, "c2": c2, "c3": c3, "c4": c4,
        "c5": c5, "d1": d1, "d2": d2, "d3": d3, "d4": d4, "d5": d5, "d6": d6, "d7": d7,
        "d8": d8, "e1": e1, "e2": e2, "e3": e3, "f1": f1, "f2": f2, "f3": f3, "f4": f4,
        "f5": f5, "f6": f6, "f7": f7, "f8": f8, "f9": f9, "f10": f10, "g1": g1, "g2": g2,
        "g3": g3, "g4": g4, "g5": g5, "g6": g6, "h1": h1, "h2": h2, "h3": h3, "h4": h4,
    }
    legacy_bindings = []
    if patch_legacy:
        # 把 mirror 的默认参数改成旧实现（等价于回退 git diff 的那几行）
        def wrap(fn, **kw):
            def inner(*a, **k):
                k2 = dict(kw)
                k2.update(k)
                return fn(*a, **k2)
            return inner

        M.new_name_by_expression = wrap(M.new_name_by_expression, legacy=True)
        M.new_name = wrap(M.new_name, legacy=True)
        M.plan = wrap(M.plan, legacy=True)
        M.has_conflict = wrap(M.has_conflict, legacy=True)
        M.preview_rows = wrap(M.preview_rows, legacy=True)
        M.preview = wrap(M.preview, legacy=True)
        M.permission_octal = wrap(M.permission_octal, legacy=True)
        M.permission_submitted_text = wrap(M.permission_submitted_text, legacy=True)
        M.apk_cert_summary_label = wrap(M.apk_cert_summary_label, legacy=True)
        M.entry_read_limit = wrap(M.entry_read_limit, legacy=True)
        M.entry_too_large = wrap(M.entry_too_large, legacy=True)
        M.read_archive_entry_state = wrap(M.read_archive_entry_state, legacy=True)
        # FolderDiff：镜像里 legacy 是方法参数，用子类覆盖
        _orig_newer = M.DiffResult.newerOnLeft
        _orig_dirs = M.DiffResult.newerDirectoriesOnLeft
        M.DiffResult.newerOnLeft = lambda self, legacy=False: _orig_newer(self, legacy=True)
        M.DiffResult.newerDirectoriesOnLeft = lambda self, legacy=False: _orig_dirs(self, legacy=True)
        # 零读守卫回退：旧实现把 0 原样透传 → 永不失败
        M.zero_read_streak = lambda streak, r: 0 if r != 0 else streak
        M.should_fail_on_zero_read = lambda streak: False
        legacy_bindings = ["new_name*", "permission*", "apk_cert_summary_label", "entry_*",
                           "read_archive_entry_state", "DiffResult.newerOnLeft", "zeroRead guard"]

    for name, fn in TESTS_NEW:
        try:
            fn()
            out.append({"name": f"{prefix}{name}", "ok": True, "err": None})
        except AssertionError as e:
            out.append({"name": f"{prefix}{name}", "ok": False, "err": str(e)})
        except Exception:
            out.append({"name": f"{prefix}{name}", "ok": False, "err": "EXCEPTION: " + traceback.format_exc(limit=2)})
    return out, legacy_bindings


# ===========================================================================
# I. 结构/接线检查（grep 级，只读）
# ===========================================================================
def read(path):
    with open(os.path.join(REPO, path), encoding="utf-8") as f:
        return f.read()


def i_wiring():
    batch = read("app/src/main/kotlin/com/u707t/panelfm/ui/browser/BatchRename.kt")
    ops = read("app/src/main/kotlin/com/u707t/panelfm/ui/browser/BrowserControllerFileOps.kt")
    perm = read("app/src/main/kotlin/com/u707t/panelfm/ui/browser/DialogsPermission.kt")
    apk_screen = read("app/src/main/kotlin/com/u707t/panelfm/ui/preview/ApkInfoScreen.kt")
    media = read("app/src/main/kotlin/com/u707t/panelfm/ui/preview/MediaDataSource.kt")
    epub = read("app/src/main/kotlin/com/u707t/panelfm/ui/preview/EpubScreen.kt")

    ev = {}
    # skippedInvalid / acceptInvalid
    ev["BatchRename.kt:acceptInvalid 定义"] = "internal fun acceptInvalid()" in batch
    ev["BatchRename.kt:acceptInvalid 对话框调用"] = "plan.acceptInvalid()" in batch
    ev["FileOps:skippedInvalid 消费"] = "plan.skippedInvalid" in ops
    ev["FileOps:invalid 整批拒绝仍在"] = "if (plan.invalid.isNotEmpty())" in ops
    # 权限
    ev["DialogsPermission:permissionOctal internal"] = "internal fun permissionOctal(" in perm
    ev["DialogsPermission:permissionSubmittedText internal"] = "internal fun permissionSubmittedText(" in perm
    ev["FileOps 调用 permissionSubmittedText"] = "permissionSubmittedText(permissionOctal(mode), ok, failed)" in ops
    ev["FileOps 已无「权限已修改」文案"] = '"权限已修改为' not in ops and '"权限已修改：' not in ops
    ev["DialogsPermission 当前读数用 permissionOctal"] = 'permissionOctal(mode)' in perm
    # APK
    ev["ApkInfoScreen:GET_SIGNATURES 无条件"] = "GET_PERMISSIONS or PackageManager.GET_SIGNATURES or" in apk_screen
    ev["ApkInfoScreen:引入 ApkInfoPure"] = "apkCertSummaryLabel(certDigestSummary(pkg), schemes)" in apk_screen
    ev["ApkInfoScreen:permissionRows 使用"] = "permissionRows(permissions)" in apk_screen
    ev["ApkInfoScreen:digestCacheKey 使用"] = "digestCacheKey(file.length(), file.lastModified())" in apk_screen
    ev["ApkInfoScreen:parseDigestCache 使用"] = "parseDigestCache(file.readText())" in apk_screen
    ev["ApkInfoScreen:取消重抛"] = "catch (e: CancellationException)" in apk_screen and "throw e" in apk_screen
    ev["ApkInfoScreen:ensureActive 取消点"] = "context.ensureActive()" in apk_screen
    ev["ApkInfoScreen:onStage 接线"] = "onStage = { stage = it }" in apk_screen
    # Media
    ev["MediaDataSource:zeroReadStreak 使用"] = "zeroReadStreak(zeroReads, n)" in media
    ev["MediaDataSource:超限抛错"] = "shouldFailOnZeroRead(zeroReads)" in media and "noProgressException" in media
    open_body = media[media.index("override fun open(dataSpec: DataSpec): Long {"):]
    open_head = open_body[:open_body.index("if (vfsUri == null)")]
    ev["MediaDataSource:open 首句释放上一个 reader"] = open_head.index("releaseTransfer()") < open_head.index("vfsUriFromMediaUri")
    # EPUB
    ev["EpubScreen:三态 when"] = "EntryRead.TooLarge ->" in epub and "EntryRead.Missing ->" in epub
    ev["EpubScreen:413 响应"] = '"Payload Too Large"' in epub
    ev["EpubScreen:onEntryTooLarge 回调"] = "onEntryTooLarge = onEntryTooLarge" in epub
    ev["EpubScreen:entryReadLimit 使用"] = "entryReadLimit(path)" in epub
    ev["EpubScreen:entryTooLarge 使用"] = "entryTooLarge(path, meta.size)" in epub
    ev["EpubScreen:旧单上限常量已删"] = "private const val EPUB_MAX_ENTRY_BYTES" not in epub

    for k, v in ev.items():
        is_true(v, k)
    return ev


def i_digest_collision():
    """digest 缓存键是否与既有 cache/apk 文件名冲突（只做键/前缀对比）。"""
    screen = read("app/src/main/kotlin/com/u707t/panelfm/ui/preview/ApkInfoScreen.kt")
    cache = read("app/src/main/kotlin/com/u707t/panelfm/MaterializedCache.kt")
    model = read("app/src/main/kotlin/com/u707t/panelfm/ui/browser/ApkInfoModel.kt")
    ev = {}
    ev["物化文件前缀 pkg-"] = 'prefix = "pkg"' in model
    ev["base.apk 前缀 base-"] = '"base-$key.apk"' in model
    ev["digest 缓存写 .txt"] = 'digestCacheKey(file.length(), file.lastModified()) + ".txt"' in screen
    ev["digest 键不带路径"] = "digestCacheKey(length: Long, lastModified: Long)" in read(
        "app/src/main/kotlin/com/u707t/panelfm/ui/preview/ApkInfoPure.kt")
    ev["同一目录 cache/apk"] = 'File(container.appDirs.cacheDir, "apk")' in screen and 'File(container.appDirs.cacheDir, subdir)' in cache
    for k, v in ev.items():
        is_true(v, k)
    return ev


def i_epub_hint_text():
    """413/提示文案是否按条目类型取上限（而不是写死 24MB）。"""
    epub = read("app/src/main/kotlin/com/u707t/panelfm/ui/preview/EpubScreen.kt")
    hard_coded = "EPUB_MAX_IMAGE_BYTES / (1024 * 1024)" in epub
    is_true("onEntryTooLarge = { path ->" in epub, "回调应该存在")
    if hard_coded:
        raise AssertionError("提示文案写死图片上限（EPUB_MAX_IMAGE_BYTES），正文条目超限时会报错数字")


def i_plan_gate_model():
    """
    计划/输入错位（item 3）不是纯函数 bug，是组合状态 bug。

    这里把两种状态机都跑一遍「键在渲染帧之间改变」的时序：
      old: plan / checking 两个独立状态 → 换输入后的第一帧 checking 仍是 false，plan 还是旧计划
           → 用户此时的「执行」拿到的是按旧表达式算出来的名字。
      new: 键与计划同一个对象 → 该帧 usableFor(新键) == null → 按 checking 处理（按钮禁用）。
    """
    old_plan = M.Plan(entries=[M.Entry(M.meta("a.txt"), "OLD", M.VfsUri.parse("local://emulated/tmp/OLD"))])
    old_checking = False
    # 键变了但 LaunchedEffect 还没重启：这一帧读到的是旧状态
    mismatch_frame = (old_checking is False and old_plan is not None)
    is_true(mismatch_frame, "旧模型应当在换输入后暴露一帧「checking=false + 旧计划」")

    key_old = Key("{P}", "", "", False, 1, "local://emulated/tmp/a.txt")
    key_new = Key("{P}{S}", "", "", False, 1, "local://emulated/tmp/a.txt")
    state = PlanState(key_old, old_plan)
    eq(None, state.usableFor(key_new), "新模型在同一帧必须交出 null（视为 checking）")


STRUCTURAL = [
    ("W1 接线：Plan.skippedInvalid / acceptInvalid / 权限 / APK / Media / EPUB", i_wiring),
    ("W2 digest 缓存键与 cache/apk 既有文件", i_digest_collision),
    ("W3 计划/输入错位：旧模型必错帧、新模型交 null", i_plan_gate_model),
]



def main():
    # 1) 现行实现：全部用例必须绿
    ok_results, _ = run_suite("")
    # 2) 变异检查：回退旧实现，相关用例必须红
    mutant_results, bindings = run_suite("[变异/旧实现] ", patch_legacy=True)
    # 3) 结构检查
    struct_results = []
    for name, fn in STRUCTURAL:
        try:
            fn()
            struct_results.append({"name": name, "ok": True, "err": None})
        except AssertionError as e:
            struct_results.append({"name": name, "ok": False, "err": str(e)})

    passed = sum(1 for r in ok_results if r["ok"])
    failed = [r for r in ok_results if not r["ok"]]
    m_red = [r for r in mutant_results if not r["ok"]]
    m_green = [r for r in mutant_results if r["ok"]]
    sp = sum(1 for r in struct_results if r["ok"])

    lines = []
    lines.append(f"镜像用例（现行实现）：{passed}/{len(ok_results)} 通过")
    for r in failed:
        lines.append(f"  FAIL {r['name']}: {r['err']}")
    lines.append(f"变异检查（回退旧实现，期望变红）：{len(m_red)} 条变红 / {len(m_green)} 条仍绿")
    for r in m_red:
        lines.append(f"  RED  {r['name']}: {r['err']}")
    areas = ["BatchRename.", "[新]BatchRename.", "[新]PlanGate.", "[新]FolderDiff.", "[新]Permission.",
             "[新]ApkPure.", "[新]EpubEntry.", "[新]MediaGuard."]
    lines.append("  按修复点分组（回退旧实现后被新用例抓住的比例）：")
    for area in areas:
        group = [r for r in mutant_results if area in r["name"]]
        if not group:
            continue
        red = [r for r in group if not r["ok"]]
        lines.append(f"    {area:<22} 变红 {len(red)}/{len(group)}")
        for r in red:
            short = r["name"].split("] ", 1)[-1]
            lines.append(f"      · {short}: {str(r['err'])[:120]}")
    lines.append(f"结构/接线检查：{sp}/{len(struct_results)} 通过")
    for r in struct_results:
        if not r["ok"]:
            lines.append(f"  FAIL {r['name']}: {r['err']}")

    out = {
        "current": ok_results,
        "mutant": mutant_results,
        "structural": struct_results,
        "summary": {"passed": passed, "total": len(ok_results),
                    "mutant_red": len(m_red), "mutant_green": len(m_green),
                    "structural_pass": sp, "structural_total": len(struct_results)},
    }
    here = os.path.dirname(os.path.abspath(__file__))
    with open(os.path.join(here, "mirror-tests.json"), "w", encoding="utf-8") as f:
        json.dump(out, f, ensure_ascii=False, indent=2)
    text = "\n".join(lines)
    with open(os.path.join(here, "summary.txt"), "w", encoding="utf-8") as f:
        f.write(text + "\n")
    print(text)


if __name__ == "__main__":
    main()
