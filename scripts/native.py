"""Native build leaf operations. Dependency ordering belongs in mise.toml."""
import argparse
import json
import os
from pathlib import Path
import platform
import re
import shutil
import sys

from common import (ROOT, WINDOWS, HOST, SUFFIX, JOBS, digest, file_hash,
                    fingerprint, run, download, extract, main)

NATIVE = ROOT / "build/native" / HOST
PREFIX = NATIVE / "installed"
APP = NATIVE / "app"
RTL = NATIVE / "rtl"
SPLIT_RTL = NATIVE / "rtl-split"
SPLIT_APP = NATIVE / "split"
REALTIME_APP = NATIVE / "realtime"
SPLIT_PGO_APP = NATIVE / "split-pgo-app"
REALTIME_PGO_APP = NATIVE / "realtime-pgo-app"
EXE = APP / "bin" / ("famisoc" + SUFFIX)
THREADS = int(os.environ.get("FAMISOC_MODEL_THREADS", "1"))
if not 1 <= THREADS <= 8:
    raise ValueError("FAMISOC_MODEL_THREADS must be between 1 and 8")
MODEL = NATIVE / f"model-{THREADS}"
DEPS = json.loads((ROOT / "scripts/native-deps.json").read_text())
# WSL cannot atomically rename a directory containing a running executable on
# DrvFS. Keep Linux Zig caches on the Linux filesystem, even for /mnt checkouts.
CACHE = NATIVE / "zig-cache" if WINDOWS else (
    Path(os.environ.get("XDG_CACHE_HOME", Path.home() / ".cache")) /
    "famisoc" / digest(str(ROOT).encode())[:16] / HOST / "zig")


def cmake_build(source, build, options=(), destination=APP):
    run(["cmake", "-S", source, "-B", build, "-DCMAKE_BUILD_TYPE=Release",
         *(["-A", "x64"] if WINDOWS else []), *options])
    run(["cmake", "--build", build, "--config", "Release", "--parallel", JOBS])
    run(["cmake", "--install", build, "--config", "Release", "--prefix", destination])


def prepare():
    if WINDOWS:
        vswhere = Path(os.environ["ProgramFiles(x86)"]) / "Microsoft Visual Studio/Installer/vswhere.exe"
        if not vswhere.exists() or not run([vswhere, "-latest", "-requires",
                "Microsoft.VisualStudio.Component.VC.Tools.x86.x64", "-property", "installationPath"], capture=True).strip():
            raise RuntimeError("Install Visual Studio Desktop development with C++ and Windows SDK")
    stamp = PREFIX / "dependencies.sha256"
    identity = file_hash(ROOT / "scripts/native-deps.json")
    if stamp.exists() and stamp.read_text().strip().lower() == identity:
        return
    for name in ["verilator", "sdl", *(["winflex"] if WINDOWS else [])]:
        dep = DEPS[name]
        archive = ROOT / "build/native/downloads" / dep["archive"]
        download(dep["url"], archive, dep["sha256"])
        extract(archive, NATIVE / ("winflex" if name == "winflex" else "src"))
    options = [f"-DCMAKE_INSTALL_PREFIX={PREFIX}", "-DOBJCACHE_ENABLED=OFF",
               f"-DPython3_EXECUTABLE={sys.executable}"]
    if WINDOWS:
        options += [f"-DWIN_FLEX_BISON={NATIVE / 'winflex'}", f"-DCMAKE_CXX_FLAGS=/MP{JOBS} /EHsc"]
    previous = os.environ.get("VERILATOR_SRC_VERSION")
    try:
        os.environ["VERILATOR_SRC_VERSION"] = "v" + DEPS["verilator"]["version"]
        cmake_build(NATIVE / "src" / DEPS["verilator"]["directory"], NATIVE / "verilator-build", options, PREFIX)
    finally:
        if previous is None:
            os.environ.pop("VERILATOR_SRC_VERSION", None)
        else:
            os.environ["VERILATOR_SRC_VERSION"] = previous
    cmake_build(NATIVE / "src" / DEPS["sdl"]["directory"], NATIVE / "sdl3-build", [
        f"-DCMAKE_INSTALL_PREFIX={PREFIX}", "-DSDL_TEST_LIBRARY=OFF", "-DSDL_TESTS=OFF",
        "-DSDL_EXAMPLES=OFF", "-DSDL_SHARED=ON", "-DSDL_STATIC=OFF"], PREFIX)
    stamp.write_text(identity)


