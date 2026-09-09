"""Execute the real cc65 ROM on the same RTL model used by the desktop app."""
import ctypes as c
import json
import os
from pathlib import Path
import struct
import zlib

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / "generated/bootrom"
HOST = "windows-x64" if os.name == "nt" else "linux-x64"
BIN = ROOT / "build/native" / HOST / "app/bin"


class Event(c.Structure):
    _fields_ = [("cycle", c.c_uint64), ("address", c.c_uint16),
                ("data", c.c_uint8), ("reserved", c.c_uint8 * 5)]


class Batch(c.Structure):
    _fields_ = [("cycles", c.c_uint64), ("state", c.c_uint64),
                *[(n, c.c_uint32) for n in ("dots", "frames", "nmis", "samples_count", "events_count")],
                ("pc", c.c_uint16), ("complete", c.c_uint8), ("jammed", c.c_uint8),
                ("samples", c.c_uint32 * 64), ("events", Event * 2048)]


class Snapshot(c.Structure):
    _fields_ = [("cycles", c.c_uint64), ("state", c.c_uint64), ("ppu", c.c_uint64),
                ("frames", c.c_uint32), ("nmis", c.c_uint32), ("pc", c.c_uint16),
                ("jammed", c.c_uint8), ("vertical", c.c_uint8), ("vram", c.c_uint8 * 16384)]


def png(path, rgb):
    def chunk(kind, data):
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))
    scanlines = b"".join(b"\0" + rgb[y*256*3:(y+1)*256*3] for y in range(240))
    path.write_bytes(b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", 256, 240, 8, 2, 0, 0, 0)) +
                     chunk(b"IDAT", zlib.compress(scanlines)) + chunk(b"IEND", b""))


def main():
    directory_handle = os.add_dll_directory(str(BIN)) if os.name == "nt" else None
    library = BIN / ("famisoc_model.dll" if os.name == "nt" else "libfamisoc_model.so")
    if not library.exists():
        raise RuntimeError("Build the native model first: mise run native:build")
    dll = c.CDLL(str(library))
    dll.fami_abi.restype = c.c_uint32
    assert dll.fami_abi() == 1
    dll.fami_create.restype = c.c_void_p
    dll.fami_destroy.argtypes = [c.c_void_p]
    dll.fami_load.argtypes = [c.c_void_p, c.c_void_p, c.c_uint32, c.c_void_p, c.c_uint32]
    dll.fami_reset.argtypes = [c.c_void_p]
    dll.fami_set_buttons.argtypes = [c.c_void_p, c.c_uint8, c.c_uint8]
    dll.fami_run.argtypes = [c.c_void_p, c.c_uint32, c.c_void_p, c.POINTER(Batch)]
    dll.fami_snapshot.argtypes = [c.c_void_p, c.POINTER(Snapshot)]
    image = (OUT / "boot.nes").read_bytes()
    assert len(image) == 24592 and image[:16] == b"NES\x1a\x01\x01" + bytes(10)
    prg = (c.c_uint8 * 16384).from_buffer_copy(image[16:16400])
    chars = image[16400:]
    chr_data = (c.c_uint8 * 8192).from_buffer_copy(chars)
    pixels = (c.c_uint16 * 61440)()
    batch = Batch()
    snapshot = Snapshot()
    model = dll.fami_create()
    assert model

    def frames(count):
        target = batch.frames + count
        for _ in range(count * 24 + 64):
            assert dll.fami_run(model, 4096, pixels, c.byref(batch)) == 0
            assert not batch.jammed, f"CPU jammed at ${batch.pc:04x}"
            if batch.frames >= target:
                assert dll.fami_snapshot(model, c.byref(snapshot)) == 0
                return
        raise AssertionError("CPU/PPU stopped advancing")

    def row(y):
        return bytes(snapshot.vram[0x2002+y*32:0x2002+y*32+28]).decode("ascii").rstrip()

    def press(mask):
        assert dll.fami_set_buttons(model, mask, 0) == 0
        frames(6)
        assert dll.fami_set_buttons(model, 0, 0) == 0
        frames(3)

    try:
        assert dll.fami_load(model, prg, 16384, chr_data, 0) == 0
        frames(40)
        assert row(3) == "FAMISOC"
        assert row(7) == "> SYSTEM SETTINGS"
        assert row(15) == ""
        assert snapshot.nmis >= 25
        rgb = bytearray()
        # Independently rasterize the font/nametable and compare every PPU pixel.
        for y in range(240):
            for x in range(256):
                tile = snapshot.vram[0x2000 + (y // 8) * 32 + x // 8]
                bit = (chars[tile * 16 + y % 8] >> (7 - x % 8)) & 1
                expected = 0x30 if bit else 0x0f
                actual = pixels[y * 256 + x]
                assert actual == expected, f"PPU pixel ({x},{y}): {actual:03x} != {expected:02x}"
                rgb.extend(b"\xff\xfe\xff" if bit else b"\0\0\0")
        png(OUT / "boot-preview.png", bytes(rgb))
        press(0x01)
        assert row(15) == "CONFIG DEVICE NOT INSTALLED"
        press(0x20)
        assert row(9) == "> BOOT FROM SD CARD"
        press(0x01)
        assert row(15) == "SD LOADER NOT INSTALLED"
        press(0x20)
        assert row(11) == "> ABOUT"
        press(0x08)
        assert row(15) == "FAMISOC BOOT ROM"
        press(0x02)
        assert row(15) == ""
        press(0x20)
        assert row(7) == "> SYSTEM SETTINGS"
        press(0x10)
        assert row(11) == "> ABOUT"
        # Holding a key produces one edge, not repeated menu transitions.
        assert dll.fami_set_buttons(model, 0x20, 0) == 0
        frames(25)
        assert row(7) == "> SYSTEM SETTINGS"
        # The second controller must not operate the first controller's menu.
        assert dll.fami_set_buttons(model, 0, 0x20) == 0
        frames(10)
        assert row(7) == "> SYSTEM SETTINGS"
        assert dll.fami_reset(model) == 0
        batch.frames = 0
        frames(40)
        assert row(7) == "> SYSTEM SETTINGS"
        assert row(15) == ""
        report = {"image_bytes": len(image), "pixel_checks": 61440, "input_and_reset": "passed",
                  "preview": "generated/bootrom/boot-preview.png"}
        (OUT / "test-report.json").write_text(json.dumps(report, indent=2) + "\n")
        print(json.dumps(report))
    finally:
        dll.fami_destroy(model)
        if directory_handle:
            directory_handle.close()


if __name__ == "__main__":
    main()
