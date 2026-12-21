# -*- coding: utf-8 -*-
"""
review2-ui 复核用「纯逻辑镜像」。

本机没有 Android SDK、没有 kotlinc、没有 gradle（GRADLE_USER_HOME 里也没有
kotlin-compiler-embeddable 的 jar），所以 JVM 单测无法实跑。这个文件把本轮被审的
**纯函数**逐行照抄成 Python（同名、同控制流、同边界），用同一批断言跑。

每个函数都有 legacy 变体：legacy=True = 修复前的旧实现。用于「回退旧实现必红」对照。

不是替代 JVM 单测：它证明的是「算法语义 + 断言能抓住回归」，不证明 Kotlin 能编译。
"""
from __future__ import annotations

import datetime
import hashlib
import re
from dataclasses import dataclass, field, replace
from typing import Callable, Iterable, List, Optional, Sequence, Tuple

INT_MAX = 2**31 - 1


# ---------------------------------------------------------------------------
# VfsUri 最小模型（只用于 BatchRename.plan 的 parent/child/toString）
# ---------------------------------------------------------------------------
@dataclass(frozen=True)
class VfsUri:
    scheme: str
    host: str
    path: str

    @staticmethod
    def of(scheme: str, host: str, path: str) -> "VfsUri":
        return VfsUri(scheme, host, path)

    @staticmethod
    def parse(s: str) -> "VfsUri":
        # scheme://host/path
        scheme, rest = s.split("://", 1)
        host, _, path = rest.partition("/")
        return VfsUri(scheme, host, "/" + path)

    def __str__(self) -> str:
        return f"{self.scheme}://{self.host}{self.path}"

    @property
    def displayPath(self) -> str:
        return self.path

    @property
    def name(self) -> str:
        return self.path.rsplit("/", 1)[-1]

    @property
    def parent(self) -> Optional["VfsUri"]:
        p = self.path
        idx = p.rfind("/")
        if idx <= 0:
            return None
        return VfsUri(self.scheme, self.host, p[:idx])

    def child(self, name: str) -> "VfsUri":
        return VfsUri(self.scheme, self.host, self.path + "/" + name)


@dataclass(frozen=True)
class FileMetadata:
    uri: VfsUri
    name: str
    is_directory: bool = False
    size: int = 0
    last_modified: int = 0

    @property
    def isDirectory(self) -> bool:
        return self.is_directory

    def with_uri(self, uri: VfsUri) -> "FileMetadata":
        return replace(self, uri=uri)


def meta(name: str, modified: int = 1_700_000_000_000, base: str = "/tmp",
         scheme: str = "local", host: str = "emulated") -> FileMetadata:
    return FileMetadata(VfsUri.of(scheme, host, f"{base}/{name}"), name, False, 10, modified)


def meta_dir(name: str, modified: int, base: str = "/left") -> FileMetadata:
    return FileMetadata(VfsUri.of("local", "emulated", f"{base}/{name}"), name, True, 0, modified)


# ---------------------------------------------------------------------------
# BatchRename（BatchRename.kt）
# ---------------------------------------------------------------------------
@dataclass(frozen=True)
class Entry:
    source: FileMetadata
    newName: str
    target: VfsUri


@dataclass(frozen=True)
class Invalid:
    source: FileMetadata
    name: str
    reason: str


@dataclass(frozen=True)
class PreviewRow:
    old: str
    new: str
    note: Optional[str] = None


@dataclass(frozen=True)
class Plan:
    entries: List[Entry] = field(default_factory=list)
    unchanged: int = 0
    invalid: List[Invalid] = field(default_factory=list)
    preview: List[PreviewRow] = field(default_factory=list)
    skippedInvalid: int = 0

    @property
    def isEmpty(self) -> bool:
        return len(self.entries) == 0

    @property
    def skipped(self) -> int:
        return self.unchanged + len(self.invalid) + self.skippedInvalid

    def acceptInvalid(self) -> "Plan":
        if not self.invalid:
            return self
        return replace(self, invalid=[], skippedInvalid=len(self.invalid))