def generate(split=False):
    sources = [* (ROOT / "src/main").rglob("*.scala"), * (ROOT / "src/sim/scala").rglob("*.scala")]
    sources += [ROOT / p for p in ("build.sbt", "lock.sbt", "mise.lock", "project/build.properties", "project/plugins.sbt")]
    identity = fingerprint(sources)
    directory = SPLIT_RTL if split else RTL
    tops = ("cpu/SplitCpuConsole.sv", "ppu/SplitPpuConsole.sv") if split else ("NativeConsole.sv",)
    stamp = directory.with_suffix(".sha256")
    if all((directory / top).exists() for top in tops) and stamp.exists() and stamp.read_text().strip() == identity:
        return
    generator = "GenerateNativeSplit" if split else "GenerateNative"
    run(["sbt", f"Sim/runMain famisoc.sim.{generator} {directory.as_posix()}"])
    stamp.write_text(identity)


def options():
    return [f"-DCMAKE_PREFIX_PATH={PREFIX}", f"-DRTL_DIR={RTL}"]


def smoke():
    cmake_build(ROOT / "native/smoke", NATIVE / "smoke", options())
    exe = APP / "bin" / ("smoke" + SUFFIX)
    run(["zig", "build-exe", "--cache-dir", CACHE, "native/smoke/main.zig", "-lc", "-lnative_smoke",
         "-L", APP / ("lib" if WINDOWS else "bin"), f"-femit-bin={exe}", "-rpath", "$ORIGIN"])
    run([exe])


def model():
    cmake_build(ROOT / "native", MODEL, [*options(), f"-DMODEL_THREADS={THREADS}", "-DSIMULATOR_PGO=OFF"])


def split_model(software_ppu=False):
    cmake_build(ROOT / "native", NATIVE / ("realtime-model" if software_ppu else "split-model"),
                [f"-DCMAKE_PREFIX_PATH={PREFIX}", f"-DRTL_DIR={SPLIT_RTL}",
                 "-DSIMULATOR_SPLIT_MODEL=ON", "-DMODEL_THREADS=1", "-DSIMULATOR_PGO=OFF",
                 f"-DSIMULATOR_SOFTWARE_PPU={'ON' if software_ppu else 'OFF'}"],
                destination=REALTIME_APP if software_ppu else SPLIT_APP)


def zig_args(prefix=APP):
    return ["zig", "build", "--cache-dir", CACHE, "--build-file", "native/build.zig",
            f"-Dnative-prefix={PREFIX}", f"-Dmodel-prefix={prefix}",
            *(["-Dsplit-model=true"] if prefix != APP else [])]


def build_app(destination=APP):
    run([*zig_args(destination), "-Doptimize=ReleaseFast", "--prefix", destination])
    if WINDOWS:
        shutil.copy2(PREFIX / "bin/SDL3.dll", destination / "bin/SDL3.dll")


def test():
    run([*zig_args(), "test"])
    run([EXE, "--verilator-threads", THREADS, "--self-test"])


def compare(arguments):
    parser = argparse.ArgumentParser()
    parser.add_argument("--reference", type=Path, default=ROOT / "generated/native-reference")
    parser.add_argument("--executable", type=Path, default=EXE)
    args = parser.parse_args(arguments)
    roms = sorted(args.reference.glob("*.nes"))
    if not roms:
        raise RuntimeError("No reference fixtures; run mise run native:reference")
    output = NATIVE / "comparison"
    output.mkdir(parents=True, exist_ok=True)
    for rom in roms:
        result = output / rom.stem
        run([args.executable, "--verilator-threads", THREADS, "--headless", "--rom", rom,
             "--seconds", "0.1", "--capture", result])
        frames = int(rom.with_suffix(".state").read_text().split(",")[2])
        extensions = ["pcm", "ppu", "apu.csv", "state", *(f"frame-{n:08}.ppu" for n in range(1, frames + 1))]
        for ext in extensions:
            if file_hash(f"{result}.{ext}") != file_hash(rom.with_suffix(f".{ext}")):
                raise RuntimeError(f"Differential mismatch: {rom.stem}.{ext}")
        print(f"MATCH {rom.stem}: {frames} frames, raw snapshot, PCM, APU events and CPU/NMI state")


