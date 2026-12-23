const std = @import("std");
test {
    _ = @import("options.zig");
    _ = @import("vram.zig");
    _ = @import("battery.zig");
}
pub const width = 256;
pub const height = 240;
pub const pixels = width * height;
pub const dot_hz: f64 = 48000.0 * 13125.0 / 352.0 * 3.0;
pub const Rom = struct {
    pub const max_size = 16 + 512 * 1024 + 256 * 1024;

    prg: []const u8,
    prg_ram_size: u32,
    chr: []const u8,
    mapper: u8,
    flags: u8,
    battery: bool,
    crc: u32,

    // Bank selectors are masked by the installed address lines.
    fn validateSize(mapper: u8, prg: u8, chr: u8) !void {
        if (prg == 0 or !std.math.isPowerOfTwo(prg) or (chr != 0 and !std.math.isPowerOfTwo(chr))) return error.UnsupportedSize;
        const valid = switch (mapper) {
            0 => prg <= 2 and chr <= 1,
            1 => prg >= 2 and ((prg <= 16 and chr <= 16) or (prg == 32 and chr == 0)),
            2 => prg >= 2 and prg <= 32 and chr <= 1,
            3 => prg <= 2 and chr >= 1 and chr <= 32,
            4 => prg >= 2 and prg <= 32 and chr <= 32,
            7 => prg >= 2 and prg <= 16 and chr <= 1,
            else => return error.UnsupportedMapper,
        };
        if (!valid) return error.UnsupportedSize;
    }

    pub fn parse(bytes: []const u8) !Rom {
        if (bytes.len < 16 or !std.mem.eql(u8, bytes[0..4], "NES\x1a")) return error.InvalidHeader;
        const h = bytes[0..16];
        const nes2 = h[7] & 12 == 8;
        if (!nes2 and h[7] & 12 != 0) return error.UnsupportedHeader;
        const mapper = (h[6] >> 4) | (h[7] & 0xf0);
        const submapper = if (nes2) h[8] >> 4 else 0;
        if (nes2 and h[8] & 15 != 0) return error.UnsupportedMapper;
        if (submapper != 0 and (submapper > 2 or (mapper != 2 and mapper != 3 and mapper != 7))) return error.UnsupportedMapper;
        const four_screen = h[6] & 8 != 0;
        const battery = h[6] & 2 != 0;
        if (h[7] & 3 != 0 or h[6] & 4 != 0 or (four_screen and mapper != 4)) return error.UnsupportedBoard;
        if ((nes2 and h[12] & 3 != 0) or (!nes2 and h[9] & 1 != 0)) return error.OnlyNtsc;
        try validateSize(mapper, h[4], h[5]);
        // NES 2.0 explicitly declares volatile CHR-RAM (shift 7 = 8 KiB).
        // Legacy iNES infers it from a missing CHR-ROM bank.
        if (nes2 and (h[9] != 0 or h[11] != (if (h[5] == 0) @as(u8, 7) else 0) or h[14] != 0)) return error.UnsupportedSize;
        // Only one physical PRG RAM chip is supported. NES 2.0 describes
        // volatile and battery-backed RAM in separate nibbles.
        const ram: u32 = if (nes2) blk: {
            if (battery != (h[10] >> 4 != 0) or (battery and h[10] & 15 != 0)) return error.UnsupportedRam;
            const shift = if (battery) h[10] >> 4 else h[10];
            break :blk switch (shift) {
                0 => 0,
                5...7 => @as(u32, 64) << @intCast(shift),
                else => return error.UnsupportedRam,
            };
        } else switch (h[8]) {
            0 => if (battery or mapper == 1 or mapper == 4) 8192 else 0,
            1 => 8192,
            else => return error.UnsupportedRam,
        };
        const size = @as(usize, h[4]) * 16384;
        if (bytes.len != 16 + size + @as(usize, h[5]) * 8192) return error.InvalidLength;
        return .{
            .prg = bytes[16 .. 16 + size],
            .prg_ram_size = ram,
            .chr = bytes[16 + size ..],
            .mapper = mapper,
            .flags = (h[6] & 1) | (@as(u8, @intFromBool(four_screen)) << 1) | (@as(u8, @intFromBool(submapper == 2)) << 2),
            .battery = battery,
            .crc = std.hash.Crc32.hash(bytes[16..]),
        };
    }
};
pub const Pcm = struct {
    previous: f64 = 0,
    dc: f64 = 0,
    pub fn sample(self: *Pcm, record: u32) !i16 {
        const n = record >> 26;
        if (n == 0) return error.InvalidSample;
        const input = @as(f64, @floatFromInt(record & 0x3ffffff)) / @as(f64, @floatFromInt(n));
        self.dc = input - self.previous + @exp(-2.0 * std.math.pi * 90.0 / 48000.0) * self.dc;
        self.previous = input;
        // Java Math.round ties towards positive infinity, including negatives.
        return @intFromFloat(@max(-32768.0, @min(32767.0, @floor(self.dc + 0.5))));
    }
};
const palette = [_]u32{
    0x666666, 0x002a88, 0x1412a7, 0x3b00a4, 0x5c007e, 0x6e0040, 0x6c0600, 0x561d00,
    0x333500, 0x0b4800, 0x005200, 0x004f08, 0x00404d, 0,        0,        0,
    0xadadad, 0x155fd9, 0x4240ff, 0x7527fe, 0xa01acc, 0xb71e7b, 0xb53120, 0x994e00,
    0x6b6d00, 0x388700, 0x0c9300, 0x008f32, 0x007c8d, 0,        0,        0,
    0xfffeff, 0x64b0ff, 0x9290ff, 0xc676ff, 0xf36aff, 0xfe6ecc, 0xfe8170, 0xea9e22,
    0xbcbe00, 0x88d800, 0x5ce430, 0x45e082, 0x48cdde, 0x4f4f4f, 0,        0,
    0xfffeff, 0xc0dfff, 0xd3d2ff, 0xe8c8ff, 0xfbc2ff, 0xfec4ea, 0xfeccc5, 0xf7d8a5,
    0xe4e594, 0xcfef96, 0xbdf4ab, 0xb3f3cc, 0xb5ebf2, 0xb8b8b8, 0,        0,
};
pub fn rgba(pixel: u16) u32 {
    const rgb = palette[pixel & 63];
    var r = rgb >> 16;
    var g = (rgb >> 8) & 255;
    var b = rgb & 255;
    if (pixel & 64 != 0) {
        g = g * 3 / 4;
        b = b * 3 / 4;
    }
    if (pixel & 128 != 0) {
        r = r * 3 / 4;
        b = b * 3 / 4;
    }
    if (pixel & 256 != 0) {
        r = r * 3 / 4;
        g = g * 3 / 4;
    }
    return 0xff000000 | (b << 16) | (g << 8) | r; // RGBA bytes on supported little endian hosts
}
pub const Viewport = struct {
    x: i32,
    y: i32,
    w: i32,
    h: i32,
    pub fn fit(w: i32, h: i32, menu: i32) Viewport {
        const available = @max(0, h - menu);
        if (w <= 0 or available <= 0) return .{ .x = 0, .y = menu, .w = 0, .h = 0 };
        const ratio = @min(@as(f64, @floatFromInt(w)) / 256.0, @as(f64, @floatFromInt(available)) / 240.0);
        const scale = if (ratio >= 1) @floor(ratio) else ratio;
        const vw: i32 = @max(1, @as(i32, @intFromFloat(256 * scale)));
        const vh: i32 = @max(1, @as(i32, @intFromFloat(240 * scale)));
        return .{ .x = @divTrunc(w - vw, 2), .y = menu + @divTrunc(available - vh, 2), .w = vw, .h = vh };
    }
};
// Clear a possible power-on VBlank, then wait for two fresh VBlanks so the
// 2C02 accepts register writes. Keep in sync with AudioTestRom.startup.
const startup = [_]u8{
    0x78, 0xd8, 0xa2, 0xff, 0x9a, // SEI, CLD, LDX #$ff, TXS
    0x2c, 2, 0x20, // BIT $2002
    0x2c, 2, 0x20, 0x10, 0xfb, // BIT $2002, BPL -5
    0x2c, 2, 0x20, 0x10, 0xfb,
};
pub const fixture_loop_offset = startup.len + 5;

