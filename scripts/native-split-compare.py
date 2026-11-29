"""Compare the native split prototype to NativeConsole, then optionally time the same Zig frontend."""
import argparse
import ctypes
import hashlib
import json
import os
from pathlib import Path
import platform
import runpy
import shutil
import statistics
import subprocess
import sys
import tempfile

from accuracycoin import Console, checked
from common import ROOT, WINDOWS, file_hash
from native import EXE, NATIVE, PREFIX


LIBRARY = "famisoc_model.dll" if WINDOWS else "libfamisoc_model.so"
DOT_HZ = 48000 * 13125 / 352 * 3
BATCH_DOTS = 4096
CHECK_DOTS = round(0.1 * DOT_HZ)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def advance(console, budget):
    b = console.batch
    checked(console.dll.fami_run(console.model, budget, console.pixels, ctypes.byref(b)))
    if not 0 <= b.dots <= budget or (not b.jammed and b.dots == 0):
        raise ValueError(f"Invalid progress {b.dots} for {budget} dots")
    return b


def snapshot(console):
    s = console.snapshot
    checked(console.dll.fami_snapshot(console.model, ctypes.byref(s)))
    return [s.cycles, s.state, s.pc, s.frames, s.nmis, s.ppu, s.jammed, s.vertical,
            digest(bytes(s.vram)), digest(console.ram())]


def batch_trace(console):
    # Uneven calls expose phase/batch-boundary errors. Most calls remain large
    # enough to exercise the worker. Pixel memory includes any partial frame.
    budgets = (1, 2, 3, 5, 67, 341, 4096, 1019, 4096, 4096)
    rows, nmi_windows = [], []
    dots = nmis = 0
    while dots < CHECK_DOTS:
        n = len(rows)
        checked(console.dll.fami_set_buttons(console.model, n & 0xff, (n >> 1) & 0xff))
        b = advance(console, min(CHECK_DOTS - dots, budgets[n % len(budgets)]))
        if b.nmis != nmis:
            nmi_windows.append((dots, dots + b.dots))
            nmis = b.nmis
        dots += b.dots
        events = [[e.cycle, e.address, e.data] for e in b.events[:b.events_count]]
        row = dict(dot=dots, pc=b.pc, cycles=b.cycles, state=b.state, frames=b.frames,
                   nmis=b.nmis, complete=b.complete, jam=b.jammed, pixels=digest(bytes(console.pixels)),
                   samples=b.samples[:b.samples_count], events=events)
        if n % 41 == 0:
            row["snapshot"] = snapshot(console)
        rows.append(row)
        if b.jammed:
            break
    return rows, nmi_windows


def exact_nmis(console, rows, windows):
    # Replay the same input schedule, resolving every observed NMI increment
    # to its exact dot while leaving long intervals between edges batched.
    windows = {end for _, end in windows}
    dots = nmis = 0
    edges = []
    for n, row in enumerate(rows):
        checked(console.dll.fami_set_buttons(console.model, n & 0xff, (n >> 1) & 0xff))
        end = row["dot"]
        while dots < end:
            b = advance(console, 1 if end in windows else end - dots)
            dots += b.dots
            if b.nmis != nmis:
                if b.dots != 1 or b.nmis != nmis + 1:
                    raise RuntimeError(f"NMI replay diverged at dot {dots}")
                edges.append(dots)
                nmis = b.nmis
            if b.jammed and dots != end:
                raise RuntimeError(f"Unexpected jam during replay at dot {dots}")
    return edges


def probe(library, rom):
    image = rom.read_bytes()
    console = Console(image, library)
    try:
        rows, windows = batch_trace(console)
        end_state = snapshot(console)
    finally:
        console.close()
    console = Console(image, library)
    try:
        edges = exact_nmis(console, rows, windows)
        # Reset at an arbitrary dot with a partial frame in the output buffer.
        checked(console.dll.fami_reset(console.model))
        advance(console, 3001)
        before = snapshot(console)
        if snapshot(console) != before:
            raise RuntimeError("Repeated inspection changed model state")
        checked(console.dll.fami_reset(console.model))
        reset_state = snapshot(console)
        after_reset = advance(console, 4061)
        resumed = [after_reset.dots, after_reset.jammed, snapshot(console), digest(bytes(console.pixels))]
        return dict(batches=rows, nmi_dots=edges, end=end_state, before_reset=before,
                    reset=reset_state, resumed=resumed)
    finally:
        console.close()


