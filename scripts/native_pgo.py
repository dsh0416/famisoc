"""Train/cache a native model using the same configuration as its baseline build."""
import argparse
import json
import os
from pathlib import Path
import re
import shutil
import sys
import time
import uuid

from common import ROOT, WINDOWS, HOST, JOBS, fingerprint, file_hash, run, main, exclusive_lock
from native import NATIVE, PREFIX, APP, MODEL, EXE, SPLIT_APP, REALTIME_APP, SPLIT_PGO_APP, REALTIME_PGO_APP


def install(model, exe, destination):
    run(["cmake", "--install", model, "--config", "Release", "--prefix", destination])
    if destination / "bin" / exe.name != exe:
        shutil.copy2(exe, destination / "bin" / exe.name)
        if WINDOWS:
            shutil.copy2(PREFIX / "bin/SDL3.dll", destination / "bin/SDL3.dll")


def train(app, baseline, destination, cache_root):
    split = app != APP
    cache = dict(re.findall(r"^([A-Za-z_0-9]+):[A-Z]+=(.*)$",
                            (baseline / "CMakeCache.txt").read_text(), re.MULTILINE))
    if (cache["SIMULATOR_SPLIT_MODEL"] == "ON") != split:
        raise ValueError(f"The configured model at {baseline} does not match the requested backend")
    threads = int(cache["MODEL_THREADS"])
    source = Path(cache["CMAKE_HOME_DIRECTORY"])
    rtl = Path(cache["RTL_DIR"])
    exe = app / "bin" / EXE.name
    compiler_file = next(baseline.glob("CMakeFiles/*/CMakeCXXCompiler.cmake"))
    compiler_text = compiler_file.read_text()
    compiler = re.search(r'set\(CMAKE_CXX_COMPILER "([^"]+)"\)', compiler_text)[1]
    settings = {k: v for k, v in cache.items() if k.startswith("SIMULATOR_") and
                k not in ("SIMULATOR_PGO", "SIMULATOR_PROFILE_DIR")}
    settings.update(SIMULATOR_LTO="ON", MODEL_THREADS=str(threads), RTL_DIR=rtl.as_posix(),
                    CMAKE_PREFIX_PATH=cache["CMAKE_PREFIX_PATH"])
    if split:
        settings["SIMULATOR_SOFTWARE_PPU"] = "ON" if app == REALTIME_APP else "OFF"
    for k in ("CMAKE_CXX_FLAGS", "CMAKE_CXX_FLAGS_RELEASE", "CMAKE_SHARED_LINKER_FLAGS",
              "CMAKE_SHARED_LINKER_FLAGS_RELEASE"):
        settings[k] = cache[k]
    generator = ["-G", cache["CMAKE_GENERATOR"]]
    for flag, k in (("-A", "CMAKE_GENERATOR_PLATFORM"), ("-T", "CMAKE_GENERATOR_TOOLSET")):
        if cache.get(k):
            generator.extend([flag, cache[k]])
    if cache.get("CMAKE_GENERATOR_INSTANCE"):
        settings["CMAKE_GENERATOR_INSTANCE"] = cache["CMAKE_GENERATOR_INSTANCE"]
    if not WINDOWS:
        settings["CMAKE_CXX_COMPILER"] = compiler
    sources = ([p for p in source.iterdir() if p.suffix in (".cpp", ".h", ".hpp", ".cmake", ".in")] if split
               else [source / p for p in ("model.cpp", "platform.cpp", "model.h", "power_on.hpp", "cartridge.hpp", "cartridge.cpp")])
    inputs = [*rtl.rglob("*.sv"), exe, source / "CMakeLists.txt", *sources, *[ROOT / p for p in (
        "scripts/native_pgo.py", "scripts/native.py", "scripts/common.py",
        "scripts/native-optimization-fixtures.py", "scripts/native-deps.json")]]
    env = os.environ.copy()
    if split:
        env.update(FAMISOC_SPLIT_WORKERS="2", FAMISOC_SPLIT_CPU_FOLD="1")
    key = fingerprint(inputs, HOST, generator, sorted(settings.items()), compiler_text,
                      run(["cmake", "--version"], capture=True))
    work = cache_root / key[:16]
    with exclusive_lock(work / "build.lock"):
        model = work / "model"
        training = work / "training"
        manifest = work / "complete.json"
        name = "famisoc_model_split" if split else "famisoc_model"
        library = training / "bin" / (f"{name}.dll" if WINDOWS else f"lib{name}.so")
        if manifest.exists() and library.exists():
            saved = json.loads(manifest.read_text())
            if saved["key"] == key and saved["library_sha256"] == file_hash(library):
                print(f"PGO cache: {work}", flush=True)
                install(model, exe, destination)
                return
        profile = work / "profile" / uuid.uuid4().hex
        options = ["cmake", "-S", source, "-B", model, *generator, "-DCMAKE_BUILD_TYPE=Release",
                   *(f"-D{k}={v}" for k, v in settings.items()), f"-DSIMULATOR_PROFILE_DIR={profile}"]
        started = time.monotonic()
        run([*options, "-DSIMULATOR_PGO=GENERATE"])
        run(["cmake", "--build", model, "--config", "Release", "--parallel", JOBS])
        run(["cmake", "--install", model, "--config", "Release", "--prefix", training])
        train_exe = training / "bin" / exe.name
        shutil.copy2(exe, train_exe)
        if WINDOWS:
            shutil.copy2(PREFIX / "bin/SDL3.dll", training / "bin/SDL3.dll")
            runtimes = list(Path(compiler).parent.glob("pgort*.dll"))
            if not runtimes:
                raise RuntimeError(f"MSVC PGO runtime missing beside {compiler}")
            for runtime in runtimes:
                shutil.copy2(runtime, training / "bin" / runtime.name)
            for counter in (training / "bin").glob("*.pgc"):
                counter.unlink()
        generate_seconds = time.monotonic() - started
        started = time.monotonic()
        run([sys.executable, ROOT / "scripts/native-optimization-fixtures.py", work / "roms"])
        command = [train_exe, "--verilator-threads", threads]
        run([*command, "--self-test"], env=env)
        run([*command, "--benchmark", "--warmup", "0", "--seconds", "1", "--repeat", "1"], env=env)
        roms = sorted((work / "roms").glob("*.nes"))
        for rom in roms:
            run([*command, "--benchmark", "--rom", rom, "--warmup", "0", "--seconds", "1", "--repeat", "1"], env=env)
        if WINDOWS:
            for counter in (training / "bin").glob("*.pgc"):
                shutil.copy2(counter, profile / counter.name)
        profiles = [p for p in profile.rglob("*.pgc" if WINDOWS else "*.gcda") if p.stat().st_size]
        if not profiles:
            raise RuntimeError(f"Training produced no profile counters in {profile}")
        train_seconds = time.monotonic() - started
        started = time.monotonic()
        # GCC counters encode object paths; reuse the instrumentation build tree.
        run([*options, "-DSIMULATOR_PGO=USE"])
        run(["cmake", "--build", model, "--config", "Release", "--parallel", JOBS])
        run(["cmake", "--install", model, "--config", "Release", "--prefix", training])
        run([*command, "--self-test"], env=env)
        manifest.write_text(json.dumps(dict(key=key, library_sha256=file_hash(library),
            profile_files=len(profiles), generate_s=generate_seconds, training_s=train_seconds,
            optimize_s=time.monotonic() - started, compiler=compiler, model_threads=threads,
            model_settings=settings, workers=2 if split else threads,
            training_sim_s=1 + len(roms), rom_sha256=[dict(Path=str(p), Hash=file_hash(p)) for p in roms]), indent=2))
        install(model, exe, destination)
        print(f"PGO ready: {manifest}", flush=True)


def cli():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--split", action="store_true")
    parser.add_argument("--software-ppu", action="store_true", help="Train the split model with the native PPU")
    parser.add_argument("--model-build", type=Path, help="Configured baseline model directory")
    parser.add_argument("--output", type=Path, help="Install the optimized application here")
    args = parser.parse_args()
    if args.software_ppu:
        app, baseline, destination, cache = REALTIME_APP, NATIVE / "realtime-model", REALTIME_PGO_APP, "realtime-pgo"
    elif args.split:
        app, baseline, destination, cache = SPLIT_APP, NATIVE / "split-model", SPLIT_PGO_APP, "split-pgo"
    else:
        app, baseline, destination, cache = APP, MODEL, APP, "pgo"
    train(app, args.model_build or baseline, (args.output or destination).resolve(), NATIVE / cache)


if __name__ == "__main__":
    main(cli)
