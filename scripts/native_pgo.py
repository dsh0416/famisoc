"""Train/cache one native model; mise supplies the RTL/model/app prerequisites."""
import json
import re
import shutil
import sys
import time
import uuid

from common import ROOT, WINDOWS, HOST, JOBS, fingerprint, file_hash, run, main, exclusive_lock
from native import NATIVE, PREFIX, APP, RTL, MODEL, THREADS, EXE


def train():
    compiler_file = next(MODEL.glob("CMakeFiles/*/CMakeCXXCompiler.cmake"))
    compiler_text = compiler_file.read_text()
    compiler = re.search(r'set\(CMAKE_CXX_COMPILER "([^"]+)"\)', compiler_text)[1]
    from pathlib import Path
    inputs = [*RTL.glob("*.sv"), EXE, *[ROOT / p for p in (
        "native/CMakeLists.txt", "native/model.cpp", "native/platform.cpp", "native/model.h",
        "scripts/native_pgo.py", "scripts/native.py", "scripts/common.py",
        "scripts/native-optimization-fixtures.py", "scripts/native-deps.json")]]
    key = fingerprint(inputs, HOST, THREADS, compiler_text, run(["cmake", "--version"], capture=True))
    work = NATIVE / "pgo" / key[:16]
    with exclusive_lock(work / "build.lock"):
        model = work / "model"
        training = work / "training"
        manifest = work / "complete.json"
        library = training / "bin" / ("famisoc_model.dll" if WINDOWS else "libfamisoc_model.so")
        if manifest.exists() and library.exists():
            saved = json.loads(manifest.read_text())
            if saved["key"] == key and saved["library_sha256"] == file_hash(library):
                print(f"PGO cache: {work}", flush=True)
                run(["cmake", "--install", model, "--config", "Release", "--prefix", APP])
                return
        profile = work / "profile" / uuid.uuid4().hex
        options = ["cmake", "-S", ROOT / "native", "-B", model, "-DCMAKE_BUILD_TYPE=Release",
                   f"-DCMAKE_PREFIX_PATH={PREFIX}", f"-DRTL_DIR={RTL}", f"-DMODEL_THREADS={THREADS}",
                   "-DSIMULATOR_FAST_MODEL=ON", "-DSIMULATOR_LTO=ON", f"-DSIMULATOR_PROFILE_DIR={profile}",
                   *(["-A", "x64"] if WINDOWS else [])]
        started = time.monotonic()
        run([*options, "-DSIMULATOR_PGO=GENERATE"])
        run(["cmake", "--build", model, "--config", "Release", "--parallel", JOBS])
        run(["cmake", "--install", model, "--config", "Release", "--prefix", training])
        train_exe = training / "bin" / EXE.name
        shutil.copy2(EXE, train_exe)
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
        command = [train_exe, "--verilator-threads", THREADS]
        run([*command, "--self-test"])
        run([*command, "--benchmark", "--warmup", "0", "--seconds", "1", "--repeat", "1"])
        roms = sorted((work / "roms").glob("*.nes"))
        for rom in roms:
            run([*command, "--benchmark", "--rom", rom, "--warmup", "0", "--seconds", "1", "--repeat", "1"])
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
        run([*command, "--self-test"])
        manifest.write_text(json.dumps(dict(key=key, library_sha256=file_hash(library),
            profile_files=len(profiles), generate_s=generate_seconds, training_s=train_seconds,
            optimize_s=time.monotonic() - started, compiler=compiler, model_threads=THREADS,
            training_sim_s=1 + len(roms), rom_sha256=[dict(Path=str(p), Hash=file_hash(p)) for p in roms]), indent=2))
        run(["cmake", "--install", model, "--config", "Release", "--prefix", APP])
        print(f"PGO ready: {manifest}", flush=True)


if __name__ == "__main__":
    main(train)