def stress_rom(jam=False, toggle_nmi=False):
    # Keep looping DMC DMA active during OAM DMA and the PPU-register loop.
    code = bytes.fromhex("78 a9 80 8d 00 20 a9 18 8d 01 20 "
                         "a9 4f 8d 10 40 a9 00 8d 12 40 a9 01 8d 13 40 a9 10 8d 15 40 "
                         "a9 02 8d 14 40")
    loop = 0xc000 + len(code)
    if toggle_nmi:
        # Raising PPUCTRL.7 inside vblank can raise another NMI in the same frame.
        code += bytes.fromhex("a9 00 8d 00 20 a9 80 8d 00 20")
    else:
        code += bytes.fromhex("ad 02 20 ad 07 20 ad 04 20 a9 01 8d 16 40 a9 00 8d 16 40 ad 16 40 85 02")
    code += bytes.fromhex("ee 03 00") + bytes([0x4c, loop & 0xff, loop >> 8])
    prg = bytearray([0xea]) * 16384
    prg[:len(code)] = code
    if jam:
        prg[len(code) - 3] = 0x02
    prg[0x100:0x104] = bytes.fromhex("e6 04 40 40")
    prg[-6:] = bytes.fromhex("00 c1 00 c0 03 c1")
    return b"NES\x1a\x01\x01" + bytes(10) + prg + bytes(8192)


def stage(directory, executable, library, workers):
    directory.mkdir()
    shutil.copy2(executable, directory / EXE.name)
    shutil.copy2(library, directory / LIBRARY)
    env = dict(os.environ, FAMISOC_SPLIT_WORKERS=str(workers))
    if WINDOWS:
        shutil.copy2(executable.parent / "SDL3.dll", directory / "SDL3.dll")
    else:
        env["LD_LIBRARY_PATH"] = os.pathsep.join([str(directory), str(PREFIX / "lib"),
                                                  env.get("LD_LIBRARY_PATH", "")])
    return directory, env


def invoke(args, env):
    p = subprocess.run(args, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                       text=True, errors="replace")
    if p.returncode:
        raise RuntimeError(f"{args[0]} exited with {p.returncode}\n{p.stdout[-4000:]}")
    return p.stdout


def capture(backend, rom, jam=False):
    directory, env = backend
    output = invoke([sys.executable, __file__, "_probe", directory / LIBRARY, rom], env)
    result = json.loads(output)
    if jam:
        if not result["batches"][-1]["jam"]:
            raise ValueError("Expected the KIL fixture to jam")
    else:
        with tempfile.TemporaryDirectory(dir=directory) as target:
            prefix = Path(target) / "capture"
            invoke([directory / EXE.name, "--headless", "--rom", rom, "--seconds", "0.1",
                    "--capture", prefix], env)
            files = {f.name: file_hash(f) for f in prefix.parent.iterdir()}
            if not {"capture.ppu", "capture.pcm", "capture.state", "capture.apu.csv"} <= files.keys():
                raise ValueError("Incomplete frontend capture")
            result["capture"] = files
    return result


def check(rom, name, expected, actual):
    for key, value in expected.items():
        if value != actual[key]:
            if key == "batches":
                for i, (old, new) in enumerate(zip(value, actual[key])):
                    if old != new:
                        fields = [k for k in old if old[k] != new[k]]
                        raise RuntimeError(f"{rom.name} {name} batch {i}, dot {old['dot']}: {fields}")
            raise RuntimeError(f"{rom.name} {name}: mismatch in {key}")


def benchmark(backends, roms, args):
    for rom in roms:
        speeds = {name: [] for name, _ in backends}
        counts = None
        for repeat in range(args.repeat):
            # Rotate the order to distribute warm-machine/background-load bias.
            offset = repeat % len(backends)
            for name, (directory, env) in backends[offset:] + backends[:offset]:
                log = invoke([directory / EXE.name, "--benchmark", "--rom", rom, "--warmup",
                              str(args.warmup), "--seconds", str(args.seconds), "--repeat", "1"], env)
                row = json.loads(next(line[6:] for line in log.splitlines() if line.startswith("BENCH ")))
                observed = (row["rom_crc32"], row["sim_s"], row["frames"], row["samples"])
                if counts is None:
                    counts = observed
                elif counts != observed:
                    raise RuntimeError(f"{rom.name} {name}: measured different workload {observed} vs {counts}")
                record = dict(rom=rom.name, backend=name, repeat=repeat + 1, **row)
                speeds[name].append(row["speed"])
                print(json.dumps(record), flush=True)
                yield record
        print("median speed", rom.name, {k: statistics.median(v) for k, v in speeds.items()}, flush=True)


