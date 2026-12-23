const std = @import("std");
const core = @import("core.zig");
const Battery = @import("battery.zig");
pub const c = @cImport({
    @cDefine("SDL_MAIN_HANDLED", "1");
    @cInclude("SDL3/SDL.h");
    @cInclude("SDL3/SDL_main.h");
    @cInclude("model.h");
});
const ui = @import("ui.zig");
const alloc = std.heap.page_allocator;
const Atomic = std.atomic.Value(bool);
pub fn now() f64 {
    return @as(f64, @floatFromInt(c.SDL_GetPerformanceCounter())) / @as(f64, @floatFromInt(c.SDL_GetPerformanceFrequency()));
}
pub fn check(result: bool) !void {
    if (!result) {
        std.debug.print("SDL: {s}\n", .{c.SDL_GetError()});
        return error.SdlFailure;
    }
}
pub fn readFile(path: [:0]const u8) ![]u8 {
    const file = c.SDL_IOFromFile(path, "rb") orelse return error.OpenRomFailed;
    defer _ = c.SDL_CloseIO(file);
    const len = c.SDL_GetIOSize(file);
    if (len < 0 or len > core.Rom.max_size) return error.InvalidRomSize;
    const bytes = try alloc.alloc(u8, @intCast(len));
    errdefer alloc.free(bytes);
    if (c.SDL_ReadIO(file, bytes.ptr, bytes.len) != bytes.len) return error.ReadRomFailed;
    return bytes;
}
pub fn writeFile(path: [:0]const u8, bytes: []const u8) !void {
    const file = c.SDL_IOFromFile(path, "wb") orelse return error.OpenOutputFailed;
    defer _ = c.SDL_CloseIO(file);
    if (c.SDL_WriteIO(file, bytes.ptr, bytes.len) != bytes.len) return error.WriteOutputFailed;
}
pub const Options = @import("options.zig").Options;
pub const Stats = struct {
    dots: u64 = 0,
    samples: u64 = 0,
    events: u64 = 0,
    frames: u64 = 0,
    model_s: f64 = 0,
    pcm_s: f64 = 0,
    frame_s: f64 = 0,
    render_s: f64 = 0,
    wall_s: f64 = 0,
    load_s: f64 = 0,
    underruns: u64 = 0,
    pc: u16 = 0,
    nmis: u32 = 0,
    times: [8192]f64 = @splat(0),
    count: usize = 0,
    pub fn report(self: *Stats, crc: u32) void {
        std.mem.sort(f64, self.times[0..self.count], {}, std.sort.asc(f64));
        const simulated = @as(f64, @floatFromInt(self.dots)) / core.dot_hz;
        std.debug.print("BENCH {{\"rom_crc32\":\"{x:0>8}\",\"threads\":{d},\"sim_s\":{d:.6},\"wall_s\":{d:.6},\"speed\":{d:.4},\"model_s\":{d:.6},\"pcm_s\":{d:.6},\"frame_s\":{d:.6},\"load_s\":{d:.6},\"frames\":{d},\"samples\":{d},\"underruns\":{d},\"frame_p50_ms\":{d:.3},\"frame_p95_ms\":{d:.3},\"render_s\":{d:.6}}}\n", .{
            crc,                                                                     c.fami_threads(),                                                                                     simulated,     self.wall_s, simulated / @max(self.wall_s, 0.000001), self.model_s, self.pcm_s, self.frame_s, self.load_s, self.frames, self.samples, self.underruns,
            if (self.count == 0) @as(f64, 0) else self.times[self.count / 2] * 1000, if (self.count == 0) @as(f64, 0) else self.times[@min(self.count - 1, self.count * 95 / 100)] * 1000, self.render_s,
        });
    }
};
pub const Session = struct {
    model: *c.FamiModel,
    battery: ?Battery = null,
    rom_crc: u32,
    raw: [core.pixels]u16 = @splat(0),
    front: [core.pixels]u32 = @splat(0xff000000),
    back: [core.pixels]u32 = undefined,
    batch: c.FamiBatch = std.mem.zeroes(c.FamiBatch),
    pcm: core.Pcm = .{},
    stats: Stats = .{},
    cancel: Atomic = Atomic.init(false),
    buttons: std.atomic.Value(u8) = std.atomic.Value(u8).init(0),
    progress_dots: std.atomic.Value(u64) = std.atomic.Value(u64).init(0),
    done: Atomic = Atomic.init(false),
    measuring: Atomic = Atomic.init(false),
    reset_requested: Atomic = Atomic.init(false),
    inspect_requested: Atomic = Atomic.init(false),
    snapshot: c.FamiSnapshot = std.mem.zeroes(c.FamiSnapshot),
    snapshot_generation: u64 = 0,
    failed: Atomic = Atomic.init(false),
    failure: ?anyerror = null,
    mutex: *c.SDL_Mutex,
    thread: ?std.Thread = null,
    generation: u64 = 0,
    audio: ?*c.SDL_AudioStream = null,
    seconds: f64 = 0,
    throttle: bool = false,
    warmup: f64 = 0,
    capture: ?[:0]const u8 = null,
    pub fn create(io: std.Io, bytes: []const u8, options: Options, audio: ?*c.SDL_AudioStream) !*Session {
        const rom = try core.Rom.parse(bytes);
        const s = try alloc.create(Session);
        errdefer alloc.destroy(s);
        const model = c.fami_create() orelse return error.ModelCreateFailed;
        errdefer c.fami_destroy(model);
        const mutex = c.SDL_CreateMutex() orelse return error.MutexFailed;
        errdefer c.SDL_DestroyMutex(mutex);
        s.* = .{ .model = model, .rom_crc = rom.crc, .mutex = mutex, .audio = audio, .seconds = options.seconds, .throttle = audio != null, .warmup = if (options.benchmark) options.warmup else 0, .capture = options.capture };
        const started = now();
        const power: c.FamiPowerOn = .{
            .nes = @intFromBool(options.nes),
            .put_first = @intFromBool(options.put_first),
            .dmc_reload = @intFromBool(options.dmc_reload),
            .late_strobe = @intFromBool(options.late_strobe),
            .dot_offset = options.dot_offset,
            .ppu_flags = options.ppu_flags,
            .ane_mask = options.ane_mask,
            .lxa_mask = options.lxa_mask,
        };
        if (c.fami_set_power(model, &power) != 0) return error.InvalidPower;
        const chr = if (rom.chr.len == 0) null else rom.chr.ptr;
        if (c.fami_load_cart(model, rom.prg.ptr, @intCast(rom.prg.len), chr, @intCast(rom.chr.len), rom.mapper, rom.flags, rom.prg_ram_size) != 0) return error.ModelLoadFailed;
        if (rom.battery and !options.benchmark) {
            const save = try Battery.open(.cwd(), io, alloc, options.rom orelse return error.MissingSavePath, rom.prg_ram_size);
            errdefer save.deinit(alloc);
            if (save.present and c.fami_prg_ram(model, save.bytes().ptr, rom.prg_ram_size, 1) != 0) return error.SaveRestoreFailed;
            s.battery = save;
        }
        s.stats.load_s = now() - started;
        return s;
    }
    fn stop(s: *Session) void {
        s.cancel.store(true, .release);
        if (s.thread) |thread| thread.join();
        s.thread = null;
    }
    pub fn flushBattery(s: *Session, io: std.Io) !?[:0]u8 {
        const save = s.battery orelse return null;
        s.stop();
        if (s.failure != null) return null;
        var ram: [8192]u8 = undefined;
        const len = save.bytes().len;
        if (c.fami_prg_ram(s.model, &ram, @intCast(len), 0) != 0) return error.SaveReadFailed;
        const recovery = try save.commit(.cwd(), io, alloc, ram[0..len]);
        if (recovery) |path| std.debug.print("Save changed on disk. Progress saved to {s}\n", .{path});
        return recovery;
    }
    pub fn destroy(s: *Session) void {
        s.stop();
        if (s.battery) |save| save.deinit(alloc);
        if (s.audio != null) {
            _ = c.SDL_PauseAudioStreamDevice(s.audio);
            _ = c.SDL_ClearAudioStream(s.audio);
        }
        c.fami_destroy(s.model);
        c.SDL_DestroyMutex(s.mutex);
        alloc.destroy(s);
    }
    pub fn start(s: *Session) !void {
        s.thread = try std.Thread.spawn(.{}, worker, .{s});
    }
    fn worker(s: *Session) void {
        s.run() catch |err| {
            std.debug.print("Simulation failed: {s} (PC ${x:0>4})\n", .{ @errorName(err), s.batch.pc });
            s.failure = err;
            if (s.audio != null) {
                _ = c.SDL_PauseAudioStreamDevice(s.audio);
                _ = c.SDL_ClearAudioStream(s.audio);
            }
            s.failed.store(true, .release);
        };
        s.publishSnapshot();
        s.done.store(true, .release);
    }
    fn publishSnapshot(s: *Session) void {
        var snapshot: c.FamiSnapshot = undefined;
        if (c.fami_snapshot(s.model, &snapshot) != 0) return;
        c.SDL_LockMutex(s.mutex);
        s.snapshot = snapshot;
        s.snapshot_generation += 1;
        c.SDL_UnlockMutex(s.mutex);
    }
    pub fn run(s: *Session) !void {
        var started = now();
        var frame_started = started;
        var total: u64 = 0;
        var warming = s.warmup > 0;
        s.measuring.store(!warming, .release);
        const warm_dots: u64 = @intFromFloat(@round(s.warmup * core.dot_hz));
        const limit: u64 = if (s.seconds == 0) std.math.maxInt(u64) else @intFromFloat(@round(s.seconds * core.dot_hz));
        var audio_started = false;
        var trace: ?*c.SDL_IOStream = null;
        var samples_file: ?*c.SDL_IOStream = null;
        if (s.capture) |prefix| {
            const path = try std.fmt.allocPrintSentinel(alloc, "{s}.apu.csv", .{prefix}, 0);
            defer alloc.free(path);
            trace = c.SDL_IOFromFile(path, "wb") orelse return error.OpenOutputFailed;
            const pcm_path = try std.fmt.allocPrintSentinel(alloc, "{s}.pcm", .{prefix}, 0);
            defer alloc.free(pcm_path);
            samples_file = c.SDL_IOFromFile(pcm_path, "wb") orelse {
                _ = c.SDL_CloseIO(trace.?);
                return error.OpenOutputFailed;
            };
            const header = "cpu_cycle,address,data\n";
            if (c.SDL_WriteIO(trace.?, header.ptr, header.len) != header.len) return error.WriteOutputFailed;
        }
        defer {
            if (trace) |f| {
                _ = c.SDL_CloseIO(f);
            }
            if (samples_file) |f| {
                _ = c.SDL_CloseIO(f);
            }
        }
        while (!s.cancel.load(.acquire)) {
            if (s.reset_requested.swap(false, .acq_rel)) {
                if (c.fami_reset(s.model) != 0) return error.ModelResetFailed;
                s.pcm = .{};
            }
            if (s.inspect_requested.swap(false, .acq_rel)) s.publishSnapshot();
            const remaining = if (warming) warm_dots - total else limit - s.stats.dots;
            if (remaining == 0) {
                if (warming) {
                    warming = false;
                    s.measuring.store(true, .release);
                    const load_s = s.stats.load_s;
                    s.stats = .{ .load_s = load_s };
                    started = now();
                    frame_started = started;
                    if (s.audio != null) {
                        _ = c.SDL_PauseAudioStreamDevice(s.audio);
                        _ = c.SDL_ClearAudioStream(s.audio);
                        audio_started = false;
                    }
                    continue;
                }
                break;
            }
            const model_start = now();
            if (c.fami_set_buttons(s.model, s.buttons.load(.acquire), 0) != 0) return error.ModelInputFailed;
            const rc = c.fami_run(s.model, @intCast(@min(4096, remaining)), &s.raw, &s.batch);
            s.stats.model_s += now() - model_start;
            if (rc != 0) return error.ModelRunFailed;
            if (s.batch.jammed != 0) return error.CpuJammed;
            total += s.batch.dots;
            s.progress_dots.store(total, .release);
            s.stats.dots += s.batch.dots;
            s.stats.events += s.batch.event_count;
            s.stats.pc = s.batch.pc;
            s.stats.nmis = s.batch.nmis;
            const pcm_start = now();
            var pcm: [64]i16 = undefined;
            for (0..s.batch.sample_count) |i| pcm[i] = try s.pcm.sample(s.batch.samples[i]);
            s.stats.samples += s.batch.sample_count;
            if (samples_file) |f| if (!warming) {
                const bytes = std.mem.sliceAsBytes(pcm[0..s.batch.sample_count]);
                if (c.SDL_WriteIO(f, bytes.ptr, bytes.len) != bytes.len) return error.WriteOutputFailed;
            };
            if (s.audio != null and !warming and s.batch.sample_count > 0) {
                const deadline = now() + 2;
                while (c.SDL_GetAudioStreamQueued(s.audio) > 9600 and !s.cancel.load(.acquire)) {
                    if (now() > deadline) return error.AudioDeviceStalled;
                    c.SDL_Delay(1);
                }
                if (s.cancel.load(.acquire)) break;
                if (audio_started and c.SDL_GetAudioStreamQueued(s.audio) == 0) {
                    s.stats.underruns += 1;
                    audio_started = false;
                    _ = c.SDL_PauseAudioStreamDevice(s.audio);
                }
                try check(c.SDL_PutAudioStreamData(s.audio, &pcm, @intCast(s.batch.sample_count * 2)));
                if (!audio_started and c.SDL_GetAudioStreamQueued(s.audio) >= 3200) {
                    _ = c.SDL_ResumeAudioStreamDevice(s.audio);
                    audio_started = true;
                }
            }
            s.stats.pcm_s += now() - pcm_start;
            if (trace) |f| if (!warming) {
                for (s.batch.events[0..s.batch.event_count]) |event| {
                    var buf: [80]u8 = undefined;
                    const line = try std.fmt.bufPrint(&buf, "{d},{x:0>4},{x:0>2}\n", .{ event.cycle, event.address, event.data });
                    if (c.SDL_WriteIO(f, line.ptr, line.len) != line.len) return error.WriteOutputFailed;
                }
            };
            if (s.batch.frame_complete != 0) {
                if (s.capture) |prefix| {
                    const path = try std.fmt.allocPrintSentinel(alloc, "{s}.frame-{d:0>8}.ppu", .{ prefix, s.batch.frames }, 0);
                    defer alloc.free(path);
                    try writeFile(path, std.mem.sliceAsBytes(&s.raw));
                }
                const frame_start = now();
                for (&s.back, s.raw) |*dest, pixel| dest.* = core.rgba(pixel);
                c.SDL_LockMutex(s.mutex);
                @memcpy(&s.front, &s.back);
                s.generation += 1;
                c.SDL_UnlockMutex(s.mutex);
                s.stats.frames += 1;
                s.stats.frame_s += now() - frame_start;
                if (s.stats.count < s.stats.times.len) {
                    s.stats.times[s.stats.count] = now() - frame_started;
                    s.stats.count += 1;
                }
                frame_started = now();
            }
            if (s.throttle and !warming) {
                const simulated = @as(f64, @floatFromInt(s.stats.dots)) / core.dot_hz;
                while (simulated > now() - started and !s.cancel.load(.acquire)) c.SDL_Delay(1);
            }
        }
        s.stats.wall_s = now() - started;
        if (s.audio != null and !s.cancel.load(.acquire)) {
            try check(c.SDL_FlushAudioStream(s.audio));
            try check(c.SDL_ResumeAudioStreamDevice(s.audio));
        }
        if (s.capture) |prefix| {
            const path = try std.fmt.allocPrintSentinel(alloc, "{s}.ppu", .{prefix}, 0);
            defer alloc.free(path);
            try writeFile(path, std.mem.sliceAsBytes(&s.raw));
            const state = try std.fmt.allocPrint(alloc, "{d},{d},{d},{d},{d},{d},{d}\n", .{ s.stats.dots, s.batch.pc, s.batch.frames, s.batch.nmis, s.stats.events, s.batch.cpu_cycles, s.batch.cpu_state });
            defer alloc.free(state);
            const state_path = try std.fmt.allocPrintSentinel(alloc, "{s}.state", .{prefix}, 0);
            defer alloc.free(state_path);
            try writeFile(state_path, state);
        }
    }
};
pub fn openAudio() !*c.SDL_AudioStream {
    const desired: c.SDL_AudioSpec = .{ .freq = 48000, .format = c.SDL_AUDIO_S16, .channels = 1 };
    const stream = c.SDL_OpenAudioDeviceStream(c.SDL_AUDIO_DEVICE_DEFAULT_PLAYBACK, &desired, null, null) orelse {
        std.debug.print("Audio: {s}\n", .{c.SDL_GetError()});
        return error.AudioDeviceFailed;
    };
    errdefer c.SDL_DestroyAudioStream(stream);
    try check(c.SDL_SetAudioStreamGain(stream, 0.5));
    return stream;
}
fn testCartridgeRam(io: std.Io) !void {
    const bytes = try core.fixture(alloc, 1, false);
    defer alloc.free(bytes);
    bytes[5] = 0;
    bytes[10] = 5; // 2 KiB PRG-RAM
    bytes[11] = 7; // 8 KiB CHR-RAM
    // After the fixture's warm-up, copy a mirrored PRG-RAM byte into CHR.
    const loop = core.fixture_loop_offset + 21;
    const program = [_]u8{
        0xa9, 0x5a, 0x8d, 0, 0x60, // STA $6000
        0xa9, 0x1f, 0x8d, 6, 0x20, // PPUADDR high
        0xa9, 0xff, 0x8d, 6, 0x20, // PPUADDR low
        0xad, 0, 0x78, 0x8d, 7, 0x20, // LDA $7800, STA $2007
        0x4c, loop, 0xc0, // JMP to self
    };
    @memcpy(bytes[16 + core.fixture_loop_offset ..][0..program.len], &program);
    const s = try Session.create(io, bytes[0 .. 16 + 16384], .{ .seconds = 0.05 }, null);
    defer s.destroy();
    try s.run();
    var snapshot: c.FamiSnapshot = undefined;
    if (c.fami_snapshot(s.model, &snapshot) != 0 or snapshot.vram[0x1fff] != 0x5a) return error.CartridgeRamMismatch;
    if (c.fami_reset(s.model) != 0 or c.fami_snapshot(s.model, &snapshot) != 0 or snapshot.vram[0x1fff] != 0x5a) return error.CartridgeRamLost;
    if (c.fami_load_nrom(s.model, bytes[16..].ptr, 16384, null, 0, 2048) != 0 or
        c.fami_snapshot(s.model, &snapshot) != 0 or snapshot.vram[0x1fff] != 0) return error.CartridgeReloadMismatch;
}
fn selfTest(io: std.Io) !void {
    if (c.fami_abi() != c.FAMISOC_ABI) return error.AbiMismatch;
    try testCartridgeRam(io);
    for (1..3) |banks| for ([_]bool{ false, true }) |vertical| {
        const bytes = try core.fixture(alloc, @intCast(banks), vertical);
        defer alloc.free(bytes);
        const s = try Session.create(io, bytes, .{ .seconds = 0.1 }, null);
        defer s.destroy();
        try s.run();
        // The fixture polls two VBlanks before enabling NMIs (five writes per NMI).
        if (s.stats.samples != 4799 or s.stats.events != 20 or s.stats.frames != 6 or s.stats.nmis != 4) return error.ModelRegression;
        const loop = @as(u16, if (banks == 1) 0xc000 else 0x8000) + core.fixture_loop_offset;
        if (s.stats.pc < loop or s.stats.pc > loop + 2) return error.CpuRegression;
        // Fresh reload must not retain old RAM, audio or frame state.
        const restart = try Session.create(io, bytes, .{ .seconds = 0.1 }, null);
        defer restart.destroy();
        var snapshot: c.FamiSnapshot = undefined;
        if (c.fami_snapshot(restart.model, &snapshot) != 0 or snapshot.cpu_cycles != 0) return error.SnapshotRegression;
        try restart.run();
        if (!std.mem.eql(u16, &s.raw, &restart.raw) or s.stats.pc != restart.stats.pc or s.pcm.dc != restart.pcm.dc) return error.RestartRegression;
    };
    for ([_]bool{ false, true }) |vertical| {
        const graphics = try core.graphicsFixture(alloc, 1, vertical);
        defer alloc.free(graphics);
        const s = try Session.create(io, graphics, .{ .seconds = 0.1 }, null);
        defer s.destroy();
        try s.run();
        var snapshot: c.FamiSnapshot = undefined;
        if (c.fami_snapshot(s.model, &snapshot) != 0) return error.SnapshotRegression;
        if (snapshot.cpu_cycles != s.batch.cpu_cycles or snapshot.cpu_state != s.batch.cpu_state or snapshot.pc != s.batch.pc) return error.SnapshotClockAdvanced;
        if (snapshot.vram[0] != 0xaa or snapshot.vram[0x2000] != (if (vertical) @as(u8, 1) else 2) or snapshot.vram[0x2400] != 2 or snapshot.vram[0x3f10] != snapshot.vram[0x3f00]) return error.SnapshotMemoryMismatch;
    }
    const bytes = try core.fixture(alloc, 1, false);
    defer alloc.free(bytes);
    bytes[16] = 2; // Unsupported opcode jams; the worker must report, not hang.
    const jam = try Session.create(io, bytes, .{ .seconds = 0.1 }, null);
    defer jam.destroy();
    if (jam.run()) |_| return error.ExpectedJam else |err| if (err != error.CpuJammed) return err;
    const good = try core.fixture(alloc, 1, false);
    defer alloc.free(good);
    const cancel = try Session.create(io, good, .{}, null);
    defer cancel.destroy();
    try cancel.start();
    c.SDL_Delay(10);
    cancel.cancel.store(true, .release);
    while (!cancel.done.load(.acquire)) c.SDL_Delay(1);
    std.debug.print("Native integration PASSED: NROM sizes/mirroring, CPU/APU/NMI, restart, jam, cancellation, side-effect-free VRAM snapshots\n", .{});
}
pub fn main(init: std.process.Init) !void {
    const args = try init.minimal.args.toSlice(init.arena.allocator());
    const options = Options.parse(args) catch |err| {
        std.debug.print("{s}\nUsage: famisoc [--rom game.nes] [--console famicom|nes] [--dot-offset 0..2] [--late-strobe] [--put-first] [--dmc-reload] [--ppu-flags byte] [--ane-mask byte] [--lxa-mask byte] [--seconds 0..120] [--scale 1..8] [--exit-when-done] [--headless | --benchmark [--desktop]]\n", .{@errorName(err)});
        return err;
    };
    if (c.fami_abi() != c.FAMISOC_ABI or c.fami_threads() != options.threads) return error.ModelBuildMismatch;
    c.SDL_SetMainReady();
    try check(c.SDL_Init(0));
    defer c.SDL_Quit();
    if (options.self_test) return selfTest(init.io);
    if (options.audio_test) {
        try check(c.SDL_InitSubSystem(c.SDL_INIT_AUDIO));
        const audio = try openAudio();
        defer c.SDL_DestroyAudioStream(audio);
        var samples: [24000]i16 = undefined;
        for (&samples, 0..) |*s, i| s.* = @intFromFloat(@sin(@as(f64, @floatFromInt(i)) * 2 * std.math.pi * 440 / 48000) * 4000);
        try check(c.SDL_PutAudioStreamData(audio, &samples, samples.len * 2));
        try check(c.SDL_FlushAudioStream(audio));
        try check(c.SDL_ResumeAudioStreamDevice(audio));
        const deadline = now() + 2;
        while (c.SDL_GetAudioStreamQueued(audio) > 0) {
            if (now() > deadline) return error.AudioDeviceStalled;
            c.SDL_Delay(10);
        }
        c.SDL_Delay(100);
        return;
    }
    if (options.benchmark or options.headless) {
        const bytes = if (options.rom) |path| try readFile(path) else try core.graphicsFixture(alloc, 1, false);
        defer alloc.free(bytes);
        var o = options;
        if (o.seconds == 0) o.seconds = 10;
        const repeats = if (o.benchmark) o.repeats else 1;
        for (0..repeats) |_| {
            if (o.desktop) {
                try ui.run(init.io, o, bytes);
            } else {
                const s = try Session.create(init.io, bytes, o, null);
                defer s.destroy();
                try s.run();
                if (try s.flushBattery(init.io)) |path| alloc.free(path);
                s.stats.report(s.rom_crc);
                if (o.screenshot) |path| if (c.fami_png(path, @ptrCast(&s.front), 256, 240) != 0) return error.ScreenshotFailed;
            }
        }
        return;
    }
    try ui.run(init.io, options, null);
}
