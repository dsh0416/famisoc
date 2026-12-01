"""Simulate the MiSTer board core with the production RTL and fixed Boot ROM."""
from common import ROOT, WINDOWS, main, run


def frame_signature(characters, selection, message=""):
    """Rasterize the firmware menu independently in the board's RGB888 format."""
    rows = {
        3: "FAMISOC",
        7: ("> " if selection == 0 else "  ") + "SYSTEM SETTINGS",
        9: ("> " if selection == 1 else "  ") + "BOOT FROM SD CARD",
        11: "  ABOUT",
        15: message,
    }
    signature = 0x811c9dc5
    for y in range(240):
        row = rows.get(y // 8, "")
        for x in range(256):
            column = x // 8 - 2
            tile = ord(row[column]) if 0 <= column < len(row) else 0
            pattern = characters[tile * 16 + y % 8]
            rgb = 0xfffeff if pattern & (0x80 >> (x % 8)) else 0
            signature = ((signature ^ rgb) * 0x01000193) & 0xffffffff
    return signature


def test():
    if WINDOWS:
        root = run(["wsl", "--exec", "wslpath", "-a", str(ROOT)], capture=True).strip()
        run(["wsl", "--cd", root, "--exec", "python3", "scripts/mister_test.py"])
        return

    board = ROOT / "fpga/boards/mister"
    common = ROOT / "fpga/common"
    generated = ROOT / "generated"
    console = generated / "console"
    rtl = board / "rtl"
    output = ROOT / "build/mister"
    output.mkdir(parents=True, exist_ok=True)
    model = output / "boot-sim"
    # Use the same console RTL as synthesis and behavioral RAM models for simulation.
    sources = [console / line.replace("\\", "/") for line in (console / "filelist.f").read_text().splitlines()
               if line.endswith(".sv")]
    run(["verilator", "--binary", "--timing", "--assert", "--top-module", "mister_boot_tb",
         "-j", "4", "-Wno-PINMISSING", "-Wno-TIMESCALEMOD", "+define+ENABLE_INITIAL_MEM_",
         "--Mdir", model, board / "tests/mister_boot_tb.sv", rtl / "famisoc_mister_core.sv",
         rtl / "famisoc_video.sv", common / "famisoc_palette.sv", common / "famisoc_boot_memory.sv",
         generated / "bootrom/boot_roms.sv", generated / "controllers/ControllerPorts.sv", *sources],
        cwd=board, log=output / "boot-sim-build.log")
    characters = (generated / "bootrom/boot.chr.bin").read_bytes()
    signatures = (frame_signature(characters, 0), frame_signature(characters, 1),
                  frame_signature(characters, 1, "SD LOADER NOT INSTALLED"))
    print(run([model / "Vmister_boot_tb", *(f"+{name}={value:08x}" for name, value in
               zip(("boot", "down", "action"), signatures))],
              cwd=board, log=output / "boot-sim.log"), end="", flush=True)


if __name__ == "__main__":
    main(test)
