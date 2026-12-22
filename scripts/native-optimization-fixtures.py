"""Generate deterministic NROM fixtures with overlapping/flipped sprites and CPU work.

Usage: python scripts/native-optimization-fixtures.py OUTPUT_DIRECTORY
Capture with a preserved pre-change simulator before comparing an optimized model.
"""
import pathlib
import sys


class Program:
    def __init__(self):
        self.data = bytearray()
        self.labels = {}
        self.fixups = []

    def emit(self, *values):
        self.data.extend(values)

    def label(self, name):
        self.labels[name] = 0x8000 + len(self.data)

    def address(self, opcode, address):
        self.emit(opcode, address & 255, address >> 8)

    def reference(self, opcode, label, relative=False):
        self.emit(opcode)
        self.fixups.append((len(self.data), label, relative))
        self.emit(*([0] if relative else [0, 0]))

    def write(self, address, value):
        self.emit(0xa9, value)
        self.address(0x8d, address)

    def resolve(self):
        for offset, label, relative in self.fixups:
            value = self.labels[label]
            if relative:
                value -= 0x8000 + offset + 1
                assert -128 <= value < 128
                self.data[offset] = value & 255
            else:
                self.data[offset:offset + 2] = value.to_bytes(2, 'little')


def fixture(tall, vertical):
    p = Program()
    p.label('reset')
    p.emit(0x78, 0xd8, 0xa2, 0xff, 0x9a)  # SEI, CLD, LDX, TXS
    p.address(0x2c, 0x2002)  # Clear any initial VBlank, then wait for PPU warm-up.
    for _ in range(2):
        p.emit(0x2c, 2, 0x20, 0x10, 0xfb)  # BIT $2002, BPL -5
    p.write(0x2000, 0)
    p.write(0x2001, 0)
    p.address(0xad, 0x2002)
    p.write(0x2006, 0x3f)
    p.write(0x2006, 0)
    p.emit(0xa2, 0)
    p.label('palette_loop')
    p.reference(0xbd, 'palette')
    p.address(0x8d, 0x2007)
    p.emit(0xe8, 0xe0, 32)
    p.reference(0xd0, 'palette_loop', True)
    for table in (0x20, 0x24):
        p.write(0x2006, table)
        p.write(0x2006, 0)
        p.emit(0xa0, 4, 0xa2, 0)
        name = f'nametable_{table}'
        p.label(name)
        p.emit(0x8a, 0x29, 3, 0x09, 1 if table == 0x20 else 4)
        p.address(0x8d, 0x2007)
        p.emit(0xe8)
        p.reference(0xd0, name, True)
        p.emit(0x88)
        p.reference(0xd0, name, True)
    p.emit(0xa2, 0)
    p.label('oam_loop')
    p.reference(0xbd, 'oam')
    p.address(0x9d, 0x0200)
    p.emit(0xe8)
    p.reference(0xd0, 'oam_loop', True)
    p.write(0x2003, 0)
    p.write(0x4014, 2)
    p.write(0x4015, 1)
    p.write(0x4000, 0xbf)
    p.write(0x4002, 0xfd)
    p.write(0x4003, 8)
    p.write(0x2005, 0)
    p.write(0x2005, 0)
    p.write(0x2000, 0xa0 if tall else 0x88)
    p.write(0x2001, 0x1e)
    p.label('work')
    p.emit(0x18, 0xa5, 0x10, 0x69, 3, 0x49, 0xaa, 0x29, 0x7f, 0x85, 0x10,
           0xaa, 0xe8, 0x86, 0x11, 0xa5, 0x11, 0x2a, 0x48, 0x68, 0xe9, 1,
           0x85, 0x12, 0xe6, 0x13, 0xc6, 0x14, 0xa4, 0x13, 0x98, 0xc5, 0x10)
    p.reference(0xd0, 'skip', True)
    p.emit(0xea)
    p.label('skip')
    p.reference(0x4c, 'work')
    p.label('nmi')
    p.emit(0x48, 0x8a, 0x48, 0x98, 0x48)
    p.address(0xee, 0x0203)  # Move sprite zero each frame.
    p.address(0xad, 0x0203)
    p.address(0x8d, 0x4002)
    p.write(0x2003, 0)
    p.write(0x4014, 2)
    p.emit(0xe6, 0x15, 0xa5, 0x15, 0x29, 1)
    p.reference(0xf0, 'normal', True)
    p.emit(0xa9, 0x3f)  # Alternate emphasis and greyscale.
    p.reference(0x4c, 'mask')
    p.label('normal')
    p.emit(0xa9, 0x1e)
    p.label('mask')
    p.address(0x8d, 0x2001)
    p.write(0x2006, 0x3f)
    p.write(0x2006, 0x11)
    p.emit(0xa5, 0x15, 0x29, 15, 0x09, 0x20)
    p.address(0x8d, 0x2007)
    p.write(0x2005, 0)
    p.write(0x2005, 0)
    p.emit(0x68, 0xa8, 0x68, 0xaa, 0x68, 0x40)
    p.label('irq')
    p.emit(0x40)
    p.label('palette')
    p.emit(*(0x0f if i % 4 == 0 else (i * 7) % 64 for i in range(32)))
    p.label('oam')
    for i in range(64):
        # Ten sprites per row exercise overflow; overlapping X tests priority.
        attribute = (i & 3) | ((i & 4) << 3) | ((i & 8) << 3) | ((i & 16) << 3)
        p.emit(15 + (i // 10) * 28, i % 32, attribute, 8 + (i % 10) * 6)
    p.resolve()
    banks = 2 if tall else 1
    prg = bytearray([0xea]) * (banks * 16384)
    assert len(p.data) < len(prg) - 6
    prg[:len(p.data)] = p.data
    for offset, label in ((-6, 'nmi'), (-4, 'reset'), (-2, 'irq')):
        address = p.labels[label]
        prg[len(prg) + offset:len(prg) + offset + 2] = address.to_bytes(2, 'little')
    chr_data = bytearray(8192)
    for tile in range(512):
        for y in range(8):
            shift = (tile + y) % 8
            chr_data[tile * 16 + y] = ((0x81 << shift) | (0x81 >> (8 - shift))) & 255
            chr_data[tile * 16 + y + 8] = (0x24 ^ (tile * 13 + y * 7)) & 255
    header = bytes([0x4e, 0x45, 0x53, 0x1a, banks, 1, int(vertical), 8]) + bytes(8)
    return header + prg + chr_data


if __name__ == '__main__':
    directory = pathlib.Path(sys.argv[1])
    directory.mkdir(parents=True, exist_ok=True)
    for tall in (False, True):
        for vertical in (False, True):
            name = f"sprites-{'8x16' if tall else '8x8'}-{'v' if vertical else 'h'}.nes"
            (directory / name).write_bytes(fixture(tall, vertical))