pub fn fixture(allocator: std.mem.Allocator, banks: u8, vertical: bool) ![]u8 {
    const bytes = try allocator.alloc(u8, 16 + @as(usize, banks) * 16384 + 8192);
    @memset(bytes, 0);
    @memcpy(bytes[0..8], &[_]u8{ 0x4e, 0x45, 0x53, 0x1a, banks, 1, @intFromBool(vertical), 8 });
    const page: u8 = if (banks == 1) 0xc0 else 0x80;
    @memcpy(bytes[16..][0..startup.len], &startup);
    @memcpy(bytes[16 + startup.len ..][0..8], &[_]u8{ 0xa9, 0x80, 0x8d, 0, 0x20, 0x4c, fixture_loop_offset, page });
    const nmi = [_]u8{ 0x48, 0xa9, 1, 0x8d, 0x15, 0x40, 0xa9, 0xbf, 0x8d, 0, 0x40, 0xa9, 8, 0x8d, 1, 0x40, 0xa9, 0xfd, 0x8d, 2, 0x40, 0xa9, 8, 0x8d, 3, 0x40, 0x68, 0x40 };
    @memcpy(bytes[272..][0..nmi.len], &nmi);
    const vectors = 16 + @as(usize, banks) * 16384 - 6;
    @memcpy(bytes[vectors..][0..6], &[_]u8{ 0, page + 1, 0, page, 0, page + 1 });
    return bytes;
}
pub fn graphicsFixture(allocator: std.mem.Allocator, banks: u8, vertical: bool) ![]u8 {
    const bytes = try fixture(allocator, banks, vertical);
    var index: usize = 16 + startup.len;
    const writes = [_][2]u16{
        .{ 0x2000, 0 },    .{ 0x2001, 0 }, // read PPUSTATUS follows these writes
        .{ 0x2006, 0x3f }, .{ 0x2006, 0 },
        .{ 0x2007, 0x0f }, .{ 0x2007, 1 },
        .{ 0x2007, 0x21 }, .{ 0x2007, 0x30 },
        .{ 0x2006, 0x20 }, .{ 0x2006, 0 },
        .{ 0x2007, 1 },    .{ 0x2006, 0x24 },
        .{ 0x2006, 0 },    .{ 0x2007, 2 },
        .{ 0x2005, 0 },    .{ 0x2005, 0 },
        .{ 0x2000, 0x80 }, .{ 0x2001, 0x0a },
    };
    for (writes, 0..) |w, i| {
        if (i == 2) {
            @memcpy(bytes[index..][0..3], &[_]u8{ 0xad, 2, 0x20 });
            index += 3;
        }
        @memcpy(bytes[index..][0..5], &[_]u8{ 0xa9, @intCast(w[1]), 0x8d, @truncate(w[0]), @intCast(w[0] >> 8) });
        index += 5;
    }
    const loop: u16 = @as(u16, if (banks == 1) 0xc000 else 0x8000) + @as(u16, @intCast(index - 16));
    @memcpy(bytes[index..][0..3], &[_]u8{ 0x4c, @truncate(loop), @intCast(loop >> 8) });
    const chr = 16 + @as(usize, banks) * 16384;
    for (0..8) |y| {
        bytes[chr + y] = 0xaa;
        bytes[chr + 24 + y] = 0xff;
        bytes[chr + 32 + y] = 0xff;
        bytes[chr + 40 + y] = 0xff;
    }
    return bytes;
}
test "strict ROM formats and unsupported headers" {
    for (1..3) |banks| {
        for ([_]bool{ false, true }) |vertical| {
            const bytes = try fixture(std.testing.allocator, @intCast(banks), vertical);
            defer std.testing.allocator.free(bytes);
            const rom = try Rom.parse(bytes);
            try std.testing.expectEqual(@intFromBool(vertical), rom.flags);
            try std.testing.expectEqual(banks * 16384, rom.prg.len);
            try std.testing.expectError(error.InvalidLength, Rom.parse(bytes[0 .. bytes.len - 1]));
            bytes[6] |= 0x50;
            try std.testing.expectError(error.UnsupportedMapper, Rom.parse(bytes));
        }
    }
    try std.testing.expectError(error.InvalidHeader, Rom.parse(""));
}
test "PCM and emphasis compatibility" {
    var pcm: Pcm = .{};
    try std.testing.expectEqual(@as(i16, 1000), try pcm.sample((1 << 26) | 1000));
    try std.testing.expect((try pcm.sample((1 << 26) | 1000)) < 1000);
    try std.testing.expectError(error.InvalidSample, pcm.sample(0));
    try std.testing.expectEqual(@as(u32, 0xff666666), rgba(0));
    try std.testing.expectEqual(@as(u32, 0xff4c4c66), rgba(64));
}
test "unsupported cartridge features fail before creating a model" {
    const bytes = try fixture(std.testing.allocator, 1, false);
    defer std.testing.allocator.free(bytes);
    const cases = [_]struct { index: usize, value: u8, err: anyerror }{
        .{ .index = 6, .value = 2, .err = error.UnsupportedRam },
        .{ .index = 6, .value = 4, .err = error.UnsupportedBoard },
        .{ .index = 6, .value = 8, .err = error.UnsupportedBoard },
        .{ .index = 7, .value = 9, .err = error.UnsupportedBoard },
        .{ .index = 7, .value = 4, .err = error.UnsupportedHeader },
        .{ .index = 8, .value = 1, .err = error.UnsupportedMapper },
        .{ .index = 9, .value = 1, .err = error.UnsupportedSize },
        .{ .index = 10, .value = 1, .err = error.UnsupportedRam },
        .{ .index = 10, .value = 0x70, .err = error.UnsupportedRam },
        .{ .index = 11, .value = 1, .err = error.UnsupportedSize },
        .{ .index = 12, .value = 1, .err = error.OnlyNtsc },
        .{ .index = 14, .value = 1, .err = error.UnsupportedSize },
        .{ .index = 5, .value = 0, .err = error.UnsupportedSize },
    };
    for (cases) |case| {
        const saved = bytes[case.index];
        bytes[case.index] = case.value;
        try std.testing.expectError(case.err, Rom.parse(bytes));
        bytes[case.index] = saved;
    }
    bytes[7] = 0;
    _ = try Rom.parse(bytes); // iNES and NES 2.0 have different RAM/timing fields.
    bytes[8] = 2;
    try std.testing.expectError(error.UnsupportedRam, Rom.parse(bytes));
    bytes[8] = 0;
    bytes[9] = 1;
    try std.testing.expectError(error.OnlyNtsc, Rom.parse(bytes));
}
test "NROM cartridge RAM and exact CHR payload length" {
    const bytes = try fixture(std.testing.allocator, 1, false);
    defer std.testing.allocator.free(bytes);
    try std.testing.expectEqual(0, (try Rom.parse(bytes)).prg_ram_size);
    bytes[5] = 0;
    bytes[11] = 7;
    try std.testing.expectError(error.InvalidLength, Rom.parse(bytes));
    const no_chr = bytes[0 .. 16 + 16384];
    for ([_]u8{ 5, 6, 7 }, [_]u32{ 2048, 4096, 8192 }) |shift, size| {
        bytes[10] = shift;
        const rom = try Rom.parse(no_chr);
        try std.testing.expectEqual(size, rom.prg_ram_size);
        try std.testing.expectEqual(0, rom.chr.len);
    }
    bytes[7] = 0;
    bytes[8] = 1;
    bytes[10] = 0;
    bytes[11] = 0;
    const legacy = try Rom.parse(no_chr);
    try std.testing.expectEqual(8192, legacy.prg_ram_size);
    try std.testing.expectEqual(0, legacy.chr.len);
}
test "banked iNES and NES 2.0 boards" {
    const bytes = try std.testing.allocator.alloc(u8, Rom.max_size);
    defer std.testing.allocator.free(bytes);
    @memset(bytes, 0);
    @memcpy(bytes[0..4], "NES\x1a");
    for ([_]u8{ 1, 2, 3, 4, 7 }, [_]u8{ 32, 32, 2, 32, 16 }, [_]u8{ 0, 0, 32, 32, 0 }) |mapper, prg, chr| {
        bytes[4] = prg;
        bytes[5] = chr;
        bytes[6] = mapper << 4;
        bytes[7] = 0;
        bytes[8] = 0;
        const image = bytes[0 .. 16 + @as(usize, prg) * 16384 + @as(usize, chr) * 8192];
        const rom = try Rom.parse(image);
        try std.testing.expectEqual(mapper, rom.mapper);
        try std.testing.expectEqual(@as(u32, if (mapper == 1 or mapper == 4) 8192 else 0), rom.prg_ram_size);
        try std.testing.expectEqual(0, rom.flags);
        bytes[7] = 8;
        bytes[11] = if (chr == 0) 7 else 0;
        if (mapper == 1 or mapper == 4) {
            bytes[6] |= if (mapper == 4) @as(u8, 10) else 2;
            bytes[10] = 0x70;
            const battery = try Rom.parse(image);
            try std.testing.expect(battery.battery and battery.prg_ram_size == 8192);
            try std.testing.expectEqual(@as(u8, if (mapper == 4) 2 else 0), battery.flags);
            bytes[10] = 0x77;
            try std.testing.expectError(error.UnsupportedRam, Rom.parse(image));
            bytes[10] = 0;
        } else {
            bytes[8] = 0x10;
            try std.testing.expectEqual(0, (try Rom.parse(image)).flags);
            bytes[8] = 0x20;
            try std.testing.expectEqual(4, (try Rom.parse(image)).flags);
        }
    }
    try std.testing.expectError(error.UnsupportedSize, Rom.validateSize(1, 32, 1));
    try std.testing.expectError(error.UnsupportedSize, Rom.validateSize(2, 0, 0));
    try std.testing.expectError(error.UnsupportedSize, Rom.validateSize(4, 3, 1));
    try std.testing.expectError(error.UnsupportedSize, Rom.validateSize(7, 32, 0));
}
test "viewport excludes menu and handles small and minimized windows" {
    try std.testing.expectEqual(Viewport{ .x = 194, .y = 142, .w = 512, .h = 480 }, Viewport.fit(900, 732, 32));
    try std.testing.expectEqual(Viewport{ .x = 0, .y = 32, .w = 128, .h = 120 }, Viewport.fit(128, 152, 32));
    try std.testing.expectEqual(@as(i32, 0), Viewport.fit(0, 0, 32).w);
}