PREVIEW_LIMIT = 8
TEMP_PREFIX = ".panelfm-rename-"


def time_text(last_modified: int) -> str:
    if last_modified > 0:
        try:
            dt = datetime.datetime.fromtimestamp(last_modified / 1000.0)
            if dt.year > 9999 or dt.year < 1:
                raise ValueError("year out of range")
            return dt.strftime("%Y%m%d_%H%M%S")
        except Exception:
            return str(last_modified)
    return datetime.datetime.now().strftime("%Y%m%d_%H%M%S")


def new_name_by_expression(expression: str, item: FileMetadata, index: int,
                           legacy: bool = False) -> str:
    dot = item.name.rfind(".")
    prefix = item.name[:dot] if dot > 0 else item.name
    suffix = item.name[dot:] if dot > 0 else ""

    if legacy:
        # 旧实现：先 replace 占位符，再对**整串（已含原名）**跑序号扫描
        result = expression if expression.strip() else "{P}{S}"
        result = result.replace("{P}", prefix).replace("{S}", suffix).replace("{T}", time_text(item.last_modified))
        return _replace_sequence_tokens_legacy(result, index)

    source = expression if expression.strip() else "{P}{S}"
    out: List[str] = []
    cursor = 0
    n = len(source)
    while cursor < n:
        if source[cursor] != "{":
            out.append(source[cursor])
            cursor += 1
            continue
        if source.startswith("{P}", cursor):
            out.append(prefix)
            cursor += 3
            continue
        if source.startswith("{S}", cursor):
            out.append(suffix)
            cursor += 3
            continue
        if source.startswith("{T}", cursor):
            out.append(time_text(item.last_modified))
            cursor += 3
            continue
        digit_start = cursor + 1
        zero_pad = digit_start < n and source[digit_start] == "z"
        if zero_pad:
            digit_start += 1
        end = digit_start
        while end < n and source[end].isdigit() and source[end].isascii():
            end += 1
        if end == digit_start or end >= n or source[end] != "}":
            out.append(source[cursor])
            cursor += 1
            continue
        digits = source[digit_start:end]
        try:
            start = int(digits)
        except ValueError:
            start = 0
        value = min(start + index, INT_MAX)
        text = str(value)
        out.append(text.rjust(max(2, len(digits)), "0") if zero_pad else text)
        cursor = end + 1
    return "".join(out)


def _replace_sequence_tokens_legacy(s: str, index: int) -> str:
    out: List[str] = []
    cursor = 0
    n = len(s)
    while cursor < n:
        if s[cursor] != "{":
            out.append(s[cursor])
            cursor += 1
            continue
        digit_start = cursor + 1
        zero_pad = digit_start < n and s[digit_start] == "z"
        if zero_pad:
            digit_start += 1
        end = digit_start
        while end < n and s[end].isdigit() and s[end].isascii():
            end += 1
        if end == digit_start or end >= n or s[end] != "}":
            out.append(s[cursor])
            cursor += 1
            continue
        digits = s[digit_start:end]
        start = int(digits)
        value = min(start + index, INT_MAX)
        text = str(value)
        out.append(text.rjust(max(2, len(digits)), "0") if zero_pad else text)
        cursor = end + 1
    return "".join(out)


def new_name(expression: str, item: FileMetadata, index: int, find: str = "",
             replace_: str = "", use_regex: bool = False, legacy: bool = False) -> str:
    base = new_name_by_expression(expression, item, index, legacy=legacy)
    if not find:
        return base
    try:
        if not use_regex:
            return base.replace(find, replace_)
        try:
            compiled = re.compile(find)
        except re.error:
            return base
        return compiled.sub(replace_, base)
    except Exception:
        return base


def invalid_name_reason(name: str) -> Optional[str]:
    if name == "":
        return "名字为空"
    if name.strip() == "":
        return "名字只有空白字符"
    if name in (".", ".."):
        return "名字不能是 . 或 .."
    if "/" in name:
        return "名字不能包含 /"
    if "\\" in name:
        return "名字不能包含 \\"
    if "\u0000" in name:
        return "名字不能包含空字符"
    if len(name) > 255:
        return "名字超过 255 个字符"
    return None


