"""Boot synthetic bank-switching programs on the native model(s). No ROM downloads."""
import argparse
import ctypes as c
from contextlib import closing
from pathlib import Path
from tempfile import TemporaryDirectory

from accuracycoin import Console, checked
from common import ROOT, main, run
from native import EXE, THREADS
from console_timing import advance, native_libraries, program


def store(addr, value):
    return bytes([0xa9, value, 0x8d, addr & 255, addr >> 8])  # LDA #value; STA addr


def sample(addr, slot):
    return bytes([0xad, addr & 255, addr >> 8, 0x85, slot])  # LDA addr; STA zp


def serial(addr, value):
    return b"".join(store(addr, (value >> bit) & 1) for bit in range(5))


def ppu_addr(addr):
    return store(0x2006, addr >> 8) + store(0x2006, addr & 255)


def ppu_sample(addr, slot):
    return ppu_addr(addr) + bytes.fromhex("ad 07 20") + sample(0x2007, slot)


def image(mapper, flags, surom):
    # Inhibit APU IRQ and wait two VBlanks for the PPU's power-on write lock.
    code = bytes.fromhex("78 a2 ff 9a") + store(0x4017, 0x40)
    code += bytes.fromhex("2c 02 20 2c 02 20 10 fb 2c 02 20 10 fb")
    if mapper == 1:
        # INC writes the odd marker at $E000 and then its successor. Only
        # the first write should count, followed by four bits to select 3.
        code += bytes.fromhex("ee 00 e0") + store(0xe000, 1) + store(0xe000, 0) * 3
        code += sample(0x8000, 6)
        code += serial(0x8000, 0x1e) + serial(0xa000, 17) + serial(0xc000, 25)
        code += serial(0xe000, 11)
    elif mapper == 2:
        code += store(0x8000, 17)
    elif mapper == 3:
        # ROM drives $01 on this address, so conflicts change bank 3 to 1.
        code += store(0xa000, 3)
    elif mapper == 4:
        for index, value in enumerate([13, 15, 16, 17, 18, 19, 9, 10]):
            code += store(0x8000, index) + store(0x8001, value)
        code += store(0x8000, 0xc0) + store(0xa000, 1) + store(0xa001, 0x80)
    elif mapper == 7:
        code += store(0x8000, 0) + ppu_addr(0x2000) + store(0x2007, 0x52)
        code += store(0x8000, 0x13)

    for i in range(4):
        code += sample(0x8000 + i * 8192, i)
        code += ppu_addr(0x2000 + i * 1024) + store(0x2007, i + 1)
    if mapper == 7:
        code += store(0x8000, 0) + ppu_sample(0x2000, 6) + store(0x8000, 0x13)
    if mapper in (1, 4):
        code += sample(0x6000, 7) + store(0x6001, 0x5a)
        code += serial(0xe000, 0x1b) if mapper == 1 else store(0xa001, 0xc0)
        code += store(0x6001, 0xff)  # Disabled MMC1 RAM or write-protected MMC3 RAM
        if mapper == 1:
            code += serial(0xe000, 11)
        code += sample(0x6001, 8)

    # PPUDATA and the debugger must see the same mapped CHR, including ROM protection.
    code += ppu_addr(0) + store(0x2007, 0x58) + ppu_sample(0, 4) + ppu_sample(0x1000, 5)
    if mapper == 4:
        # Exercise both BG/sprite pattern table orders. In the second
        # order the first pre-render fetch also clocks the counter.
        code += ppu_addr(0) + store(0x2000, 16 if flags & 2 else 8)
        code += store(0xc000, 3) + store(0xc001, 0) + store(0xe001, 0)
        code += b"\x58" + store(0x2001, 0x18)  # CLI; render
    code += b"\x4c" + (0xe100 + len(code)).to_bytes(2, "little")
    # Mark IRQ entry with a DAC write, acknowledge it and re-enable only once.
    irq = bytes.fromhex("8d 11 40 8d 00 e0 e6 09 a5 09 c9 02 f0 03 8d 01 e0 40")
    # Replicate the test at $E100 so an AxROM switch never banks out the code.
    prg = bytearray()
    for i in range({1: 64 if surom else 32, 2: 64, 3: 4, 4: 16, 7: 16}[mapper]):
        bank = bytearray([i]) * 8192
        bank[0x100:0x100 + len(code)] = code
        bank[0x800:0x800 + len(irq)] = irq
        bank[-6:] = bytes.fromhex("00 e1 00 e1 00 e8")
        prg.extend(bank)
    chr_data = b"".join(bytes([i]) * 1024 for i in range({1: 0 if surom else 128, 3: 32, 4: 32}.get(mapper, 0)))
    return bytes(prg), chr_data


