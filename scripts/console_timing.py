"""Compare VBlank, NMI, DMA, audio timing and reset across console backends."""
import ctypes as c
from contextlib import closing
from itertools import product
import sys

from accuracycoin import Console, PowerOn, checked
from common import ROOT, WINDOWS, main, run
from native import APP, REALTIME_APP, SPLIT_APP

OUT = ROOT / "build/console-timing"
VBL = 241 * 341 + 1
CYCLES = range(VBL // 3 - 1, VBL // 3 + 2)


def program(code):
    prg = bytearray([0xea]) * 16384
    prg[:len(code)] = code
    prg[-6:] = bytes.fromhex("00 80 00 80 00 80")
    return b"NES\x1a\x01\x01" + bytes(10) + prg + bytes(8192)


def read_rom(cycle):
    delay = cycle - 7 - 3  # reset sequence, then the three cycles preceding LDA data
    jump = bytes.fromhex("4c 03 80") if delay % 2 else b""
    return program(jump + b"\xea" * ((delay - len(jump)) // 2) + bytes.fromhex("ad 02 20"))


def interrupt_rom():
    # One DMC byte at $C100, two VBlanks for PPU warm-up, NMI and rendering,
    # then OAM DMA from ROM. The NMI handler marks its entry with STA $4011.
    code = bytes.fromhex("a9 04 8d 12 40 a9 10 8d 15 40 "
                         "2c 02 20 10 fb 2c 02 20 10 fb "
                         "a9 80 8d 00 20 a9 18 8d 01 20 a9 81 8d 14 40")
    code += b"\x4c" + (0x8000 + len(code)).to_bytes(2, "little")
    rom = bytearray(program(code))
    rom[16 + 0x100] = 0xff
    rom[16 + 0x200:16 + 0x204] = bytes.fromhex("8d 11 40 40")
    rom[16 + 16384 - 6:16 + 16384 - 4] = bytes.fromhex("00 82")
    return bytes(rom)


def master():
    console = ROOT / "generated/console"
    sources = [console / line.replace("\\", "/") for line in (console / "filelist.f").read_text().splitlines()
               if line.endswith(".sv")]
    run(["verilator", "--binary", "--timing", "--assert", "--top-module", "console_timing_tb",
         "-j", "4", "-Wno-PINMISSING", "+define+ENABLE_INITIAL_MEM_", "--Mdir", OUT / "obj",
         ROOT / "fpga/console_timing_tb.sv", *sources], cwd=OUT, log=OUT / "compile.log")
    run([OUT / "obj/Vconsole_timing_tb"], cwd=OUT, log=OUT / "master.log")


def advance(m, dots, trace=None):
    while dots:
        checked(m.dll.fami_run(m.model, min(4096, dots), m.pixels, c.byref(m.batch)))
        if m.batch.jammed or not m.batch.dots:
            raise RuntimeError(f"Unexpected stop at ${m.batch.pc:04x}")
        if trace:
            trace(m.batch)
        dots -= m.batch.dots
    checked(m.dll.fami_snapshot(m.model, c.byref(m.snapshot)))
    return m.snapshot


def interrupt_test(lib, index, reference, changes):
    put, reload = index & 1, index >> 1
    power = PowerOn(put_first=put, dmc_reload=reload, late_strobe=put ^ reload)
    # Seven silent bits and a buffer transfer precede the first audible
    # DMC bit. On the next CPU cycle the mixer sees that new DAC level.
    first = 8 * 428 + (0 if reload else 426) + put + 1
    if list(changes)[:2] != [0, first]:
        raise RuntimeError(f"Unexpected DMC startup with {put=} {reload=}: {changes}")
    level = cycle = 0
    writes = []

    def trace(batch):
        nonlocal cycle, level
        writes.extend(e.cycle for e in batch.events[:batch.events_count] if e.address == 0x4011)
        for sample in batch.samples[:batch.samples_count]:
            total = 0
            for _ in range(sample >> 26):
                level = changes.get(cycle, level)
                total += level
                cycle += 1
            if total != sample & 0x3fffff:
                raise RuntimeError(f"{lib} {index=} audio mismatch ending at {cycle=}")

    with closing(Console(interrupt_rom(), lib, power)) as m:
        s = advance(m, 87500 * 3, trace)
        # $FFFA, $FFFB, STA opcode, address low/high, data.
        actual = (s.pc, s.state, s.ppu & 511, (s.ppu >> 9) & 511)
        if (writes != [reference[0] + 5] or actual != reference[1:] or s.nmis != 1
                or s.cycles != 87500 or not 87500 - 38 < cycle <= 87500):
            raise RuntimeError(f"{lib} {index=} {writes=} {actual=} {reference=} {cycle=}")


def power_test(lib, nes):
    # Read seeded OAM and both unstable immediates, try early writes, double-read
    # $4016 with ASL abs,X (A and B released), then leave CPU in a self-loop.
    code = bytes.fromhex("ad 04 20 85 00 a9 00 a2 ff 8b ff 85 01 a9 00 ab ff 85 02 "
                         "a9 80 8d 00 20 a9 18 8d 01 20 a9 01 8d 16 40 a9 00 8d 16 40 "
                         "a2 00 1e 16 40 ad 16 40 29 01 85 03")
    rom = program(code + b"\x4c" + (0x8000 + len(code)).to_bytes(2, "little"))
    power = PowerOn(nes=nes, ane_mask=0x35, lxa_mask=0xa2, put_first=1, dmc_reload=1, ppu_flags=0xa1)
    power.ram[4], power.palette[0], power.oam[0] = 0x5a, 0x23, 0x42
    with closing(Console(rom, lib, power)) as m:
        if (advance(m, 0).ppu >> 49) & 0xe0 != 0xa0:
            raise RuntimeError(f"{lib} initial PPU flags")
        checked(m.dll.fami_set_buttons(m.model, 4, 0))
        state = advance(m, 600)
        expected = bytes([0x42, 0x35, 0xa2, 1 - nes, 0x5a])
        if m.ram()[:5] != expected or (state.ppu >> 33) & 0xffff or state.vram[0x3f00] != 0x23:
            raise RuntimeError(f"{lib} NES={nes} power-on RAM={m.ram()[:5].hex()} PPU={state.ppu:x}")
        # Reset during active picture. A Famicom keeps running for the two
        # reset dots, while a front-loader goes back to (0,0).
        checked(m.dll.fami_reset(m.model))
        reset = advance(m, 0)
        if (reset.ppu & 0x3ffff) != (0 if nes else (261 << 9) | 1):
            raise RuntimeError(f"{lib} NES={nes} reset raster {reset.ppu:x}")
        if reset.vram[0x3f00] != 0x23 or m.ram()[:5] != expected:
            raise RuntimeError(f"{lib} reset destroyed memory")
        if (advance(m, 21).state >> 24) & 0xff != 0xfa:
            raise RuntimeError(f"{lib} soft reset did not decrement SP by three")


def native_libraries():
    for prefix in (APP, SPLIT_APP, REALTIME_APP):
        name = "famisoc_model" + ("" if prefix == APP else "_split")
        yield prefix / "bin" / (name + ".dll" if WINDOWS else "lib" + name + ".so")


def test():
    OUT.mkdir(parents=True, exist_ok=True)
    for cycle in CYCLES:
        (OUT / f"{cycle}.hex").write_text(read_rom(cycle)[16:16400].hex("\n") + "\n")
    (OUT / "interrupt.hex").write_text(interrupt_rom()[16:16400].hex("\n") + "\n")
    if WINDOWS:
        root = run(["wsl", "--exec", "wslpath", "-a", ROOT], capture=True).strip()
        run(["wsl", "--cd", root, "--exec", "python3", "scripts/console_timing.py", "--master"])
    else:
        master()
    reference, interrupts = {}, {}
    mixes = [{} for _ in range(4)]
    for line in (OUT / "master.log").read_text().splitlines():
        if line.startswith("READ "):
            _, cycle, offset, late, pc, state, row, dot = line.split()
            reference[int(cycle), int(offset), int(late)] = (int(pc, 16), int(state, 16), int(row), int(dot))
        elif line.startswith("NMI "):
            _, i, vector, pc, state, row, dot = line.split()
            interrupts[int(i)] = (int(vector), int(pc, 16), int(state, 16), int(row), int(dot))
        elif line.startswith("MIX "):
            _, i, cycle, level = line.split()
            mixes[int(i)][int(cycle)] = int(level)
    for lib in native_libraries():
        name = lib.parent.parent.name
        for case in product(CYCLES, range(3), range(2)):
            cycle, offset, late = case
            with closing(Console(read_rom(cycle), lib, PowerOn(dot_offset=offset, late_strobe=late))) as m:
                s = advance(m, offset + 3 * (cycle + 1))
                actual = s.pc, s.state, s.ppu & 511, (s.ppu >> 9) & 511
                expected = 0x80 if cycle * 3 + offset + late > VBL else 0
                if reference.get(case) != actual or s.state & 0xff != expected or s.cycles != cycle + 1:
                    raise RuntimeError(f"{name} {case} master={reference.get(case)} native={actual} expected A={expected}")
        for i, changes in enumerate(mixes):
            interrupt_test(lib, i, interrupts[i], changes)
        for nes in (0, 1):
            power_test(lib, nes)
        print(f"MATCH {name}: 18 VBlank reads, 4 DMC/NMI traces, Famicom and NES power/reset")


if __name__ == "__main__":
    main(master if sys.argv[1:] == ["--master"] else test)
