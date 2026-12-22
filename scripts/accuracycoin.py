"""Run the pinned, unmodified AccuracyCoin cartridge through the native RTL ABI."""
from __future__ import annotations

import argparse
from collections import Counter
import ctypes as c
import json
import os
from pathlib import Path
import re
import struct
import subprocess
import time
import zlib

from common import ROOT, HOST, download, file_hash

REVISION = "673ef550db296136d52229961e7d39366116882a"
ASSETS = {
    "AccuracyCoin.nes": "4fe8c2bc9abc6f4d418da47b73f62cba89fcacd950fae763097a1681d650e839",
    "AccuracyCoin.asm": "497028b52945d6c3a64a37171bb5155dbd357d20dbb00709cad565b1c7264795",
    "README.md": "3d61ac1904c7e410164b1ec8cfac11aa5e43a9a41bb7b1292304bc4f1be5f931",
    "LICENSE": "8efbc5e47dc6274caf8ef22a176e558140883416221cd5026c3da97ee150e4d7",
}
CACHE = ROOT / "build/accuracycoin"
BIN = ROOT / "build/native" / HOST / "app/bin"
MODEL = None


class Event(c.Structure):
    _fields_ = [("cycle", c.c_uint64), ("address", c.c_uint16),
                ("data", c.c_uint8), ("reserved", c.c_uint8 * 5)]


class Batch(c.Structure):
    _fields_ = [("cycles", c.c_uint64), ("state", c.c_uint64),
                *[(n, c.c_uint32) for n in ("dots", "frames", "nmis", "samples_count", "events_count")],
                ("pc", c.c_uint16), ("complete", c.c_uint8), ("jammed", c.c_uint8),
                ("samples", c.c_uint32 * 64), ("events", Event * 2048)]


class Snapshot(c.Structure):
    _fields_ = [("cycles", c.c_uint64), ("state", c.c_uint64), ("ppu", c.c_uint64),
                ("frames", c.c_uint32), ("nmis", c.c_uint32), ("pc", c.c_uint16),
                ("jammed", c.c_uint8), ("vertical", c.c_uint8), ("vram", c.c_uint8 * 16384)]


def checked(code):
    if code != 0:
        raise RuntimeError(f"Native model returned {code}")


class PowerOn(c.Structure):
    _fields_ = [(name, c.c_uint8) for name in (
        "nes", "put_first", "dmc_reload", "dot_offset", "late_strobe", "ane_mask", "lxa_mask", "ppu_flags"
    )] + [("ram", c.c_uint8 * 2048), ("oam", c.c_uint8 * 256), ("palette", c.c_uint8 * 32)]

    def __init__(self, **options):
        super().__init__(**{"ane_mask": 0xee, "lxa_mask": 0xee, **options})