def check(m, mapper, flags, cpu, banks, mirror, *, surom=False):
    prg, chr_data = image(mapper, flags, surom)
    ram_size = 8192 if mapper in (1, 4) else 0
    checked(m.dll.fami_load_cart(m.model, prg, len(prg), chr_data or None, len(chr_data), mapper, flags, ram_size))
    if ram_size:
        ram = (c.c_uint8 * ram_size)()
        ram[0], ram[-1] = 0x73, 0x8e
        checked(m.dll.fami_prg_ram(m.model, ram, ram_size, 1))

    irqs = []

    def trace(batch):
        irqs.extend(e.cycle for e in batch.events[:batch.events_count] if e.address == 0x4011)

    s = advance(m, 4 * 89342, trace)
    tables = [[2, 2, 4, 4], [3, 4, 3, 4], [4] * 4, [4] * 4, [1, 2, 3, 4]][mirror]
    expected = cpu + [banks[0], banks[4], {1: 6, 7: 0x52}.get(mapper, 0)]
    if ram_size:
        expected += [0x73, 0x5a]
    actual = list(m.ram()[:len(expected)])
    if actual != expected or s.vertical != mirror or s.vram[:0x3000:1024] != banks + tables:
        raise RuntimeError(f"Mapper {mapper} flags={flags} PC=${s.pc:04x}: "
                           f"CPU {actual} expected {expected}, mirror {s.vertical} expected {mirror}, "
                           f"PPU {s.vram[:0x3000:1024]} expected {banks + tables}")
    if mapper == 4 and (len(irqs) != 2 or abs(3 * (irqs[1] - irqs[0]) - 4 * 341) > 6):
        raise RuntimeError(f"MMC3 expected two IRQs four lines apart, got cycles {irqs}")
    if ram_size:
        checked(m.dll.fami_reset(m.model))
        saved = (c.c_uint8 * ram_size)()
        checked(m.dll.fami_prg_ram(m.model, saved, ram_size, 0))
        ram[1] = 0x5a
        if bytes(saved) != bytes(ram):
            raise RuntimeError(f"Mapper {mapper} PRG-RAM restore, write protection or reset failed")


def mmc3_tests(m, directory):
    """Run unmodified blargg mmc3_test_2 singles for the MMC3B variant."""
    for name in ("1-clocking", "2-details", "3-A12_clocking", "4-scanline_timing", "5-MMC3"):
        rom = (directory / f"{name}.nes").read_bytes()
        if len(rom) != 40976 or rom[:6] != b"NES\x1a\x02\x01" or rom[6] >> 4 != 4:
            raise ValueError(f"Unexpected {name} image")
        checked(m.dll.fami_load_cart(m.model, rom[16:32784], 32768, rom[32784:], 8192, 4, rom[6] & 1, 8192))
        m.batch.frames = 0
        ram = (c.c_uint8 * 8192)()
        for _ in range(60):
            if not m.frames(10):
                raise RuntimeError(f"{name} jammed at ${m.batch.pc:04x}")
            checked(m.dll.fami_prg_ram(m.model, ram, len(ram), 0))
            if bytes(ram[1:4]) == b"\xde\xb0\x61" and ram[0] < 0x80:
                if ram[0]:
                    reason = bytes(ram[4:]).split(b"\0")[0].decode("ascii", "replace")
                    raise RuntimeError(f"{name} failed ({ram[0]}): {reason}")
                print(f"PASS {name}", flush=True)
                break
        else:
            raise RuntimeError(f"{name} did not report a result in 600 frames")


def check_battery():
    # INC $6000 once at startup, then loop. A benchmark must leave the
    # save alone, and the next real session must resume the previous byte.
    prg = program(bytes.fromhex("ee 00 60 4c 03 80"))[16:16400] * 2
    with TemporaryDirectory(dir=ROOT / "build") as directory:
        for name, header in [("ines.NES", "02 00 12 00 00 00 00 00"), ("nes2.nes", "02 00 12 08 00 00 70 07")]:
            path = Path(directory) / name
            path.write_bytes(b"NES\x1a" + bytes.fromhex(header) + bytes(4) + prg)
            command = [EXE, "--verilator-threads", THREADS, "--rom", path, "--seconds", "0.05"]
            for expected, flags in [(1, ["--headless"]), (1, ["--benchmark", "--warmup", "0", "--repeat", "1"]),
                                    (2, ["--headless"])]:
                run([*command, *flags], capture=True)
                if path.with_suffix(".sav").read_bytes() != bytes([expected]) + bytes(8191):
                    raise RuntimeError(f"{path.name} expected saved counter {expected} after {flags}")
    print("PASS iNES and NES 2.0 battery saves, reload and benchmark isolation")


def test():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--model", type=Path, action="append")
    parser.add_argument("--mmc3-tests", type=Path, help="Also run 1-5 from a local mmc3_test_2/rom_singles directory")
    args = parser.parse_args()
    if not args.model:
        check_battery()
    for library in args.model or native_libraries():
        # Reuse the native ABI runner and exercise changing cartridges on one handle.
        with closing(Console(program(b""), library.resolve())) as m:
            m.dll.fami_load_cart.argtypes = [c.c_void_p, c.c_void_p, c.c_uint32, c.c_void_p] + [c.c_uint32] * 4
            m.dll.fami_prg_ram.argtypes = [c.c_void_p, c.c_void_p, c.c_uint32, c.c_uint32]
            ram = [0x58] + [0] * 7
            check(m, 1, 0, [22, 23, 30, 31], [68, 69, 70, 71, 100, 101, 102, 103], 1)
            # SUROM takes the outer PRG bank from CHR A16. Both 4 KiB
            # windows here select the same physical half of the CHR RAM.
            check(m, 1, 0, [54, 55, 62, 63], [0x58, 0, 0, 0] * 2, 1, surom=True)
            check(m, 2, 1, [34, 35, 62, 63], ram, 1)
            check(m, 3, 0, [0, 1, 2, 3], list(range(24, 32)), 0)
            check(m, 3, 4, [0, 1, 2, 3], list(range(8, 16)), 0)
            for flags, mirror in [(1, 0), (2, 4)]:
                check(m, 4, flags, [14, 10, 9, 15], [16, 17, 18, 19, 12, 13, 14, 15], mirror)
            check(m, 7, 0, [12, 13, 14, 15], ram, 3)
            print(f"PASS {m.library}: MMC1, UxROM, CNROM, MMC3 IRQ, AxROM and PRG-RAM", flush=True)
            if args.mmc3_tests:
                mmc3_tests(m, args.mmc3_tests)


if __name__ == "__main__":
    main(test)