def plan(items: Sequence[FileMetadata], expression: str, find: str = "", replace_: str = "",
         use_regex: bool = False, preview_limit: int = PREVIEW_LIMIT,
         legacy: bool = False) -> Plan:
    entries: List[Entry] = []
    invalid: List[Invalid] = []
    preview: List[PreviewRow] = []
    unchanged = 0
    for index, item in enumerate(items):
        name = new_name(expression, item, index, find, replace_, use_regex, legacy=legacy)
        same = name == item.name
        if same:
            unchanged += 1
        reason = None if same else invalid_name_reason(name)
        if len(preview) < preview_limit:
            preview.append(PreviewRow(item.name, name, reason if reason is not None else ("未改变" if same else None)))
        if same:
            continue
        parent = item.uri.parent
        if parent is None:
            invalid.append(Invalid(item, name, "无法确定所在目录"))
        elif reason is not None:
            invalid.append(Invalid(item, name, reason))
        else:
            entries.append(Entry(item, name, parent.child(name)))
    return Plan(entries=entries, unchanged=unchanged, invalid=invalid, preview=preview)


def duplicate_targets(entries: Iterable[Entry]) -> set:
    counts = {}
    for e in entries:
        counts[e.target] = counts.get(e.target, 0) + 1
    return {k for k, v in counts.items() if v > 1}


def has_conflict(items: Sequence[FileMetadata], expression: str, find: str = "",
                 replace_: str = "", use_regex: bool = False, legacy: bool = False) -> bool:
    return len(duplicate_targets(plan(items, expression, find, replace_, use_regex, legacy=legacy).entries)) > 0


def preview_rows(items: Sequence[FileMetadata], expression: str, find: str, replace_: str,
                 use_regex: bool, limit: int = PREVIEW_LIMIT, legacy: bool = False) -> List[PreviewRow]:
    rows = []
    for index, item in enumerate(list(items)[:limit]):
        name = new_name(expression, item, index, find, replace_, use_regex, legacy=legacy)
        same = name == item.name
        rows.append(PreviewRow(item.name, name, "未改变" if same else invalid_name_reason(name)))
    return rows


def preview(items: Sequence[FileMetadata], expression: str, limit: int = 8, find: str = "",
            replace_: str = "", use_regex: bool = False, legacy: bool = False):
    return [(item.name, new_name(expression, item, i, find, replace_, use_regex, legacy=legacy))
            for i, item in enumerate(list(items)[:limit])]


def temp_name(index: int, stamp: int) -> str:
    return f"{TEMP_PREFIX}{stamp}-{index}"


def occupied_targets(entries: Sequence[Entry], exists: Callable[[Entry], bool]) -> List[str]:
    if not entries:
        return []
    sources = {str(e.source.uri) for e in entries}
    out = []
    for e in entries:
        if str(e.target) in sources:
            continue
        if exists(e):
            out.append(e.newName)
    return out


# ---------------------------------------------------------------------------
# FolderDiff（FolderDiff.kt）
# ---------------------------------------------------------------------------
class DiffState:
    ONLY_LEFT = "ONLY_LEFT"
    ONLY_RIGHT = "ONLY_RIGHT"
    DIFFERENT = "DIFFERENT"
    IDENTICAL = "IDENTICAL"


@dataclass(frozen=True)
class DiffEntry:
    name: str
    state: str
    left: Optional[FileMetadata]
    right: Optional[FileMetadata]


def _is_file_pair(e: DiffEntry) -> bool:
    return not (e.left is not None and e.left.isDirectory) and not (e.right is not None and e.right.isDirectory)


def _has_known_times(e: DiffEntry) -> bool:
    lt = e.left.last_modified if e.left else 0
    rt = e.right.last_modified if e.right else 0
    return lt > 0 and rt > 0


def _lt(e: DiffEntry) -> int:
    return e.left.last_modified if e.left else 0


def _rt(e: DiffEntry) -> int:
    return e.right.last_modified if e.right else 0


