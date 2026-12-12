import hashlib
import os
import re
import stat
from pathlib import Path

from send2trash import send2trash
from app.services.agent.guardrails import _is_sensitive_root, _SENSITIVE_DIR_NAMES


def valid_part(name):
    if not name or name.startswith(".") or name.rstrip(" .") != name:
        return False
    if name.lower() in _SENSITIVE_DIR_NAMES or name.lower().endswith(
        (
            ".pem",
            ".key",
            ".p12",
            ".pfx",
            ".jks",
            ".kdbx",
            ".keystore",
            ".lnk",
            ".url",
            ".exe",
            ".bat",
            ".cmd",
            ".ps1",
            ".vbs",
        )
    ):
        return False
    if re.search(r'[<>:"/\\|?*\x00-\x1f]', name):
        return False
    return not getattr(os.path, "isreserved", lambda _: False)(name)


def is_link(p):
    return p.is_symlink() or bool(
        getattr(p.lstat(), "st_file_attributes", 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT
    )


def digest(file):
    with file.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def version(p):
    s = p.stat()
    return [s.st_size, s.st_mtime_ns, s.st_ino]


class Files:
    def __init__(self, roots):
        self.roots = {k: Path(v) for k, v in roots.items()}

    def resolve(self, virtual, *, new=False, folder=False):
        parts = str(virtual).split("/")
        if parts[0] not in self.roots or not all(map(valid_part, parts)):
            raise PermissionError("路径不在授权目录内")
        base = self.roots[parts[0]]
        if _is_sensitive_root(base) or base.resolve(strict=True) != base or is_link(base):
            raise PermissionError("目录已替换，请在电脑重新授权")
        p = base
        for part in parts[1:]:
            p = p / part
            if (p.exists() or p.is_symlink()) and is_link(p):
                raise PermissionError("不允许使用链接或重解析点")
        if not p.resolve().is_relative_to(base):
            raise PermissionError("超出授权目录")
        if folder:
            if not p.is_dir():
                raise FileNotFoundError("目录不存在")
        elif not (p.is_file() or (new and not p.exists() and p.parent.is_dir())):
            raise FileNotFoundError("文件不存在")
        elif p.exists() and p.stat().st_nlink > 1:
            raise PermissionError("不支持硬链接")
        return p

    def listing(self, query="", folder=""):
        out = []
        for key in [folder] if folder else self.roots:
            base = self.resolve(key, folder=True)
            for d, dirs, names in os.walk(base):
                dirs[:] = [x for x in dirs if valid_part(x) and not is_link(Path(d) / x)]
                for name in names:
                    if not valid_part(name) or query.casefold() not in name.casefold():
                        continue
                    v = key + "/" + (Path(d) / name).relative_to(base).as_posix()
                    try:
                        s = self.resolve(v).stat()
                        out.append(dict(path=v, size=s.st_size, modified=int(s.st_mtime)))
                    except (ValueError, OSError):
                        continue
                    if len(out) >= 4000:
                        break
                if len(out) >= 4000:
                    break
        return sorted(out, key=lambda item: -item["modified"])[:100]

    def plan(self, op, args):
        if op == "organize_folder":
            root = args["folder"]
            base = self.resolve(root, folder=True)
            pairs = []
            for p in base.iterdir():
                if p.is_file() and not is_link(p) and valid_part(p.name):
                    ext = p.suffix[1:].lower()
                    kind = {
                        "pdf": "文档",
                        "docx": "文档",
                        "md": "文档",
                        "txt": "文档",
                        "png": "图片",
                        "jpg": "图片",
                        "jpeg": "图片",
                        "xlsx": "表格",
                        "csv": "表格",
                    }.get(ext, "其他")
                    pairs.append((root + "/" + p.name, root + "/" + kind + "/" + p.name))
        elif op == "trash_files":
            pairs = [(x, None) for x in args["paths"]]
        else:
            pairs = [(args["source"], args["destination"])]
        if not 1 <= len(pairs) <= 100 or len({p[0] for p in pairs}) != len(pairs):
            raise ValueError("请选择 1–100 个不同文件")
        moves = []
        for src, dst in pairs:
            a = self.resolve(src)
            existing = None
            if dst is not None:
                if op == "organize_folder" and not (a.parent / dst.split("/")[-2]).exists():
                    pass
                else:
                    b = self.resolve(dst, new=True)
                    if a == b:
                        raise ValueError("源和目标相同")
                    if b.exists():
                        existing = version(b)
            moves.append((src, dst, version(a), existing))
        return moves

    def apply(self, op, args, plan):
        if plan != self.plan(op, args):
            raise ValueError("文件有变化，请重新预览")
        for src, dst, _, old in plan:
            a = self.resolve(src)
            if dst is None:
                send2trash(str(a))
                continue
            if op == "organize_folder":
                (a.parent / dst.split("/")[-2]).mkdir(exist_ok=True)
            b = self.resolve(dst, new=True)
            if old:
                if version(b) != old:
                    raise ValueError("目标文件已变化")
                a.replace(b)
            else:
                if b.exists():
                    raise ValueError("目标已占用")
                a.rename(b)
        return dict(status="completed", count=len(plan))


def pages(p):
    if p.stat().st_size > 64 << 20:
        raise ValueError("请先拆分超过 64 MB 的文档")
    ext = p.suffix.lower()
    if ext == ".pdf":
        from pypdf import PdfReader

        for i, page in enumerate(PdfReader(p).pages, 1):
            yield f"第{i}页", page.extract_text() or ""
    elif ext == ".docx":
        from docx import Document

        for i, part in enumerate(Document(p).paragraphs, 1):
            yield f"第{i}段", part.text
    elif ext in (".txt", ".md", ".markdown", ".csv", ".json"):
        for i, line in enumerate(p.read_text(encoding="utf-8-sig").splitlines(), 1):
            yield f"第{i}行", line
    else:
        raise ValueError("支持 PDF、DOCX、Markdown、TXT、CSV 和 JSON")


def excerpts(p, question, limit=6500):
    keys = set(re.findall(r"(?=([\u4e00-\u9fff]{2}))", question)) | set(
        re.findall("[a-z0-9]{2,}", question.lower())
    )
    keys.update({"limitation", "limitations", "weakness"} if "局限" in question else set())
    scored = []
    for label, text in pages(p):
        for i in range(0, len(text), 1000):
            piece = text[i : i + 1000].strip()
            if not piece:
                continue
            score = sum(w in piece.lower() for w in keys)
            if label in question:
                score += 100
            scored.append((score, f"[{label}] {piece}"))
            if len(scored) > 25000:
                raise ValueError("文本过长，请拆分文档")
    if not scored:
        raise ValueError("未提取到文本，扫描件请先 OCR")
    scored.sort(key=lambda row: -row[0])
    return "\n".join(x[1] for x in scored[:limit])[:limit]
