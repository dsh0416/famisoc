const std = @import("std");
const app = @import("main.zig");
const core = @import("core.zig");
const Inspector = @import("inspector.zig").Inspector;
const c = app.c;
const alloc = std.heap.page_allocator;
const menu_height = 28;
const Action = enum { none, open, restart, reset, stop, screenshot, inspect, quit };

// Original compact 5x7 menu font. UI pixels never enter the game framebuffer.
fn glyph(char: u8) [5]u8 {
    return switch (std.ascii.toUpper(char)) {
        'A' => .{ 126, 9, 9, 9, 126 },
        'B' => .{ 127, 73, 73, 73, 54 },
        'C' => .{ 62, 65, 65, 65, 34 },
        'D' => .{ 127, 65, 65, 34, 28 },
        'E' => .{ 127, 73, 73, 73, 65 },
        'F' => .{ 127, 9, 9, 9, 1 },
        'G' => .{ 62, 65, 73, 73, 122 },
        'H' => .{ 127, 8, 8, 8, 127 },
        'I' => .{ 0, 65, 127, 65, 0 },
        'J' => .{ 32, 64, 65, 63, 1 },
        'K' => .{ 127, 8, 20, 34, 65 },
        'L' => .{ 127, 64, 64, 64, 64 },
        'M' => .{ 127, 2, 12, 2, 127 },
        'N' => .{ 127, 4, 8, 16, 127 },
        'O' => .{ 62, 65, 65, 65, 62 },
        'P' => .{ 127, 9, 9, 9, 6 },
        'Q' => .{ 62, 65, 81, 33, 94 },
        'R' => .{ 127, 9, 25, 41, 70 },
        'S' => .{ 38, 73, 73, 73, 50 },
        'T' => .{ 1, 1, 127, 1, 1 },
        'U' => .{ 63, 64, 64, 64, 63 },
        'V' => .{ 31, 32, 64, 32, 31 },
        'W' => .{ 63, 64, 56, 64, 63 },
        'X' => .{ 99, 20, 8, 20, 99 },
        'Y' => .{ 7, 8, 112, 8, 7 },
        'Z' => .{ 97, 81, 73, 69, 67 },
        '0' => .{ 62, 81, 73, 69, 62 },
        '1' => .{ 0, 66, 127, 64, 0 },
        '2' => .{ 98, 81, 73, 73, 70 },
        '3' => .{ 34, 65, 73, 73, 54 },
        '4' => .{ 24, 20, 18, 127, 16 },
        '5' => .{ 39, 69, 69, 69, 57 },
        '6' => .{ 60, 74, 73, 73, 48 },
        '7' => .{ 1, 113, 9, 5, 3 },
        '8' => .{ 54, 73, 73, 73, 54 },
        '9' => .{ 6, 73, 73, 41, 30 },
        '-' => .{ 8, 8, 8, 8, 8 },
        '.' => .{ 0, 96, 96, 0, 0 },
        '/' => .{ 64, 32, 16, 8, 4 },
        ':' => .{ 0, 54, 54, 0, 0 },
        else => .{ 0, 0, 0, 0, 0 },
    };
}
pub fn color(r: *c.SDL_Renderer, value: u32) void {
    _ = c.SDL_SetRenderDrawColor(r, @intCast(value >> 16), @intCast((value >> 8) & 255), @intCast(value & 255), 255);
}
pub fn rect(r: *c.SDL_Renderer, x: i32, y: i32, w: i32, h: i32, value: u32) void {
    color(r, value);
    const area: c.SDL_FRect = .{ .x = @floatFromInt(x), .y = @floatFromInt(y), .w = @floatFromInt(w), .h = @floatFromInt(h) };
    _ = c.SDL_RenderFillRect(r, &area);
}
pub fn text(r: *c.SDL_Renderer, x: i32, y: i32, value: []const u8) void {
    color(r, 0xe2e8f0);
    for (value, 0..) |char, i| for (glyph(char), 0..) |column, dx| {
        for (0..7) |dy| if (column & (@as(u8, 1) << @intCast(dy)) != 0) {
            const point: c.SDL_FRect = .{ .x = @floatFromInt(x + @as(i32, @intCast(i * 12 + dx * 2))), .y = @floatFromInt(y + @as(i32, @intCast(dy * 2))), .w = 2, .h = 2 };
            _ = c.SDL_RenderFillRect(r, &point);
        };
    };
}
fn errorDialog(window: *c.SDL_Window, err: anyerror) void {
    std.debug.print("Desktop: {s}\n", .{@errorName(err)});
    _ = c.SDL_ShowSimpleMessageBox(c.SDL_MESSAGEBOX_ERROR, "FamiSoC", @errorName(err), window);
}
const Display = struct {
    window: *c.SDL_Window,
    renderer: *c.SDL_Renderer,
    texture: *c.SDL_Texture,
    frame: [core.pixels]u32 = @splat(0xff000000),
    menu: u8 = 0,
    rate_time: f64 = 0,
    rate_frames: u64 = 0,
    rate_dots: u64 = 0,
    fn resetRates(d: *Display) void {
        d.rate_time = app.now();
        d.rate_frames = 0;
        d.rate_dots = 0;
        _ = c.SDL_SetWindowTitle(d.window, "FamiSoC | 0.0 FPS | 0.00x realtime");
    }
    fn updateRates(d: *Display, frames: u64, dots: u64, running: bool, current: f64) !void {
        const elapsed = current - d.rate_time;
        if (elapsed < 0.5) return;
        const fps = if (running) @as(f64, @floatFromInt(frames - d.rate_frames)) / elapsed else 0;
        const realtime = if (running) @as(f64, @floatFromInt(dots - d.rate_dots)) / core.dot_hz / elapsed else 0;
        var buffer: [128]u8 = undefined;
        const title = try std.fmt.bufPrintZ(&buffer, "FamiSoC | {d:.1} FPS | {d:.2}x realtime", .{ fps, realtime });
        try app.check(c.SDL_SetWindowTitle(d.window, title));
        d.rate_time = current;
        d.rate_frames = frames;
        d.rate_dots = dots;
    }
    pub fn create(scale: i32) !*Display {
        const d = try alloc.create(Display);
        errdefer alloc.destroy(d);
        const w = c.SDL_CreateWindow("FamiSoC", 256 * scale, 240 * scale + menu_height, c.SDL_WINDOW_RESIZABLE | c.SDL_WINDOW_HIGH_PIXEL_DENSITY) orelse return error.WindowFailed;
        errdefer c.SDL_DestroyWindow(w);
        const content_scale = @max(1, c.SDL_GetWindowDisplayScale(w) / c.SDL_GetWindowPixelDensity(w));
        _ = c.SDL_SetWindowSize(w, @intFromFloat(@as(f32, @floatFromInt(256 * scale)) * content_scale), @intFromFloat(@as(f32, @floatFromInt(240 * scale + menu_height)) * content_scale));
        const r = c.SDL_CreateRenderer(w, null) orelse return error.RendererFailed;
        errdefer c.SDL_DestroyRenderer(r);

        const t = c.SDL_CreateTexture(r, c.SDL_PIXELFORMAT_ABGR8888, c.SDL_TEXTUREACCESS_STREAMING, 256, 240) orelse return error.TextureFailed;
        try app.check(c.SDL_SetTextureScaleMode(t, c.SDL_SCALEMODE_NEAREST));
        d.* = .{ .window = w, .renderer = r, .texture = t };
        d.resetRates();
        _ = c.SDL_SetWindowMinimumSize(w, @intFromFloat(256 * content_scale), @intFromFloat((menu_height + 1) * content_scale));
        try d.upload();
        return d;
    }
    fn destroy(d: *Display) void {
        c.SDL_DestroyTexture(d.texture);
        c.SDL_DestroyRenderer(d.renderer);
        c.SDL_DestroyWindow(d.window);
        alloc.destroy(d);
    }
    fn upload(d: *Display) !void {
        try app.check(c.SDL_UpdateTexture(d.texture, null, &d.frame, 256 * 4));
    }
    fn dimensions(d: *Display) struct { w: i32, h: i32, lw: i32, lh: i32, menu: i32, scale: f32 } {
        var w: c_int = 0;
        var h: c_int = 0;
        _ = c.SDL_GetRenderOutputSize(d.renderer, &w, &h);
        // Windows/X11 window coordinates are physical pixels; density alone
        // misses the user's DPI preference. Display scale includes both.
        const scale = @max(1, c.SDL_GetWindowDisplayScale(d.window));
        return .{ .w = w, .h = h, .lw = @intFromFloat(@as(f32, @floatFromInt(w)) / scale), .lh = @intFromFloat(@as(f32, @floatFromInt(h)) / scale), .menu = @intFromFloat(menu_height * scale), .scale = scale };
    }
    fn draw(d: *Display, status: []const u8, present: bool) !void {
        const size = d.dimensions();
        _ = c.SDL_SetRenderScale(d.renderer, 1, 1);
        color(d.renderer, 0);
        try app.check(c.SDL_RenderClear(d.renderer));
        const v = core.Viewport.fit(size.w, size.h, size.menu);
        if (v.w > 0 and v.h > 0) {
            const target: c.SDL_FRect = .{ .x = @floatFromInt(v.x), .y = @floatFromInt(v.y), .w = @floatFromInt(v.w), .h = @floatFromInt(v.h) };
            try app.check(c.SDL_RenderTexture(d.renderer, d.texture, null, &target));
        }
        if (size.lw > 0 and size.lh > 0) {
            _ = c.SDL_SetRenderScale(d.renderer, size.scale, size.scale);
            rect(d.renderer, 0, 0, size.lw, menu_height, 0x202b3b);
            if (d.menu != 0) {
                const x: i32 = if (d.menu == 1) 0 else if (d.menu == 2) 76 else 140;
                rect(d.renderer, x, 0, if (d.menu == 2) 64 else 76, 28, 0x3a4d67);
            }
            text(d.renderer, 10, 7, "FILE");
            text(d.renderer, 86, 7, "RUN");
            text(d.renderer, 150, 7, "VIEW");
            if (size.lw > 380) text(d.renderer, size.lw - @as(i32, @intCast(status.len * 12)) - 10, 7, status);
            if (d.menu != 0) {
                const x: i32 = if (d.menu == 1) 0 else if (d.menu == 2) 76 else 140;
                rect(d.renderer, x, 28, 220, 56, 0x334155);
                text(d.renderer, x + 10, 35, if (d.menu == 1) "OPEN ROM    O" else if (d.menu == 2) "RESTART     R" else "SCREENSHOT  F12");
                text(d.renderer, x + 10, 63, if (d.menu == 1) "EXIT        ESC" else if (d.menu == 2) "STOP        S" else "REGS / VRAM F1");
            }
            _ = c.SDL_SetRenderScale(d.renderer, 1, 1);
        }
        if (present) try app.check(c.SDL_RenderPresent(d.renderer));
    }
    fn click(d: *Display, x: i32, y: i32) Action {
        if (y < menu_height) {
            const menu: u8 = if (x < 76) 1 else if (x < 140) 2 else if (x < 216) 3 else 0;
            d.menu = if (menu == d.menu) 0 else menu;
            return .none;
        }
        const menu = d.menu;
        d.menu = 0;
        const left: i32 = if (menu == 1) 0 else if (menu == 2) 76 else 140;
        if (menu == 0 or x < left or x >= left + 220 or y >= 84) return .none;
        if (menu == 1) return if (y < 56) .open else .quit;
        if (menu == 2) return if (y < 56) .restart else .stop;
        return if (y < 56) .screenshot else .inspect;
    }
    fn screenshot(d: *Display, path: [:0]const u8) !void {
        if (c.fami_png(path, @ptrCast(&d.frame), 256, 240) != 0) return error.ScreenshotFailed;
        std.debug.print("Screenshot: {s}\n", .{path});
    }
};
fn pattern(frame: *[core.pixels]u32, tick: u64) void {
    const colors = [_]u32{ 0xffffffff, 0xff00ffff, 0xffffff00, 0xff00ff00, 0xffff00ff, 0xff0000ff, 0xffff0000, 0xff000000 };
    for (frame, 0..) |*p, i| {
        const x = i % 256;
        const y = i / 256;
        p.* = if (y >= 96 and y < 160) colors[x / 32] else if (y >= 176 and y < 208) (if ((x ^ y) & 1 == 0) @as(u32, 0xffffffff) else 0xff000000) else 0xff201810;
        if (y < 8 and x < 8) p.* = 0xff0000ff;
        if (y < 8 and x >= 248) p.* = 0xff00ff00;
        if (y >= 232 and x < 8) p.* = 0xffff0000;
        if (y >= 232 and x >= 248) p.* = 0xffffffff;
        if (y >= 216 and y < 224 and x >= tick % 249 and x < tick % 249 + 8) p.* = 0xff57c8ff;
    }
}
fn verifyDisplay(d: *Display) !void {
    try d.draw("DISPLAY TEST", false);
    const size = d.dimensions();
    const v = core.Viewport.fit(size.w, size.h, size.menu);
    const surface = c.SDL_RenderReadPixels(d.renderer, null) orelse return error.ReadbackFailed;
    defer c.SDL_DestroySurface(surface);
    const rgba = c.SDL_ConvertSurface(surface, c.SDL_PIXELFORMAT_ABGR8888) orelse return error.ReadbackFailed;
    defer c.SDL_DestroySurface(rgba);
    const readback: [*]const u32 = @ptrCast(@alignCast(rgba.*.pixels));
    for (0..@intCast(size.h)) |y| for (0..@intCast(size.w)) |x| {
        if (y < @as(usize, @intCast(size.menu))) continue;
        const inside = x >= v.x and x < v.x + v.w and y >= v.y and y < v.y + v.h;
        const expected: u32 = if (inside) d.frame[((y - @as(usize, @intCast(v.y))) * 240 / @as(usize, @intCast(v.h))) * 256 + (x - @as(usize, @intCast(v.x))) * 256 / @as(usize, @intCast(v.w))] else 0xff000000;
        if (readback[y * @as(usize, @intCast(@divTrunc(rgba.*.pitch, 4))) + x] != expected) return error.DisplayReadbackMismatch;
    };
    try app.check(c.SDL_RenderPresent(d.renderer));
}
fn videoSmoke() !void {
    for (0..2) |_| {
        const d = try Display.create(2);
        defer d.destroy();
        d.rate_time = 0;
        try d.updateRates(60, @intFromFloat(core.dot_hz), true, 1);
        if (!std.mem.eql(u8, std.mem.span(c.SDL_GetWindowTitle(d.window)), "FamiSoC | 60.0 FPS | 1.00x realtime")) return error.TitleRateRegression;
        try d.updateRates(75, @intFromFloat(core.dot_hz * 1.25), true, 2);
        if (!std.mem.eql(u8, std.mem.span(c.SDL_GetWindowTitle(d.window)), "FamiSoC | 15.0 FPS | 0.25x realtime")) return error.TitleRateRegression;
        d.resetRates();
        if (!std.mem.eql(u8, std.mem.span(c.SDL_GetWindowTitle(d.window)), "FamiSoC | 0.0 FPS | 0.00x realtime")) return error.TitleRateRegression;
        pattern(&d.frame, 0);
        try d.upload();
        try verifyDisplay(d);
        _ = c.SDL_SetWindowSize(d.window, 900, 728);
        c.SDL_PumpEvents();
        c.SDL_Delay(40);
        pattern(&d.frame, 100);
        try d.upload();
        try verifyDisplay(d);
        try d.screenshot("native-video-smoke.png");
        try verifyDisplay(d); // unchanged frame must still redraw
        if (d.click(10, 10) != .none or d.click(10, 40) != .open or d.click(90, 10) != .none or d.click(90, 68) != .stop) return error.MenuRegression;
    }
    std.debug.print("SDL3 display PASSED: colors, origin, nearest scaling, letterbox, menu, resize, PNG and close/reopen\n", .{});
}
fn closeSession(io: std.Io, window: *c.SDL_Window, session: *app.Session) void {
    defer session.destroy();
    // The stopped model owns the only copy of the pending RAM. Keep it
    // alive while retrying, including on window close or a ROM change.
    while (true) {
        const recovery = session.flushBattery(io) catch |err| {
            const path = session.battery.?.path;
            std.debug.print("Could not save {s} ({s})\n", .{ path, @errorName(err) });
            var buffer: [33000]u8 = undefined;
            const message = std.fmt.bufPrintZ(&buffer, "Could not save progress to {s} ({s}).\n\nFix the problem and retry. Discard loses unsaved progress.", .{ path, @errorName(err) }) catch "Could not save progress. Retry or discard unsaved progress?";
            const buttons = [_]c.SDL_MessageBoxButtonData{
                .{ .flags = c.SDL_MESSAGEBOX_BUTTON_RETURNKEY_DEFAULT, .buttonID = 1, .text = "Retry" },
                .{ .flags = 0, .buttonID = 2, .text = "Discard" },
            };
            const box: c.SDL_MessageBoxData = .{
                .flags = c.SDL_MESSAGEBOX_ERROR,
                .window = window,
                .title = "FamiSoC save failed",
                .message = message.ptr,
                .numbuttons = buttons.len,
                .buttons = &buttons,
            };
            var choice: c_int = -1;
            if (!c.SDL_ShowMessageBox(&box, &choice) or choice == 2) return;
            continue;
        };
        if (recovery) |path| {
            defer alloc.free(path);
            _ = c.SDL_ShowSimpleMessageBox(c.SDL_MESSAGEBOX_WARNING, "Save changed on disk. Progress saved to", path.ptr, window);
        }
        return;
    }
}