class Console:
    def __init__(self, image, library=None, power=None):
        if len(image) < 16 or image[:4] != b"NES\x1a" or image[4] not in (1, 2) or image[5] != 1:
            raise ValueError("Expected an NROM image with 16/32 KiB PRG and 8 KiB CHR")
        prg_size = image[4] * 16384
        if len(image) != 16 + prg_size + 8192:
            raise ValueError("Unexpected NROM image length")
        self.directory = os.add_dll_directory(str(BIN)) if os.name == "nt" else None
        self.library = library or MODEL or BIN / ("famisoc_model.dll" if os.name == "nt" else "libfamisoc_model.so")
        self.dll = c.CDLL(str(self.library))
        self.dll.fami_abi.restype = c.c_uint32
        if self.dll.fami_abi() != 1:
            raise RuntimeError("Unsupported native model ABI")
        self.dll.fami_create.restype = c.c_void_p
        self.dll.fami_destroy.argtypes = [c.c_void_p]
        self.dll.fami_reset.argtypes = [c.c_void_p]
        self.dll.fami_load.argtypes = [c.c_void_p, c.c_void_p, c.c_uint32, c.c_void_p, c.c_uint32]
        self.dll.fami_set_buttons.argtypes = [c.c_void_p, c.c_uint8, c.c_uint8]
        self.dll.fami_run.argtypes = [c.c_void_p, c.c_uint32, c.c_void_p, c.POINTER(Batch)]
        self.dll.fami_snapshot.argtypes = [c.c_void_p, c.POINTER(Snapshot)]
        if hasattr(self.dll, "fami_cpu_ram"):
            self.dll.fami_cpu_ram.argtypes = [c.c_void_p, c.c_void_p, c.c_uint32]
        if power is not None:
            self.dll.fami_set_power.argtypes = [c.c_void_p, c.POINTER(PowerOn)]
        self.model = self.dll.fami_create()
        if not self.model:
            raise RuntimeError("Cannot create native model")
        self.batch = Batch()
        self.pixels = (c.c_uint16 * 61440)()
        self.snapshot = Snapshot()
        prg = (c.c_uint8 * prg_size).from_buffer_copy(image, 16)
        chr_data = (c.c_uint8 * 8192).from_buffer_copy(image, 16 + prg_size)
        status = self.dll.fami_set_power(self.model, c.byref(power)) if power is not None else 0
        if not status:
            status = self.dll.fami_load(self.model, prg, prg_size, chr_data, image[6] & 1)
        if status:
            self.close()
            checked(status)

    def close(self):
        self.dll.fami_destroy(self.model)
        if self.directory:
            self.directory.close()

    def frames(self, count):
        target = self.batch.frames + count
        for _ in range(count * 24 + 32):
            checked(self.dll.fami_run(self.model, 4096, self.pixels, c.byref(self.batch)))
            if self.batch.jammed:
                return False
            if self.batch.frames >= target:
                return True
        raise RuntimeError("PPU stopped advancing")

    def press(self, mask):
        checked(self.dll.fami_set_buttons(self.model, mask, 0))
        ok = self.frames(3)
        checked(self.dll.fami_set_buttons(self.model, 0, 0))
        return ok and self.frames(3)

    def screen(self):
        checked(self.dll.fami_snapshot(self.model, c.byref(self.snapshot)))
        alphabet = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ .!?:,      +-*/=$"
        return ["".join(alphabet[v & 127] if (v & 127) < len(alphabet) else "?"
                        for v in self.snapshot.vram[0x2000 + y*32:0x2020 + y*32])
                for y in range(30)]

    def ram(self):
        data = (c.c_uint8 * 2048)()
        checked(self.dll.fami_cpu_ram(self.model, data, len(data)))
        return bytes(data)


def fetch():
    for name, sha in ASSETS.items():
        download(f"https://raw.githubusercontent.com/100thCoin/AccuracyCoin/{REVISION}/{name}", CACHE / name, sha)


def catalog(source):
    section = source.split("TestPages:", 2)[-1].split("AutomaticallyRunEveryTestInROM:")[0]
    pages = []
    for line in section.splitlines():
        title = re.match(r'\s*\.byte "([^"]+)", \$FF', line)
        test = re.match(r'\s*table "([^"]+)",\s*\$FF,\s*(\w+),\s*(\w+)', line)
        if title:
            pages.append({"page": len(pages) + 1, "name": title[1], "tests": []})
        if test:
            pages[-1]["tests"].append({"name": test[1], "symbol": test[2], "routine": test[3]})
    if len(pages) != 22 or sum(len(p["tests"]) for p in pages) != 149:
        raise ValueError("Unexpected pinned AccuracyCoin test catalog")
    return pages


def read_results(page, rows):
    results = []
    for i, test in enumerate(page["tests"]):
        row = rows[7 + i * 2]
        label = row[1:5]
        status = {"TEST": "NOT_RUN", "....": "RUNNING"}.get(label, label)
        if status not in ("PASS", "FAIL", "SKIP", "DRAW", "NOT_RUN", "RUNNING"):
            status = "UNREADABLE"
        # Punctuation is immaterial for identity, but never accept a different test's result.
        letters = lambda s: re.sub(r"[^A-Z0-9]", "", s.upper())
        if letters(row[8:]) != letters(test["name"]):
            status = "UNREADABLE"
        results.append({**test, "status": status,
                        "code": row[6].strip() if status == "FAIL" else "",
                        "screen_row": row.rstrip()})
    return results


