const std = @import("std");
const core = @import("core.zig");

pub fn pattern(memory: *const [16384]u8, base: usize, x: usize, y: usize) u8 {
    const shift: u3 = @intCast(7 - x);
    return ((memory[base + y] >> shift) & 1) | (((memory[base + y + 8] >> shift) & 1) << 1);
}

// Four logical nametables, including cartridge mirroring, reconstructed from
// one read-only PPU address-space snapshot. Scroll/sprites belong to the game view.
pub fn nametablePixel(memory: *const [16384]u8, control: u8, mask: u8, x: usize, y: usize) u32 {
    const table = (y / 240) * 2 + x / 256;
    const px = x % 256;
    const py = y % 240;
    const address = 0x2000 + table * 1024;
    const tile = memory[address + (py / 8) * 32 + px / 8];
    const base = @as(usize, control & 0x10) * 256 + @as(usize, tile) * 16;
    const pixel = pattern(memory, base, px % 8, py % 8);
    const attribute = memory[address + 960 + (py / 32) * 8 + px / 32];
    const shift: u3 = @intCast(((py % 32) / 16 * 2 + (px % 32) / 16) * 2);
    const palette: usize = (attribute >> shift) & 3;
    const index = if (pixel == 0) 0 else palette * 4 + pixel;
    const color = memory[0x3f00 + index] & (if (mask & 1 != 0) @as(u8, 0x30) else 0x3f);
    return core.rgba(@as(u16, color) | (@as(u16, mask >> 5) << 6));
}

test "planar pixels, attributes, universal background and pattern bank" {
    var memory: [16384]u8 = @splat(0);
    memory[0] = 0x80;
    memory[8] = 0x40;
    try std.testing.expectEqual(@as(u8, 1), pattern(&memory, 0, 0, 0));
    try std.testing.expectEqual(@as(u8, 2), pattern(&memory, 0, 1, 0));
    memory[0x3f00] = 0x0f;
    memory[0x3f09] = 0x21;
    memory[0x23c0] = 2;
    try std.testing.expectEqual(core.rgba(0x21), nametablePixel(&memory, 0, 0, 0, 0));
    try std.testing.expectEqual(core.rgba(0x0f), nametablePixel(&memory, 0, 0, 2, 0));
    try std.testing.expectEqual(core.rgba(0x0f), nametablePixel(&memory, 0x10, 0, 0, 0));
    memory[0x1000] = 0x80;
    try std.testing.expectEqual(core.rgba(0x20 | 64), nametablePixel(&memory, 0x10, 0x21, 0, 0));
}
