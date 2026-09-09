"""Shared host paths and checked subprocess/file operations; no task scheduling."""
from __future__ import annotations

from contextlib import contextmanager
import hashlib
import os
from pathlib import Path
import platform
import shutil
import subprocess
import sys
import tarfile
import urllib.request
import zipfile

ROOT = Path(__file__).resolve().parents[1]
WINDOWS = os.name == "nt"
HOST = "windows-x64" if WINDOWS else "linux-x64"
SUFFIX = ".exe" if WINDOWS else ""
JOBS = min(12, os.cpu_count() or 1)


def supported_host():
    if platform.machine().lower() not in ("amd64", "x86_64") or sys.platform not in ("win32", "linux"):
        raise RuntimeError("Build tools currently support Windows/Linux x64")


def digest(data):
    return hashlib.sha256(data).hexdigest()


def file_hash(path):
    return digest(Path(path).read_bytes())


def fingerprint(paths, *values):
    return digest("\n".join([*map(str, values), *(
        f"{Path(p).resolve()}:{file_hash(p)}" for p in sorted(paths, key=str)
    )]).encode())


def run(args, *, log=None, capture=False, env=None, cwd=ROOT):
    args = [str(arg) for arg in args]
    executable = shutil.which(args[0])
    if executable:
        args[0] = executable
    result = subprocess.run(args, cwd=cwd, env=env, text=True, encoding="utf-8", errors="replace",
                            stdout=subprocess.PIPE if log or capture else None,
                            stderr=subprocess.STDOUT if log or capture else None)
    if log:
        Path(log).parent.mkdir(parents=True, exist_ok=True)
        Path(log).write_text(result.stdout, encoding="utf-8")
    if result.returncode:
        tail = "\n".join((result.stdout or "").splitlines()[-60:])
        raise RuntimeError(f"Command failed ({result.returncode}): {args}\n{tail}")
    return result.stdout or ""


def download(url, target, sha256):
    target = Path(target)
    target.parent.mkdir(parents=True, exist_ok=True)
    if not target.exists():
        temporary = target.with_suffix(".download")
        urllib.request.urlretrieve(url, temporary)
        if file_hash(temporary).lower() != sha256.lower():
            raise RuntimeError(f"Checksum mismatch: {url}")
        temporary.replace(target)
    if file_hash(target).lower() != sha256.lower():
        raise RuntimeError(f"Checksum mismatch: {target}")


def extract(archive, destination):
    destination = Path(destination)
    destination.mkdir(parents=True, exist_ok=True)
    if zipfile.is_zipfile(archive):
        with zipfile.ZipFile(archive) as bundle:
            bundle.extractall(destination)
    else:
        with tarfile.open(archive) as bundle:
            members = [m for m in bundle.getmembers()
                       if "/test_regress/" not in m.name and "/android-project-ant/" not in m.name]
            bundle.extractall(destination, members=members, filter="data")


@contextmanager
def exclusive_lock(path):
    """OS releases this lock on crashes; fail clearly on concurrent writers."""
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("a+b") as stream:
        if stream.tell() == 0:
            stream.write(b"\0")
            stream.flush()
        stream.seek(0)
        if WINDOWS:
            import msvcrt
            msvcrt.locking(stream.fileno(), msvcrt.LK_NBLCK, 1)
        else:
            import fcntl
            fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
        try:
            yield
        finally:
            stream.seek(0)
            if WINDOWS:
                msvcrt.locking(stream.fileno(), msvcrt.LK_UNLCK, 1)
            else:
                fcntl.flock(stream, fcntl.LOCK_UN)


def main(function):
    try:
        supported_host()
        function()
    except (RuntimeError, OSError, ValueError) as exc:
        sys.exit(str(exc))