def benchmark(arguments):
    parser = argparse.ArgumentParser()
    parser.add_argument("--rom", type=Path)
    parser.add_argument("--desktop", action="store_true")
    args = parser.parse_args(arguments)
    library = APP / "bin" / ("famisoc_model.dll" if WINDOWS else "libfamisoc_model.so")
    model_hash = file_hash(library)
    manifest = next((str(p) for p in (NATIVE / "pgo").glob("*/complete.json")
                     if json.loads(p.read_text())["library_sha256"].lower() == model_hash), None)
    compiler_file = next(MODEL.glob("CMakeFiles/*/CMakeCXXCompiler.cmake"))
    compiler = re.search(r'set\(CMAKE_CXX_COMPILER_VERSION "([^"]+)"\)', compiler_file.read_text())[1]
    cpu = platform.processor()
    if not WINDOWS:
        cpu = next((line.partition(":")[2].strip() for line in Path("/proc/cpuinfo").read_text().splitlines()
                    if line.startswith("model name")), cpu)
    print(json.dumps(dict(platform=HOST, os=platform.platform(), cpu=cpu, cxx=compiler,
        zig=run(["zig", "version"], capture=True).strip(), verilator=DEPS["verilator"]["version"],
        sdl=DEPS["sdl"]["version"], optimize="ReleaseFast", model_sha256=model_hash,
        pgo_manifest=manifest, trace=False, desktop=args.desktop, warmup_sim_s=2,
        measured_sim_s=10, repeats=3, model_threads=THREADS)), flush=True)
    run([EXE, "--verilator-threads", THREADS, "--benchmark", "--seconds", "10", "--warmup", "2", "--repeat", "3",
         *(["--rom", args.rom.resolve()] if args.rom else []), *(["--desktop"] if args.desktop else [])])


def cli():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("prepare", "rtl", "split-rtl", "smoke", "model", "split-model",
                                           "app", "split-app", "test", "run", "split-run", "split-pgo-run",
                                           "realtime-model", "realtime-app", "realtime-pgo-run",
                                           "compare", "bench"))
    args, rest = parser.parse_known_args()
    os.environ["PATH"] = str(PREFIX / "bin") + os.pathsep + os.environ["PATH"]
    if rest[:1] == ["--"]:
        rest = rest[1:]
    if args.action == "run":
        run([EXE, "--verilator-threads", THREADS, *rest])
    elif args.action in ("split-run", "split-pgo-run", "realtime-pgo-run"):
        os.environ.setdefault("FAMISOC_SPLIT_WORKERS", "2")
        app = {"split-run": SPLIT_APP, "split-pgo-run": SPLIT_PGO_APP,
               "realtime-pgo-run": REALTIME_PGO_APP}[args.action]
        run([app / "bin" / EXE.name, "--verilator-threads", 1, *rest])
    elif args.action in ("compare", "bench"):
        (compare if args.action == "compare" else benchmark)(rest)
    else:
        if rest:
            parser.error(f"Unexpected arguments: {rest}")
        {"prepare": prepare, "rtl": generate, "split-rtl": lambda: generate(split=True),
         "smoke": smoke, "model": model, "split-model": split_model,
         "realtime-model": lambda: split_model(software_ppu=True), "app": build_app,
         "split-app": lambda: build_app(SPLIT_APP), "realtime-app": lambda: build_app(REALTIME_APP),
         "test": test}[args.action]()


if __name__ == "__main__":
    main(cli)
