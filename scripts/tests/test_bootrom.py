"""Exact ROM page packing, including physical padding and generated address maps."""
from pathlib import Path
import re
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from bootrom import pack_rom_pages, packed_rom_module


class BootRomPackingTests(unittest.TestCase):
    def test_repeated_pages_keep_every_logical_address(self):
        first = bytes(range(256)) * 4
        second = bytes(reversed(range(256))) * 4
        original = first + second + first + second
        packed, mapping = pack_rom_pages(original)
        self.assertEqual(packed, first + second)
        self.assertEqual(mapping, (0, 1, 0, 1))

    def test_all_unique_pages_are_not_discarded(self):
        pages = [bytes([index]) * 1024 for index in range(16)]
        original = b"".join(pages)
        packed, mapping = pack_rom_pages(original)
        self.assertEqual(packed, original)
        self.assertEqual(mapping, tuple(range(16)))

    def test_power_of_two_padding_is_not_a_logical_page(self):
        first, second, third = (bytes([value]) * 1024 for value in (0x81, 0x42, 0x24))
        packed, mapping = pack_rom_pages(first + second + third + second)
        self.assertEqual(packed, first + second + third + bytes(1024))
        self.assertEqual(mapping, (0, 1, 2, 1))
        self.assertEqual(len(packed), 4096)

    def test_single_unique_page_has_no_zero_width_selector(self):
        page = bytes(range(256)) * 4
        packed, rtl = packed_rom_module("chr", page * 8, 13)
        self.assertEqual(packed, page)
        self.assertIn("rom [0:1023]", rtl)
        self.assertIn("always @(posedge clock) data <= rom[address[9:0]];", rtl)
        self.assertNotIn("[-1:", rtl)

    def test_generated_mapping_reconstructs_every_prg_and_chr_byte(self):
        pages = [bytes((offset + page * 37) % 256 for offset in range(1024))
                 for page in range(3)]
        for name, width in (("prg", 14), ("chr", 13)):
            with self.subTest(name=name):
                original = b"".join(pages[logical % 3] for logical in range(1 << (width - 10)))
                packed, rtl = packed_rom_module(name, original, width)
                emitted_map = dict((int(logical), int(physical)) for logical, physical in
                                   re.findall(r"\d+'d(\d+): physical_page = \d+'d(\d+);", rtl))
                self.assertEqual(set(emitted_map), set(range(len(original) // 1024)))
                reconstructed = bytes(packed[emitted_map[address // 1024] * 1024 + address % 1024]
                                      for address in range(len(original)))
                self.assertEqual(reconstructed, original)
                self.assertIn(f"module ax4010_boot_{name}", rtl)
                self.assertIn(f"input wire [{width - 1}:0] address", rtl)
                self.assertIn('(* ramstyle = "M9K" *)', rtl)
                self.assertIn(f'$readmemh("../../../generated/bootrom/boot.{name}.packed.hex", rom);', rtl)
                self.assertIn("always @(posedge clock) data <= rom[{physical_page, address[9:0]}];", rtl)

    def test_incomplete_or_mismatched_images_are_rejected(self):
        for data in (b"", bytes(1023), bytes(1025)):
            with self.subTest(size=len(data)), self.assertRaises(ValueError):
                pack_rom_pages(data)
        with self.assertRaises(ValueError):
            packed_rom_module("prg", bytes(8192), 14)


if __name__ == "__main__":
    unittest.main()