@dataclass(frozen=True)
class DiffResult:
    leftDir: VfsUri
    rightDir: VfsUri
    entries: List[DiffEntry]
    identical: int
    different: int
    onlyLeft: int
    onlyRight: int

    def newerOnLeft(self, legacy: bool = False) -> List[DiffEntry]:
        if legacy:
            return [e for e in self.entries
                    if e.state == DiffState.DIFFERENT
                    and not (e.left is not None and e.left.isDirectory)
                    and not (e.right is not None and e.right.isDirectory)
                    and _lt(e) > _rt(e)]
        return [e for e in self.entries
                if e.state == DiffState.DIFFERENT and _is_file_pair(e) and _has_known_times(e) and _lt(e) > _rt(e)]

    def newerDirectoriesOnLeft(self, legacy: bool = False) -> int:
        if legacy:
            return sum(1 for e in self.entries
                       if e.state == DiffState.DIFFERENT
                       and ((e.left is not None and e.left.isDirectory) or (e.right is not None and e.right.isDirectory))
                       and _lt(e) > _rt(e))
        return sum(1 for e in self.entries
                   if e.state == DiffState.DIFFERENT and not _is_file_pair(e) and _has_known_times(e) and _lt(e) > _rt(e))

    def unknownTimes(self) -> int:
        return sum(1 for e in self.entries
                   if e.state == DiffState.DIFFERENT and _is_file_pair(e) and not _has_known_times(e))

    def onlyLeftEntries(self) -> List[DiffEntry]:
        return [e for e in self.entries if e.state == DiffState.ONLY_LEFT]


# ---------------------------------------------------------------------------
# 权限（DialogsPermission.kt）
# ---------------------------------------------------------------------------
def permission_octal(mode: int, legacy: bool = False) -> str:
    s = format(mode & 0xFFF, "o")
    return s if legacy else s.rjust(4, "0")


def permission_submitted_text(octal: str, ok: int, failed: int, legacy: bool = False) -> str:
    if legacy:
        if failed == 0:
            return f"权限已修改为 {octal}（{ok} 项）"
        return f"权限已修改：成功 {ok} 项，失败 {failed} 项"
    if failed == 0:
        return f"权限已提交 {octal}（{ok} 项；实际以服务器返回为准）"
    return f"权限已提交 {octal}：成功 {ok} 项，失败 {failed} 项（实际以服务器返回为准）"


# ---------------------------------------------------------------------------
# APK 整页纯逻辑（ApkInfoPure.kt）
# ---------------------------------------------------------------------------
@dataclass(frozen=True)
class SignatureSchemes:
    v1: bool = False
    v2: bool = False
    v3: bool = False
    v31: bool = False

    @property
    def any(self) -> bool:
        return self.v1 or self.v2 or self.v3 or self.v31

    def label(self) -> str:
        if not self.any:
            return SignatureSchemes.UNSIGNED
        parts = []
        if self.v1:
            parts.append("V1")
        if self.v2:
            parts.append("V2")
        if self.v3:
            parts.append("V3")
        if self.v31:
            parts.append("V3.1")
        return " + ".join(parts)

    UNSIGNED = "未签名"
    NONE = None  # 占位，见下方赋值


SignatureSchemes.NONE = SignatureSchemes()


def apk_cert_summary_label(cert_digest: Optional[str], schemes: SignatureSchemes,
                           legacy: bool = False) -> str:
    if legacy:
        # 旧实现：读不到直接说「未签名」（漏 GET_SIGNATURES 时就是谎报）
        return cert_digest if cert_digest else SignatureSchemes.UNSIGNED
    if cert_digest is not None and cert_digest.strip() != "":
        return cert_digest
    if not schemes.any:
        return SignatureSchemes.UNSIGNED
    return f"证书读取失败（方案 {schemes.label()}）"


def digest_cache_key(length: int, last_modified: int, path_stub: str = "") -> str:
    # 生产实现：digest-<length>-<lastModified hex>
    hexed = format(last_modified, "x") if last_modified >= 0 else "-" + format(-last_modified, "x")
    return f"digest-{length}-{hexed}"


