const std = @import("std");
const app = @import("main.zig");
const ui = @import("ui.zig");
const core = @import("core.zig");
const vram = @import("vram.zig");
const c = app.c;
const alloc = std.heap.page_allocator;

pub const Inspector = struct {
    window: *c.SDL_Window,
    renderer: *c.SDL_Renderer,
    texture: *c.SDL_Texture,
    snapshot: c.FamiSnapshot = std.mem.zeroes(c.FamiSnapshot),
    pixels: [512 * 480]u32 = @splat(0xff000000),
    valid: bool = false,
    patterns: bool = false,
    next_request: f64 = 0,
    generation: u64 = 0,

    pub fn create() !*Inspector {
        const self = try alloc.create(Inspector);
        errdefer alloc.destroy(self);
        const window = c.SDL_CreateWindow("FamiSoC - Registers / VRAM", 560, 700, c.SDL_WINDOW_RESIZABLE | c.SDL_WINDOW_HIGH_PIXEL_DENSITY) orelse return error.WindowFailed;
        errdefer c.SDL_DestroyWindow(window);
        const scale = @max(1, c.SDL_GetWindowDisplayScale(window) / c.SDL_GetWindowPixelDensity(window));
        _ = c.SDL_SetWindowSize(window, @intFromFloat(560 * scale), @intFromFloat(700 * scale));
        const renderer = c.SDL_CreateRenderer(window, null) orelse return error.RendererFailed;
        errdefer c.SDL_DestroyRenderer(renderer);
        const texture = c.SDL_CreateTexture(renderer, c.SDL_PIXELFORMAT_ABGR8888, c.SDL_TEXTUREACCESS_STREAMING, 512, 480) orelse return error.TextureFailed;
        errdefer c.SDL_DestroyTexture(texture);
        self.* = .{ .window = window, .renderer = renderer, .texture = texture };
        try app.check(c.SDL_SetTextureScaleMode(texture, c.SDL_SCALEMODE_NEAREST));
        return self;
    }
    pub fn destroy(self: *Inspector) void {
        c.SDL_DestroyTexture(self.texture);
        c.SDL_DestroyRenderer(self.renderer);
        c.SDL_DestroyWindow(self.window);
        alloc.destroy(self);
    }
    pub fn clear(self: *Inspector) void {
        self.valid = false;
        self.generation = 0;
        self.next_request = 0;
    }
    pub fn select(self: *Inspector, patterns: bool) !void {
        self.patterns = patterns;
        if (self.valid) try self.upload();
    }
    fn upload(self: *Inspector) !void {
        const memory = &self.snapshot.vram;
        const ctrl: u8 = @truncate(self.snapshot.ppu_state >> 33);
        const mask: u8 = @truncate(self.snapshot.ppu_state >> 41);
        @memset(&self.pixels, 0xff000000);
        if (self.patterns) {
            const grays = [_]u32{ 0xff202020, 0xff606060, 0xffa0a0a0, 0xffeeeeee };
            for (0..128) |y| for (0..256) |x| {
                const bank = x / 128;
                const base = bank * 4096 + ((y / 8) * 16 + (x % 128) / 8) * 16;
                self.pixels[y * 512 + x] = grays[vram.pattern(memory, base, x % 8, y % 8)];
            };
        } else {
            for (0..480) |y| for (0..512) |x| {
                self.pixels[y * 512 + x] = vram.nametablePixel(memory, ctrl, mask, x, y);
            };
        }
        try app.check(c.SDL_UpdateTexture(self.texture, null, &self.pixels, 512 * 4));
    }
    pub fn update(self: *Inspector, session: ?*app.Session) !void {
        if (session) |s| {
            if (app.now() >= self.next_request and !s.done.load(.acquire)) {
                s.inspect_requested.store(true, .release);
                self.next_request = app.now() + 0.2;
            }
            c.SDL_LockMutex(s.mutex);
            const fresh = s.snapshot_generation != self.generation;
            if (fresh) {
                self.snapshot = s.snapshot;
                self.generation = s.snapshot_generation;
                self.valid = true;
            }
            c.SDL_UnlockMutex(s.mutex);
            if (fresh) try self.upload();
        }
        var w: c_int = 0;
        var h: c_int = 0;
        _ = c.SDL_GetRenderOutputSize(self.renderer, &w, &h);
        const scale = @max(1, c.SDL_GetWindowDisplayScale(self.window));
        _ = c.SDL_SetRenderScale(self.renderer, scale, scale);
        ui.color(self.renderer, 0x111827);
        try app.check(c.SDL_RenderClear(self.renderer));
        var buffer: [160]u8 = undefined;
        if (self.valid) {
            const cpu = self.snapshot.cpu_state;
            ui.text(self.renderer, 16, 12, try std.fmt.bufPrint(&buffer, "PC {x:0>4}  A {x:0>2} X {x:0>2} Y {x:0>2} SP {x:0>2}", .{ self.snapshot.pc, @as(u8, @truncate(cpu)), @as(u8, @truncate(cpu >> 8)), @as(u8, @truncate(cpu >> 16)), @as(u8, @truncate(cpu >> 24)) }));
            ui.text(self.renderer, 16, 36, try std.fmt.bufPrint(&buffer, "P {x:0>2} OP {x:0>2} CYC {d} NMI {d}", .{ @as(u8, @truncate(cpu >> 32)), @as(u8, @truncate(cpu >> 40)), self.snapshot.cpu_cycles, self.snapshot.nmis }));
            const ppu = self.snapshot.ppu_state;
            ui.text(self.renderer, 16, 60, try std.fmt.bufPrint(&buffer, "CTRL {x:0>2} MASK {x:0>2} STATUS {x:0>2} V {x:0>4}", .{ @as(u8, @truncate(ppu >> 33)), @as(u8, @truncate(ppu >> 41)), @as(u8, @truncate(ppu >> 49)), (ppu >> 18) & 0x7fff }));
            const mirror: []const u8 = switch (self.snapshot.vertical) {
                0 => "HORIZONTAL",
                1 => "VERTICAL",
                2 => "ONE SCREEN LOW",
                3 => "ONE SCREEN HIGH",
                4 => "FOUR SCREEN",
                else => "UNKNOWN",
            };
            ui.text(self.renderer, 16, 84, try std.fmt.bufPrint(&buffer, "LINE {d} DOT {d} {s}", .{ ppu & 511, (ppu >> 9) & 511, mirror }));
            for (0..32) |i| {
                const rgba = core.rgba(self.snapshot.vram[0x3f00 + i]);
                ui.rect(self.renderer, 16 + @as(i32, @intCast(i)) * 16, 110, 15, 18, ((rgba & 255) << 16) | (rgba & 0xff00) | ((rgba >> 16) & 255));
            }
        } else ui.text(self.renderer, 16, 20, "NO SNAPSHOT - OPEN A ROM");
        ui.text(self.renderer, 16, 142, if (self.patterns) "1 PATTERNS [GRAY]   2 NAMETABLES" else "1 PATTERNS   2 NAMETABLES [COLOR]");
        if (self.valid) {
            const iw: f32 = if (self.patterns) 256 else 512;
            const ih: f32 = if (self.patterns) 128 else 480;
            const zoom = @max(0, @min((@as(f32, @floatFromInt(w)) / scale - 32) / iw, (@as(f32, @floatFromInt(h)) / scale - 192) / ih));
            const source: c.SDL_FRect = .{ .x = 0, .y = 0, .w = iw, .h = ih };
            const dest: c.SDL_FRect = .{ .x = 16, .y = 172, .w = iw * zoom, .h = ih * zoom };
            if (zoom > 0) try app.check(c.SDL_RenderTexture(self.renderer, self.texture, &source, &dest));
        }
        const footer: i32 = @intFromFloat(@as(f32, @floatFromInt(h)) / scale - 18);
        if (footer > 164) ui.text(self.renderer, 16, footer, if (self.patterns) "0000 / 1000 - LIVE SNAPSHOTS AT 5 HZ" else "2000 2400 / 2800 2C00 - NO SCROLL/SPRITES");
        try app.check(c.SDL_RenderPresent(self.renderer));
    }
};
