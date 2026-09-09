"""Build the in-tree NROM firmware with a source/hash-locked cc65 toolchain."""
from __future__ import annotations

import argparse
from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
import shutil
from common import run, digest, fingerprint
import sys

ROOT = Path(__file__).resolve().parents[1]
FIRMWARE = ROOT / "bootrom"
WORK = ROOT / "build" / "bootrom"
OUTPUT = ROOT / "generated" / "bootrom"
HOST = "windows-x64" if os.name == "nt" else "linux-x64"
SUFFIX = ".exe" if os.name == "nt" else ""
JOBS = min(8, os.cpu_count() or 1)


def toolchain():
    executable = shutil.which("cc65")
    if not executable:
        raise RuntimeError("cc65 is missing; run mise install --locked")
    source = Path(executable).resolve().parents[1]
    tools = {name: source / "bin" / (name + SUFFIX) for name in ("cc65", "ca65", "ld65", "ar65")}
    return source, tools, WORK / HOST / "boot-runtime.lib"


def prepare():
    source, tools, runtime = toolchain()
    host = WORK / HOST
    host.mkdir(parents=True, exist_ok=True)
    stamp = host / "runtime.sha256"
    sources = sorted((source / "libsrc/runtime").glob("*.s"))
    sources += [source / "libsrc/common" / f"{name}.s" for name in ("copydata", "zerobss")]
    sources += sorted((source / "asminc").glob("*.inc"))
    identity = fingerprint([*sources, *tools.values(), Path(__file__)])
    if stamp.exists() and stamp.read_text() == identity and runtime.exists():
        return
    # Use upstream 6502 arithmetic/ABI helpers, not the default NES startup,
    # heap, conio, or its assumed $6000-$7FFF cartridge RAM.
    sources = sorted((source / "libsrc/runtime").glob("*.s"))
    sources += [source / "libsrc/common" / f"{name}.s" for name in ("copydata", "zerobss")]
    objects = host / "runtime"
    objects.mkdir(parents=True, exist_ok=True)

    def assemble(path):
        obj = objects / f"{path.stem}.o"
        run([tools["ca65"], "--cpu", "6502", "-t", "none", "-I", source / "asminc",
             "-o", obj, path])
        return obj

    with ThreadPoolExecutor(max_workers=JOBS) as executor:
        members = list(executor.map(assemble, sources))
    runtime.unlink(missing_ok=True)
    for offset in range(0, len(members), 32):
        run([tools["ar65"], "a", runtime, *members[offset:offset + 32]])
    stamp.write_text(identity)



def build():
    source, tools, runtime = toolchain()
    OUTPUT.mkdir(parents=True, exist_ok=True)
    objects = WORK / HOST / "firmware"
    objects.mkdir(parents=True, exist_ok=True)
    font = json.loads((FIRMWARE / "assets/font.json").read_text())
    chr_data = bytearray(8192)
    for char, rows in font.items():
        values = bytes.fromhex(rows)
        if len(char) != 1 or ord(char) >= 128 or len(values) != 7 or any(v > 31 for v in values):
            raise RuntimeError(f"Invalid glyph: {char!r}")
        chr_data[ord(char) * 16:ord(char) * 16 + 7] = bytes(v << 2 for v in values)
    (objects / "font.chr").write_bytes(chr_data)
    modules = []
    for path in sorted((FIRMWARE / "src").glob("*.c")):
        assembly = objects / f"{path.stem}.s"
        run([tools["cc65"], "--cpu", "6502", "-t", "none", "-O", "--standard", "c99",
             "-I", source / "include", "-o", assembly, path])
        modules.append(assembly)
    modules += sorted((FIRMWARE / "src").glob("*.s"))
    linked = []
    for module in modules:
        obj = objects / f"{module.stem}.o"
        run([tools["ca65"], "--cpu", "6502", "-t", "none", "-I", source / "asminc",
             "--bin-include-dir", objects, "-g", "-o", obj, module])
        linked.append(obj)
    run([tools["ld65"], "-C", FIRMWARE / "nrom128.cfg", "-o", OUTPUT / "boot.nes",
         "-m", OUTPUT / "boot.map", "-Ln", OUTPUT / "boot.lbl", "--dbgfile", OUTPUT / "boot.dbg",
         *linked, runtime])
    image = (OUTPUT / "boot.nes").read_bytes()
    expected_header = b"NES\x1a\x01\x01" + bytes(10)
    if len(image) != 16 + 16384 + 8192 or image[:16] != expected_header:
        raise RuntimeError("Boot ROM violates the NROM-128 image contract")
    prg = image[16:16 + 16384]
    for offset in (0x3ffa, 0x3ffc, 0x3ffe):
        vector = int.from_bytes(prg[offset:offset + 2], "little")
        if not 0xc000 <= vector < 0xfffa:
            raise RuntimeError(f"Invalid vector: {vector:04x}")
    for name, data in (("prg", prg), ("chr", image[16 + 16384:])):
        (OUTPUT / f"boot.{name}.bin").write_bytes(data)
        (OUTPUT / f"boot.{name}.hex").write_text("".join(f"{b:02x}\n" for b in data), encoding="ascii")
    print(f"Built {OUTPUT / 'boot.nes'}: 16 KiB PRG + 8 KiB CHR; SHA256 {digest(image)}", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("prepare", "build", "test"), nargs="?", default="build")
    args = parser.parse_args()
    if args.action == "prepare":
        prepare()
    elif args.action == "build":
        build()
    else:
        run([sys.executable, FIRMWARE / "tests/smoke.py"])


if __name__ == "__main__":
    from common import main as checked_main
    checked_main(main)