def _is_hex_of_length(v: str, n: int) -> bool:
    return len(v) == n and all(c in "0123456789abcdefABCDEF" for c in v)


def parse_digest_cache(text: str) -> Optional[Tuple[str, str]]:
    lines = [ln.strip() for ln in text.splitlines()]
    lines = [ln for ln in lines if ln]
    if len(lines) != 2:
        return None
    md5, sha = lines
    if not _is_hex_of_length(md5, 32) or not _is_hex_of_length(sha, 64):
        return None
    return md5.lower(), sha.lower()


@dataclass(frozen=True)
class PermissionRow:
    full: str
    short: str
    system: bool


def permission_rows(permissions: Sequence[str], system_prefix: str = "android.permission.") -> List[PermissionRow]:
    seen = []
    for p in permissions:
        t = p.strip()
        if not t or t in seen:
            continue
        seen.append(t)
    rows = [PermissionRow(full=t, short=t.rsplit(".", 1)[-1], system=t.startswith(system_prefix)) for t in seen]
    rows.sort(key=lambda r: (not r.system, r.full.lower()))
    return rows


# ---------------------------------------------------------------------------
# 播放数据源零读守卫（MediaReadGuard.kt）
# ---------------------------------------------------------------------------
ZeroReadLimit = 3


def zero_read_streak(streak: int, read_result: int) -> int:
    return streak + 1 if read_result == 0 else 0


def should_fail_on_zero_read(streak: int) -> bool:
    return streak >= ZeroReadLimit


def no_progress_message(read_bytes: int) -> str:
    return f"读取无进展（已读 {read_bytes} 字节）"


class NoProgressIOException(IOError):
    pass


def no_progress_exception(read_bytes: int) -> NoProgressIOException:
    return NoProgressIOException(no_progress_message(read_bytes))


# ---------------------------------------------------------------------------
# EPUB 条目（EpubEntry.kt）
# ---------------------------------------------------------------------------
EPUB_MAX_ENTRY_BYTES = 8 * 1024 * 1024
EPUB_MAX_IMAGE_BYTES = 24 * 1024 * 1024

_MIME = {
    "xhtml": "text/html", "html": "text/html", "htm": "text/html",
    "css": "text/css",
    "xml": "application/xml", "ncx": "application/xml", "opf": "application/xml",
    "svg": "image/svg+xml",
    "png": "image/png", "jpg": "image/jpeg", "jpeg": "image/jpeg",
    "gif": "image/gif", "webp": "image/webp", "bmp": "image/bmp",
    "ttf": "font/ttf", "otf": "font/otf", "woff": "font/woff", "woff2": "font/woff2",
}


def mime_of_entry(path: str) -> str:
    ext = path.rsplit(".", 1)[-1].lower() if "." in path else ""
    return _MIME.get(ext, "application/octet-stream")


def entry_read_limit(path: str, default_max: int = EPUB_MAX_ENTRY_BYTES,
                     image_max: int = EPUB_MAX_IMAGE_BYTES, legacy: bool = False) -> int:
    if legacy:
        return default_max
    return image_max if mime_of_entry(path).startswith("image/") else default_max


def entry_too_large(path: str, size_hint: int, default_max: int = EPUB_MAX_ENTRY_BYTES,
                    image_max: int = EPUB_MAX_IMAGE_BYTES, legacy: bool = False) -> bool:
    return size_hint >= 0 and size_hint > entry_read_limit(path, default_max, image_max, legacy=legacy)


class EntryRead:
    class Read:
        def __init__(self, data: bytes):
            self.bytes = data

    class Missing:
        pass

    class TooLarge:
        pass


def read_archive_entry_state(size: int, path: str, is_dir: bool = False, legacy: bool = False):
    """镜像 readArchiveEntry 的三态（不碰 VFS）。"""
    if is_dir:
        return EntryRead.Missing
    if legacy:
        # 旧实现：超限与不存在都返回 null → 一律 404
        return EntryRead.Missing if entry_too_large(path, size, legacy=True) else EntryRead.Read(b"\0")
    if entry_too_large(path, size):
        return EntryRead.TooLarge
    return EntryRead.Read(b"\0")
