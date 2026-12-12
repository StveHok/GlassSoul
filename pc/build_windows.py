"""Build both Windows x64 artifacts from a fresh requirements-windows-lock.txt venv."""
import hashlib
import importlib.metadata as metadata
import os
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import tomllib
import zipfile

from app.link.desktop_ui import icon

ROOT = Path(__file__).resolve().parent
BUILD = ROOT / "build"
OUT = ROOT / "dist"
NAME = "GlassSoul-PC"
BUNDLE = BUILD / "bundle" / NAME
VERSION = tomllib.loads((ROOT / "pyproject.toml").read_text("utf-8"))["project"]["version"]


def assets():
    icon("brand", size=256).save(BUILD / "mirror.ico", sizes=[(n, n) for n in (16, 24, 32, 48, 64, 128, 256)])
    parts = tuple(map(int, VERSION.split("."))) + (0,)
    (BUILD / "version.txt").write_text(f"""
VSVersionInfo(ffi=FixedFileInfo(filevers={parts}, prodvers={parts}, mask=63,
flags=0, OS=0x40004, fileType=1, subtype=0, date=(0,0)), kids=[
StringFileInfo([StringTable('080404B0', [
StringStruct('FileDescription', '镜灵 PC · 我的电脑'),
StringStruct('OriginalFilename', '{NAME}.exe'),
StringStruct('ProductName', 'GlassSoul 镜灵'),
StringStruct('FileVersion', '{VERSION}'),
StringStruct('ProductVersion', '{VERSION}')])]),
VarFileInfo([VarStruct('Translation', [2052,1200])])])
""", "utf-8")


def notices():
    folder = BUNDLE / "licenses"
    folder.mkdir(exist_ok=True)
    shutil.copyfile(Path(sys.base_prefix) / "LICENSE.txt", folder / "Python.txt")
    packages = []
    for line in (ROOT / "requirements-windows-lock.txt").read_text().splitlines():
        name, version = line.split("==")
        dist = metadata.distribution(name)
        if dist.version != version:
            raise ValueError(f"Expected {line}, found {dist.version}")
        packages.append(line)
        for entry in dist.files or ():
            if ".." in entry.parts or not entry.name.lower().startswith(("copying", "license", "notice", "authors")):
                continue
            dest = folder / name / Path(*entry.parts)
            dest.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(dist.locate_file(entry), dest)
    (folder / "dependencies.txt").write_text("\n".join(packages) + "\n", encoding="utf-8")


def main():
    if sys.platform != "win32" or struct.calcsize("P") != 8 or sys.version_info[:2] != (3, 13):
        raise RuntimeError("Use Windows x64 and Python 3.13 x64 with Tcl/Tk")
    os.chdir(ROOT)
    BUILD.mkdir(exist_ok=True)
    OUT.mkdir(exist_ok=True)
    nsis = Path(os.environ.get("MAKENSIS", BUILD / "nsis-3.13" / "Bin" / "makensis.exe"))
    if not nsis.is_file():
        raise FileNotFoundError(nsis)
    assets()
    subprocess.run([
        sys.executable, "-m", "PyInstaller", "--noconfirm", "--clean", "--onedir",
        "--windowed", "--noupx", "--name", NAME, "--icon", str(BUILD / "mirror.ico"),
        "--version-file", str(BUILD / "version.txt"), "--specpath", str(BUILD),
        "--workpath", str(BUILD / "pyinstaller"), "--distpath", str(BUILD / "bundle"),
        "--collect-binaries", "iroh", "--collect-data", "docx",
        "--hidden-import", "pystray._win32", "--hidden-import", "PIL.WebPImagePlugin",
        "--add-data", str(ROOT / "app/link/companion.webp") + ":app/link",
        str(ROOT / "mirror.pyw"),
    ], check=True)
    notices()
    shutil.copyfile(ROOT / "packaging/使用说明.txt", BUNDLE / "使用说明.txt")
    subprocess.run([str(BUNDLE / f"{NAME}.exe"), "--self-test"], check=True, timeout=45)

    # Remove only files we distribute, including when the installation is upgraded.
    entries = sorted(BUNDLE.rglob("*"))
    files = [p for p in entries if p.is_file()]
    uninstall = []
    portable = OUT / f"{NAME}-Portable-x64.zip"
    with zipfile.ZipFile(portable, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=7) as archive:
        for path in files:
            rel = path.relative_to(BUNDLE)
            if path.name.lower() in {".env", "desktop.json", "devices.json", "jobs.json"} or path.suffix.lower() in {".key", ".db", ".p12", ".log"}:
                raise ValueError(f"Unexpected local data: {rel}")
            archive.write(path, Path(NAME) / rel)
            uninstall.append(f'Delete "$INSTDIR\\{rel}"')
    uninstall.extend(f'RMDir "$INSTDIR\\{p.relative_to(BUNDLE)}"' for p in reversed(entries) if p.is_dir())
    (BUILD / "files.nsh").write_text("\n".join(uninstall) + "\n", encoding="utf-8-sig")
    subprocess.run([str(nsis), "/V2", "/INPUTCHARSET", "UTF8", f"/DVERSION={VERSION}", "packaging/setup.nsi"], check=True)
    installer = OUT / f"{NAME}-Setup-x64.exe"
    checks = []
    for file in (portable, installer):
        with file.open("rb") as stream:
            checks.append(f"{hashlib.file_digest(stream, 'sha256').hexdigest()}  {file.name}")
    (OUT / f"{NAME}-SHA256.txt").write_text("\n".join(checks) + "\n", encoding="ascii", newline="\n")
    print(*checks, sep="\n")


if __name__ == "__main__":
    main()