def save_png(path, pixels):
    # Same NTSC display palette as native/src/core.zig; capture actual model pixels.
    palette = [int(v, 16) for v in (
        "666666 002a88 1412a7 3b00a4 5c007e 6e0040 6c0600 561d00 "
        "333500 0b4800 005200 004f08 00404d 000000 000000 000000 "
        "adadad 155fd9 4240ff 7527fe a01acc b71e7b b53120 994e00 "
        "6b6d00 388700 0c9300 008f32 007c8d 000000 000000 000000 "
        "fffeff 64b0ff 9290ff c676ff f36aff fe6ecc fe8170 ea9e22 "
        "bcbe00 88d800 5ce430 45e082 48cdde 4f4f4f 000000 000000 "
        "fffeff c0dfff d3d2ff e8c8ff fbc2ff fec4ea feccc5 f7d8a5 "
        "e4e594 cfef96 bdf4ab b3f3cc b5ebf2 b8b8b8 000000 000000").split()]
    rgb = bytearray()
    for y in range(240):
        rgb.append(0)
        for pixel in pixels[y*256:(y+1)*256]:
            color = palette[pixel & 63]
            channels = [color >> 16, (color >> 8) & 255, color & 255]
            for bit in range(3):
                if pixel & (64 << bit):
                    for other in range(3):
                        if bit != other:
                            channels[other] = channels[other] * 3 // 4
            rgb.extend(channels)
    def chunk(kind, data):
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))
    path.write_bytes(b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", 256, 240, 8, 2, 0, 0, 0)) +
                     chunk(b"IDAT", zlib.compress(rgb)) + chunk(b"IEND", b""))


def run_page(page, image, output, frame_limit, selected_test=None, nes=False):
    console = Console(image, power=PowerOn(nes=1) if nes else None)  # Fresh power-on per page; no ROM patches or RAM writes.
    started = time.monotonic()
    try:
        console.frames(60)
        number = page["page"]
        # Navigate via the shorter direction, starting at the page header.
        direction, steps = (0x80, number - 1) if number <= 12 else (0x40, 23 - number)
        for _ in range(steps):
            if not console.press(direction):
                raise RuntimeError("CPU jammed while navigating menu")
        rows = console.screen()
        if not re.search(rf"PAGE\s+{number}\s*/\s*22", rows[5]):
            raise RuntimeError(f"Menu navigation failed: {rows[5]!r}")
        if any(r["status"] == "UNREADABLE" for r in read_results(page, rows)):
            raise RuntimeError(f"Unexpected menu layout on page {number}")
        first_frame = console.batch.frames
        if selected_test:
            selected_index = next(i for i, t in enumerate(page["tests"]) if t["routine"] == selected_test)
            for _ in range(selected_index + 1):
                console.press(0x20)
            first_frame = console.batch.frames
        if number != 16:  # The five DRAW entries have no pass/fail verdict.
            console.press(1)
        previous = None
        reason = "frame_limit"
        while True:
            rows = console.screen()
            results = read_results(page, rows)
            if selected_test:
                results = [r for r in results if r["routine"] == selected_test]
            state = [(r["status"], r["code"]) for r in results]
            if all(s in ("PASS", "FAIL", "SKIP", "DRAW") for s, _ in state) and state == previous:
                reason = "completed" if number != 16 else "informational_not_run"
                break
            if console.batch.jammed:
                reason = "cpu_jam"
                break
            if console.batch.frames - first_frame >= frame_limit:
                break
            previous = state
            console.frames(min(15, frame_limit - (console.batch.frames - first_frame)))
        for result in results:
            if result["status"] == "RUNNING":
                result["status"] = "JAM" if reason == "cpu_jam" else "TIMEOUT"
        prefix = output / f"page-{number:02d}"
        prefix.with_suffix(".txt").write_text("\n".join(rows) + "\n", encoding="utf-8")
        prefix.with_suffix(".vram.bin").write_bytes(bytes(console.snapshot.vram))
        if hasattr(console.dll, "fami_cpu_ram"):
            prefix.with_suffix(".ram.bin").write_bytes(console.ram())
        save_png(prefix.with_suffix(".png"), console.pixels)
        return {"page": number, "name": page["name"], "stop_reason": reason, "tests": results,
                "frames": console.batch.frames, "test_frames": console.batch.frames - first_frame,
                "cpu_cycles": console.batch.cycles, "pc": f"{console.batch.pc:04X}",
                "opcode": f"{console.batch.state >> 40:02X}",
                "wall_seconds": round(time.monotonic() - started, 3),
                "screenshot": prefix.with_suffix(".png").name}
    finally:
        console.close()


