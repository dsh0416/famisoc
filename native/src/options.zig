const std = @import("std");
pub const Options = struct {
    rom: ?[:0]const u8 = null,
    nes: bool = false,
    put_first: bool = false,
    late_strobe: bool = false,
    dmc_reload: bool = false,
    dot_offset: u8 = 0,
    ppu_flags: u8 = 0,
    ane_mask: u8 = 0xee,
    lxa_mask: u8 = 0xee,
    seconds: f64 = 0,
    scale: i32 = 3,
    threads: u32 = 1,
    exit_when_done: bool = false,
    screenshot: ?[:0]const u8 = null,
    headless: bool = false,
    benchmark: bool = false,
    desktop: bool = false,
    warmup: f64 = 2,
    repeats: u32 = 3,
    frames: u64 = 120,
    video_test: bool = false,
    video_smoke: bool = false,
    audio_test: bool = false,
    self_test: bool = false,
    capture: ?[:0]const u8 = null,
    pub fn parse(args: []const [:0]const u8) !Options {
        var o: Options = .{};
        var i: usize = 1;
        while (i < args.len) : (i += 1) {
            const key = args[i];
            if (std.mem.eql(u8, key, "--put-first")) {
                o.put_first = true;
                continue;
            }
            if (std.mem.eql(u8, key, "--late-strobe")) {
                o.late_strobe = true;
                continue;
            }
            if (std.mem.eql(u8, key, "--dmc-reload")) {
                o.dmc_reload = true;
                continue;
            }
            if (std.mem.eql(u8, key, "--exit-when-done")) {
                o.exit_when_done = true;
                continue;
            }
            if (std.mem.eql(u8, key, "--headless")) {
                o.headless = true;
                continue;
            }
            if (std.mem.eql(u8, key, "--benchmark")) {
                o.benchmark = true;
                continue;
            }
            if (std.mem.eql(u8, key, "--desktop")) {
                o.desktop = true;
                continue;
            }
            if (std.mem.eql(u8, key, "--video-test")) {
                o.video_test = true;
                continue;
            }
            if (std.mem.eql(u8, key, "--video-smoke")) {
                o.video_smoke = true;
                continue;
            }
            if (std.mem.eql(u8, key, "--audio-test")) {
                o.audio_test = true;
                continue;
            }
            if (std.mem.eql(u8, key, "--self-test")) {
                o.self_test = true;
                continue;
            }
            i += 1;
            if (i == args.len) return error.MissingArgument;
            const v = args[i];
            if (std.mem.eql(u8, key, "--console")) {
                if (std.mem.eql(u8, v, "nes")) o.nes = true else if (std.mem.eql(u8, v, "famicom")) o.nes = false else return error.InvalidArgument;
            } else if (std.mem.eql(u8, key, "--dot-offset")) {
                o.dot_offset = try std.fmt.parseInt(u8, v, 10);
                if (o.dot_offset > 2) return error.InvalidArgument;
            } else if (std.mem.eql(u8, key, "--ppu-flags")) {
                o.ppu_flags = try std.fmt.parseInt(u8, v, 0);
                if (o.ppu_flags & ~@as(u8, 0xa1) != 0) return error.InvalidArgument;
            } else if (std.mem.eql(u8, key, "--ane-mask")) {
                o.ane_mask = try std.fmt.parseInt(u8, v, 0);
            } else if (std.mem.eql(u8, key, "--lxa-mask")) {
                o.lxa_mask = try std.fmt.parseInt(u8, v, 0);
            } else if (std.mem.eql(u8, key, "--rom")) {
                if (o.rom != null) return error.DuplicateRom;
                o.rom = v;
            } else if (std.mem.eql(u8, key, "--seconds")) o.seconds = try std.fmt.parseFloat(f64, v) else if (std.mem.eql(u8, key, "--scale")) o.scale = try std.fmt.parseInt(i32, v, 10) else if (std.mem.eql(u8, key, "--verilator-threads")) o.threads = try std.fmt.parseInt(u32, v, 10) else if (std.mem.eql(u8, key, "--frames")) o.frames = try std.fmt.parseInt(u64, v, 10) else if (std.mem.eql(u8, key, "--warmup")) o.warmup = try std.fmt.parseFloat(f64, v) else if (std.mem.eql(u8, key, "--repeat")) o.repeats = try std.fmt.parseInt(u32, v, 10) else if (std.mem.eql(u8, key, "--screenshot")) o.screenshot = v else if (std.mem.eql(u8, key, "--capture")) o.capture = v else return error.UnknownArgument;
        }
        if (!std.math.isFinite(o.seconds) or o.seconds < 0 or o.seconds > 120 or o.scale < 1 or o.scale > 8 or o.threads < 1 or o.threads > 8 or o.frames == 0) return error.InvalidArgument;
        if (!std.math.isFinite(o.warmup) or o.warmup < 0 or o.warmup > 120 or o.repeats < 1 or o.repeats > 10) return error.InvalidArgument;
        if (o.exit_when_done and !o.benchmark and (o.rom == null or o.seconds == 0)) return error.ExitRequiresFiniteRom;
        if (o.headless and !o.benchmark and (o.rom == null or o.seconds == 0)) return error.HeadlessRequiresFiniteRom;
        return o;
    }
};

test "console and power-on controls" {
    const o = try Options.parse(&.{ "famisoc", "--console", "nes", "--dot-offset", "2", "--put-first", "--late-strobe", "--dmc-reload", "--ane-mask", "0x55", "--ppu-flags", "0xa1" });
    try std.testing.expectEqual(0xa1, o.ppu_flags);
    try std.testing.expectError(error.InvalidArgument, Options.parse(&.{ "famisoc", "--ppu-flags", "2" }));
    try std.testing.expect(o.nes and o.put_first and o.late_strobe and o.dmc_reload);
    try std.testing.expect(o.dot_offset == 2 and o.ane_mask == 0x55 and o.lxa_mask == 0xee);
    try std.testing.expectError(error.InvalidArgument, Options.parse(&.{ "famisoc", "--console", "pal" }));
    try std.testing.expectError(error.InvalidArgument, Options.parse(&.{ "famisoc", "--dot-offset", "3" }));
}

test "desktop arguments retain bounds and finite-session requirements" {
    const o = try Options.parse(&.{ "famisoc", "--rom", "a b.nes", "--seconds", "1", "--scale", "2", "--exit-when-done" });
    try std.testing.expectEqual(@as(f64, 1), o.seconds);
    try std.testing.expectEqualStrings("a b.nes", o.rom.?);
    for ([_][:0]const u8{ "NaN", "inf", "-1", "121" }) |seconds| {
        try std.testing.expectError(error.InvalidArgument, Options.parse(&.{ "famisoc", "--seconds", seconds }));
    }
    try std.testing.expectError(error.MissingArgument, Options.parse(&.{ "famisoc", "--rom" }));
    try std.testing.expectError(error.DuplicateRom, Options.parse(&.{ "famisoc", "--rom", "a.nes", "--rom", "b.nes" }));
    try std.testing.expectError(error.ExitRequiresFiniteRom, Options.parse(&.{ "famisoc", "--exit-when-done" }));
    try std.testing.expectError(error.HeadlessRequiresFiniteRom, Options.parse(&.{ "famisoc", "--headless" }));
    try std.testing.expectError(error.InvalidArgument, Options.parse(&.{ "famisoc", "--scale", "0" }));
    try std.testing.expectError(error.InvalidArgument, Options.parse(&.{ "famisoc", "--verilator-threads", "9" }));
}
