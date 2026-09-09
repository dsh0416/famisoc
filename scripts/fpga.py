"""AX4010 video/SDRAM regression (Linux or WSL Verilator toolchain)."""
from common import ROOT, WINDOWS, run, main


def test():
    if WINDOWS:
        # No shell quoting or duplicate shell script: run this same Python file.
        root = run(["wsl", "--exec", "wslpath", "-a", str(ROOT)], capture=True).strip()
        run(["wsl", "--cd", root, "--exec", "python3", "scripts/fpga.py"])
        return
    board = ROOT / "fpga/boards/alinx-ax4010"
    output = ROOT / "build/ax4010"
    output.mkdir(parents=True, exist_ok=True)
    for period in (23280, 22000, 24000):
        model = output / f"sim-{period}"
        run(["verilator", "--binary", "--timing", "--assert", "--top-module", "video_tb",
             "-j", "4", f"-GCORE_HALF_PS={period}", "--Mdir", model,
             board / "tests/video_tb.sv", board / "ax4010_video.sv",
             board / "ax4010_sdram.sv", board / "ax4010_palette.sv"],
            log=output / f"sim-{period}-build.log")
        print(run([model / "Vvideo_tb"], log=output / f"sim-{period}.log"), end="", flush=True)


if __name__ == "__main__":
    main(test)