def save_report(path, report):
    if path:
        path.parent.mkdir(parents=True, exist_ok=True)
        temporary = path.with_suffix(path.suffix + ".tmp")
        temporary.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
        temporary.replace(path)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--baseline", type=Path,
                        default=NATIVE / "model-1" / ("Release" if WINDOWS else "") / LIBRARY)
    parser.add_argument("--split", type=Path, default=NATIVE / "split/bin" / LIBRARY.replace("model", "model_split"))
    parser.add_argument("--executable", type=Path, default=EXE)
    parser.add_argument("--rom", type=Path, action="append", help="Repeat for each NROM image")
    parser.add_argument("--check-rom", type=Path, action="append", default=[],
                        help="Also verify this ROM during differential checks")
    parser.add_argument("--benchmark", action="store_true")
    parser.add_argument("--benchmark-stress", action="store_true",
                        help="Also time the register-polling and NMI-toggle ROMs")
    parser.add_argument("--pgo-baseline", type=Path,
                        help="Include a separate PGO production reference in timings")
    parser.add_argument("--warmup", type=float, default=2)
    parser.add_argument("--seconds", type=float, default=10)
    parser.add_argument("--repeat", type=int, default=3)
    parser.add_argument("--output", type=Path, help="Save checks, ROM/model hashes and individual timings as JSON")
    args = parser.parse_args()
    if not (0 <= args.warmup <= 120 and 0 < args.seconds <= 120 and 1 <= args.repeat <= 10):
        parser.error("--warmup must be in 0..120, --seconds in (0,120] and --repeat in 1..10")
    if args.pgo_baseline and not args.benchmark:
        parser.error("--pgo-baseline requires --benchmark")
    if args.benchmark_stress and not args.benchmark:
        parser.error("--benchmark-stress requires --benchmark")
    model_hashes = dict(mono=file_hash(args.baseline), split=file_hash(args.split))
    if model_hashes["mono"] == model_hashes["split"]:
        parser.error("--baseline and --split identify the same library")
    with tempfile.TemporaryDirectory(prefix="famisoc-split-") as tmp:
        work = Path(tmp)
        if args.rom:
            roms = [p.resolve() for p in args.rom]
        else:
            sprite = work / "sprites-8x16-v.nes"
            fixture = runpy.run_path(str(ROOT / "scripts/native-optimization-fixtures.py"))["fixture"]
            sprite.write_bytes(fixture(True, True))
            background = ROOT / "generated/native-reference/nrom-1-h-graphics.nes"
            if not background.is_file():
                background = work / "sprites-8x8-h.nes"
                background.write_bytes(fixture(False, False))
            roms = [background, sprite]
        stress, toggle, jam = work / "status-dma.nes", work / "nmi-toggle.nes", work / "jam.nes"
        stress.write_bytes(stress_rom())
        toggle.write_bytes(stress_rom(toggle_nmi=True))
        jam.write_bytes(stress_rom(jam=True))
        backends = [(name, stage(work / name, args.executable.resolve(), library.resolve(), workers))
                    for name, library, workers in (("mono", args.baseline, 1), ("split1", args.split, 1),
                                                   ("split2", args.split, 2))]
        report = dict(complete=False, platform=platform.platform(), cpu=platform.processor(),
                      model_sha256=model_hashes, executable_sha256=file_hash(args.executable),
                      checks=[], benchmarks=[])
        for rom in [*roms, *(p.resolve() for p in args.check_rom), stress, toggle, jam]:
            expected = capture(backends[0][1], rom, rom == jam)
            for name, backend in backends[1:]:
                check(rom, name, expected, capture(backend, rom, rom == jam))
            summary = dict(rom=rom.name, sha256=file_hash(rom), batches=len(expected["batches"]),
                           frames=sum(b["complete"] for b in expected["batches"]), nmi_dots=expected["nmi_dots"],
                           samples=sum(len(b["samples"]) for b in expected["batches"]),
                           apu_writes=sum(len(b["events"]) for b in expected["batches"]))
            report["checks"].append(summary)
            save_report(args.output, report)
            print(f"MATCH {rom.name}: {summary['batches']} batches, {summary['frames']} frames, "
                  f"{summary['samples']} samples, {summary['apu_writes']} APU writes, "
                  f"{len(summary['nmi_dots'])} NMI edges", flush=True)
        if args.benchmark:
            if args.pgo_baseline:
                name = "mono-pgo-reference"
                backends.append((name, stage(work / name, args.executable.resolve(), args.pgo_baseline.resolve(), 1)))
                report["model_sha256"][name] = file_hash(args.pgo_baseline)
            report.update(warmup=args.warmup, seconds=args.seconds, repeat=args.repeat)
            timed_roms = [*roms, stress, toggle] if args.benchmark_stress else roms
            for row in benchmark(backends, timed_roms, args):
                report["benchmarks"].append(row)
                save_report(args.output, report)
        report["complete"] = True
        save_report(args.output, report)


if __name__ == "__main__":
    if len(sys.argv) == 4 and sys.argv[1] == "_probe":
        print(json.dumps(probe(Path(sys.argv[2]), Path(sys.argv[3]))))
    else:
        main()