def main():
    global MODEL
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--fetch-only", action="store_true")
    parser.add_argument("--pages", type=int, nargs="+", default=list(range(1, 23)))
    parser.add_argument("--max-frames", type=int, default=1800, help="Simulation frame budget per page")
    parser.add_argument("--output", type=Path, default=ROOT / "generated/accuracycoin")
    parser.add_argument("--require-pass", action="store_true", help="Exit 1 unless every selected accuracy test passes")
    parser.add_argument("--test", help="Run one assembly routine via the menu, e.g. TEST_NMI_Timing")
    parser.add_argument("--console", choices=["famicom", "nes"], default="famicom")
    parser.add_argument("--model", type=Path, help="Use a saved native library for reproducible comparisons")
    args = parser.parse_args()
    if args.max_frames < 30 or any(p < 1 or p > 22 for p in args.pages):
        parser.error("pages must be 1..22 and --max-frames at least 30")
    fetch()
    if args.fetch_only:
        print(CACHE / "AccuracyCoin.nes")
        return
    pages = catalog((CACHE / "AccuracyCoin.asm").read_text(encoding="utf-8"))
    if args.test:
        args.pages = [p["page"] for p in pages if any(t["routine"] == args.test for t in p["tests"])]
        if not args.pages:
            parser.error("Unknown test routine")
    args.output.mkdir(parents=True, exist_ok=True)
    MODEL = args.model.resolve() if args.model else None
    library = MODEL or BIN / ("famisoc_model.dll" if os.name == "nt" else "libfamisoc_model.so")
    report = {"upstream_revision": REVISION, "rom_sha256": ASSETS["AccuracyCoin.nes"],
              "model_sha256": file_hash(library), "host": HOST, "console": args.console,
              "runner_sha256": file_hash(__file__),
              "git_head": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip(),
              "git_status": subprocess.check_output(["git", "status", "--short"], cwd=ROOT, text=True),
              "mode": "unmodified ROM; controller input; fresh model per page; VRAM verdicts",
              "selected_test": args.test,
              "max_frames_per_page": args.max_frames, "requested_pages": list(dict.fromkeys(args.pages)),
              "scan_complete": False, "counts": {}, "pages": []}
    save_report(report, args.output)
    image = (CACHE / "AccuracyCoin.nes").read_bytes()
    for number in dict.fromkeys(args.pages):
        print(f"Page {number:02d}: {pages[number-1]['name']} ...", flush=True)
        result = run_page(pages[number-1], image, args.output, args.max_frames, args.test, args.console == "nes")
        report["pages"].append(result)
        report["counts"] = dict(Counter(t["status"] for p in report["pages"] for t in p["tests"]))
        save_report(report, args.output)
        print(f"  {dict(Counter(t['status'] for t in result['tests']))}; {result['stop_reason']}; "
              f"{result['wall_seconds']}s", flush=True)
    report["scan_complete"] = True
    save_report(report, args.output)
    print(json.dumps(report["counts"]), flush=True)
    print(args.output / "report.json")
    if args.require_pass and any(k not in ("PASS", "DRAW") for k in report["counts"]):
        raise SystemExit(1)


def save_report(report, output):
    temporary = output / "report.json.tmp"
    temporary.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    temporary.replace(output / "report.json")
    write_summary(report, output)


def write_summary(report, output):
    lines = ["# AccuracyCoin native results", "",
             f"Upstream: `{REVISION}`. FamiSoC: `{report['git_head']}` (see JSON for working tree state).",
             "", f"Console: `{report.get('console', 'famicom')}`", "", f"Counts: `{json.dumps(report['counts'])}`", "",
             f"Page scan complete: `{report['scan_complete']}`. Requested pages: `{report['requested_pages']}`.", "",
             "Each page starts from a fresh model. DRAW entries are informational and not executed. "
             "TIMEOUT/JAM/NOT_RUN/UNREADABLE are not passes. This is the native simulation harness, "
             "not a physical FPGA or strict master-clock result.", ""]
    for page in report["pages"]:
        lines.extend([f"## {page['page']}. {page['name']}", "",
                      f"Stop: `{page['stop_reason']}`; PC `${page['pc']}`; {page['test_frames']} test frames.", "",
                      "| Test | Result | Error code |", "| --- | --- | --- |"])
        for test in page["tests"]:
            lines.append(f"| {test['name']} | {test['status']} | {test['code']} |")
        lines.extend(["", f"![Page {page['page']}]({page['screenshot']})", ""])
    (output / "report.md").write_text("\n".join(lines), encoding="utf-8")


if __name__ == "__main__":
    main()
