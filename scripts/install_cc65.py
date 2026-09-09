"""mise HTTP tool postinstall: build the pinned upstream cc65 host binaries."""
import os
from pathlib import Path
import tempfile

from common import ROOT, WINDOWS, JOBS, main, run


def install():
    source = Path(os.environ["MISE_TOOL_INSTALL_PATH"]).resolve()
    if not (source / "src/common/version.c").exists():
        raise RuntimeError(f"mise did not extract the cc65 source into {source}")
    # Upstream stores pointers in long: Win32 is required on LLP64 Windows.
    with tempfile.TemporaryDirectory(prefix="famisoc-cc65-") as temporary:
        build = Path(temporary) / "build"
        run(["cmake", "-S", ROOT / "bootrom/toolchain", "-B", build,
             f"-DCC65_SOURCE={source.as_posix()}", "-DCMAKE_BUILD_TYPE=Release",
             *(["-A", "Win32"] if WINDOWS else [])])
        run(["cmake", "--build", build, "--config", "Release", "--parallel", JOBS])
        run(["cmake", "--install", build, "--config", "Release", "--prefix", source])


if __name__ == "__main__":
    main(install)
