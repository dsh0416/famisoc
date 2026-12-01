"""AX4010 board regressions (Linux or WSL Verilator toolchain)."""
import argparse
from common import ROOT, WINDOWS, run, main


def test(action="video"):
    if WINDOWS:
        # No shell quoting or duplicate shell script: run this same Python file.
        root = run(["wsl", "--exec", "wslpath", "-a", str(ROOT)], capture=True).strip()
        run(["wsl", "--cd", root, "--exec", "python3", "scripts/fpga.py", action])
        return
    board = ROOT / "fpga/boards/alinx-ax4010"
    output = ROOT / "build/ax4010"
    output.mkdir(parents=True, exist_ok=True)
    if action == "boot":
        # Use the portable generated OAM in simulation. Audio ROMs embed their
        # exact constants in generated RTL and work on both Windows and WSL.
        console = ROOT / "generated/console"
        sources = [console / line.replace("\\", "/") for line in (console / "filelist.f").read_text().splitlines()
                   if line.endswith(".sv")]
        model = output / "boot-sim"
        run(["verilator", "--binary", "--timing", "--assert", "--top-module", "boot_tb",
             "-j", "4", "-Wno-PINMISSING", "-Wno-TIMESCALEMOD", "--Mdir", model,
             board / "tests/boot_tb.sv", ROOT / "fpga/common/famisoc_boot_memory.sv",
             ROOT / "generated/bootrom/boot_roms.sv", *sources],
            cwd=board, log=output / "boot-sim-build.log")
        print(run([model / "Vboot_tb"], cwd=board, log=output / "boot-sim.log"), end="", flush=True)
        return
    for period in (23280, 22000, 24000):
        model = output / f"sim-{period}"
        run(["verilator", "--binary", "--timing", "--assert", "--top-module", "video_tb",
             "-j", "4", f"-GCORE_HALF_PS={period}", "--Mdir", model,
             board / "tests/video_tb.sv", board / "ax4010_video.sv",
             board / "ax4010_sdram.sv", board / "ax4010_palette.sv",
             ROOT / "fpga/common/famisoc_palette.sv"],
            log=output / f"sim-{period}-build.log")
        print(run([model / "Vvideo_tb"], log=output / f"sim-{period}.log"), end="", flush=True)


if __name__ == "__main__":
    def cli():
        parser = argparse.ArgumentParser(description=__doc__)
        parser.add_argument("action", choices=("video", "boot"), nargs="?", default="video")
        test(parser.parse_args().action)
    main(cli)