pub fn run(io: std.Io, initial: app.Options, fixture: ?[]const u8) !void {
    var options = initial;
    try app.check(c.SDL_InitSubSystem(c.SDL_INIT_VIDEO));
    defer c.SDL_QuitSubSystem(c.SDL_INIT_VIDEO);
    if (options.video_smoke) return videoSmoke();
    const d = try Display.create(options.scale);
    defer d.destroy();
    var inspector: ?*Inspector = null;
    defer if (inspector) |view| view.destroy();
    var audio: ?*c.SDL_AudioStream = null;
    if (!options.video_test) {
        try app.check(c.SDL_InitSubSystem(c.SDL_INIT_AUDIO));
        audio = try app.openAudio();
    }
    defer if (audio != null) {
        c.SDL_DestroyAudioStream(audio);
        c.SDL_QuitSubSystem(c.SDL_INIT_AUDIO);
    };
    var session: ?*app.Session = null;
    defer if (session) |s| closeSession(io, d.window, s);
    var last_rom: ?[]u8 = null;
    defer if (last_rom) |bytes| alloc.free(bytes);
    // File chooser and SDL drop paths expire at the next event. Keep the
    // active path with the image so a restart always restores its own save.
    var opened_path: ?[:0]u8 = null;
    defer if (opened_path) |path| alloc.free(path);
    if (fixture) |bytes| last_rom = try alloc.dupe(u8, bytes) else if (options.rom) |path| {
        last_rom = app.readFile(path) catch |err| blk: {
            if (options.exit_when_done or options.benchmark) return err;
            errorDialog(d.window, err);
            break :blk null;
        };
    }
    var pending: Action = if (last_rom != null) .restart else .none;
    var generation: u64 = 0;
    var tick: u64 = 0;
    var reported = false;
    var finished_at: f64 = 0;
    var render_s: f64 = 0;
    var saved = false;
    var status: []const u8 = "READY";
    while (true) {
        var action = pending;
        pending = .none;
        var drop: ?[:0]u8 = null;
        defer if (drop) |path| alloc.free(path);
        var event: c.SDL_Event = undefined;
        while (c.SDL_PollEvent(&event)) {
            if (inspector) |view| {
                const id = c.SDL_GetWindowID(view.window);
                if (event.type == c.SDL_EVENT_WINDOW_CLOSE_REQUESTED and event.window.windowID == id) {
                    view.destroy();
                    inspector = null;
                    continue;
                }
                if (event.type == c.SDL_EVENT_KEY_DOWN and event.key.windowID == id) {
                    switch (event.key.key) {
                        c.SDLK_ESCAPE, c.SDLK_F1 => {
                            view.destroy();
                            inspector = null;
                        },
                        c.SDLK_1 => try view.select(true),
                        c.SDLK_2 => try view.select(false),
                        else => {},
                    }
                    continue;
                }
                if (event.type == c.SDL_EVENT_MOUSE_BUTTON_DOWN and event.button.windowID == id) {
                    const factor = c.SDL_GetWindowPixelDensity(view.window) / @max(1, c.SDL_GetWindowDisplayScale(view.window));
                    const y = event.button.y * factor;
                    if (y >= 136 and y < 164) try view.select(event.button.x * factor < 220);
                    continue;
                }
            }
            switch (event.type) {
                c.SDL_EVENT_QUIT => action = .quit,
                c.SDL_EVENT_WINDOW_CLOSE_REQUESTED => if (event.window.windowID == c.SDL_GetWindowID(d.window)) {
                    action = .quit;
                },
                c.SDL_EVENT_KEY_DOWN => {
                    if (!event.key.repeat) action = switch (event.key.key) {
                        c.SDLK_ESCAPE => .quit,
                        c.SDLK_O => .open,
                        c.SDLK_R => .restart,
                        c.SDLK_F2 => .reset,
                        c.SDLK_S => .stop,
                        c.SDLK_F12 => .screenshot,
                        c.SDLK_F1 => .inspect,
                        else => action,
                    };
                },
                c.SDL_EVENT_MOUSE_BUTTON_DOWN => {
                    if (event.button.button == c.SDL_BUTTON_LEFT) {
                        const factor = c.SDL_GetWindowPixelDensity(d.window) / d.dimensions().scale;
                        action = d.click(@intFromFloat(event.button.x * factor), @intFromFloat(event.button.y * factor));
                    }
                },
                c.SDL_EVENT_DROP_FILE => {
                    if (drop) |path| alloc.free(path);
                    drop = try alloc.dupeZ(u8, std.mem.span(event.drop.data));
                    // SDL3 owns drop.data until the next event poll.
                    action = .open;
                },
                else => {},
            }
        }
        if (session) |s| {
            if (action == .reset) s.reset_requested.store(true, .release);
            var buttons: u8 = 0;
            if (c.SDL_GetKeyboardFocus() == d.window) {
                const keys = c.SDL_GetKeyboardState(null);
                const scans = [_]c.SDL_Scancode{ c.SDL_SCANCODE_Z, c.SDL_SCANCODE_X,
                    c.SDL_SCANCODE_RSHIFT, c.SDL_SCANCODE_RETURN, c.SDL_SCANCODE_UP,
                    c.SDL_SCANCODE_DOWN, c.SDL_SCANCODE_LEFT, c.SDL_SCANCODE_RIGHT };
                for (scans, 0..) |scan, bit| {
                    if (keys[@intCast(scan)]) buttons |= @as(u8, 1) << @intCast(bit);
                }
            }
            s.buttons.store(buttons, .release);
        }
        if (action == .quit) break;
        if (action == .inspect) {
            if (inspector) |view| {
                view.destroy();
                inspector = null;
            } else inspector = Inspector.create() catch |err| blk: {
                errorDialog(d.window, err);
                break :blk null;
            };
        }
        if (action == .screenshot) d.screenshot(options.screenshot orelse "famisoc.png") catch |err| errorDialog(d.window, err);
        if (action == .open) {
            if (session) |s| s.buttons.store(0, .release);
            var path_buffer: [32768]u8 = undefined;
            const path: ?[:0]const u8 = if (drop) |path| path else blk: {
                const result = c.fami_choose_rom(&path_buffer, path_buffer.len);
                if (result < 0) errorDialog(d.window, error.FileDialogFailed);
                break :blk if (result == 1) std.mem.span(@as([*:0]const u8, @ptrCast(&path_buffer))) else null;
            };
            if (path) |p| {
                const owned = try alloc.dupeZ(u8, p);
                if (opened_path) |previous| alloc.free(previous);
                opened_path = owned;
                options.rom = owned;
                d.resetRates();
                if (inspector) |view| view.clear();
                if (session) |s| {
                    closeSession(io, d.window, s);
                    session = null;
                }
                if (last_rom) |bytes| alloc.free(bytes);
                last_rom = app.readFile(p) catch |err| blk: {
                    errorDialog(d.window, err);
                    status = "ERROR";
                    break :blk null;
                };
                if (last_rom != null) action = .restart;
            }
        }
        if (action == .stop or action == .restart) {
            d.resetRates();
            if (inspector) |view| view.clear();
            if (session) |s| {
                closeSession(io, d.window, s);
                session = null;
            }
            status = "STOPPED";
            if (action == .restart) if (last_rom) |bytes| {
                session = app.Session.create(io, bytes, options, audio) catch |err| blk: {
                    if (options.exit_when_done or options.benchmark) return err;
                    errorDialog(d.window, err);
                    status = "ERROR";
                    break :blk null;
                };
                if (session) |s| {
                    try s.start();
                    status = "RUNNING";
                    generation = 0;
                    reported = false;
                    render_s = 0;
                    saved = false;
                }
            };
        }
        if (session) |s| {
            c.SDL_LockMutex(s.mutex);
            const fresh = s.generation != generation;
            if (fresh) {
                @memcpy(&d.frame, &s.front);
                generation = s.generation;
            }
            c.SDL_UnlockMutex(s.mutex);
            try d.updateRates(generation, s.progress_dots.load(.acquire), !s.done.load(.acquire), app.now());
            if (fresh) {
                try d.upload();
                if (!saved) if (options.screenshot) |path| {
                    d.screenshot(path) catch |err| errorDialog(d.window, err);
                    saved = true;
                };
            }
            if (s.done.load(.acquire)) {
                if (!reported) {
                    reported = true;
                    finished_at = app.now();
                    s.stats.render_s = render_s;
                    s.stats.report(s.rom_crc);
                    status = if (s.failed.load(.acquire)) "ERROR" else "DONE";
                    if (s.failed.load(.acquire)) {
                        if (options.benchmark or options.exit_when_done) return error.SimulationFailed;
                        errorDialog(d.window, s.failure orelse error.SimulationFailed);
                    }
                }
                if ((options.exit_when_done or options.benchmark) and c.SDL_GetAudioStreamQueued(audio) == 0) {
                    c.SDL_Delay(100); // allow the final submitted device buffer to play
                    break;
                }
                if ((options.exit_when_done or options.benchmark) and app.now() - finished_at > 2) return error.AudioDeviceStalled;
            }
        }
        if (options.video_test) {
            pattern(&d.frame, tick);
            try d.upload();
            status = "DISPLAY TEST";
            if (tick == 0) if (options.screenshot) |path| try d.screenshot(path);
        }
        const draw_started = app.now();
        try d.draw(status, true);
        if (inspector) |view| try view.update(session);
        if (session) |s| if (s.measuring.load(.acquire) and !reported) {
            render_s += app.now() - draw_started;
        };
        tick += 1;
        if (options.video_test and tick >= options.frames) break;
        c.SDL_Delay(4);
    }
}
