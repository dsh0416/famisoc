//! Raw PRG-NVRAM beside a cartridge image. A session owns its initial
//! contents so opening or inspecting a game never rewrites its save.
const std = @import("std");
const Battery = @This();

path: []u8,
initial: []u8,
present: bool,

pub fn open(dir: std.Io.Dir, io: std.Io, alloc: std.mem.Allocator, rom: []const u8, size: usize) !Battery {
    const base = if (std.ascii.endsWithIgnoreCase(rom, ".nes")) rom[0 .. rom.len - 4] else rom;
    const path = try std.fmt.allocPrint(alloc, "{s}.sav", .{base});
    errdefer alloc.free(path);
    const data = try alloc.alloc(u8, size + 1);
    errdefer alloc.free(data);
    const present = try read(dir, io, path, data);
    if (!present) @memset(data, 0);
    return .{ .path = path, .initial = data, .present = present };
}

pub fn deinit(self: Battery, alloc: std.mem.Allocator) void {
    alloc.free(self.path);
    alloc.free(self.initial);
}

pub fn bytes(self: Battery) []u8 {
    return self.initial[0 .. self.initial.len - 1];
}

// Reading one extra byte distinguishes a full save from a larger file.
fn read(dir: std.Io.Dir, io: std.Io, path: []const u8, buffer: []u8) !bool {
    const data = dir.readFile(io, path, buffer) catch |err| switch (err) {
        error.FileNotFound => return false,
        else => return err,
    };
    if (data.len + 1 != buffer.len) return error.InvalidSaveSize;
    return true;
}

fn store(self: Battery, dir: std.Io.Dir, io: std.Io, data: []const u8) !void {
    const original = self.bytes();
    if (data.len != original.len) return error.InvalidSaveSize;
    if (std.mem.eql(u8, data, original)) return;
    var file = try dir.createFileAtomic(io, self.path, .{ .replace = self.present });
    defer file.deinit(io);
    try file.file.writeStreamingAll(io, data);
    try file.file.sync(io);
    if (self.present) {
        var disk: [8193]u8 = undefined;
        if (!try read(dir, io, self.path, disk[0..self.initial.len]) or
            !std.mem.eql(u8, disk[0..original.len], original)) return error.SaveChangedOnDisk;
        try file.replace(io);
    } else {
        try file.link(io);
    }
}

// If another writer took the save slot, preserve both versions. The
// caller owns the returned path and should show it before switching ROMs.
pub fn commit(self: Battery, dir: std.Io.Dir, io: std.Io, alloc: std.mem.Allocator, data: []const u8) !?[:0]u8 {
    self.store(dir, io, data) catch |err| switch (err) {
        error.SaveChangedOnDisk, error.InvalidSaveSize, error.PathAlreadyExists => {
            var nonce: u64 = undefined;
            io.random(std.mem.asBytes(&nonce));
            const path = try std.fmt.allocPrintSentinel(alloc, "{s}.recovery-{x}", .{ self.path, nonce }, 0);
            errdefer alloc.free(path);
            var recovery = self;
            recovery.path = path;
            recovery.present = false; // Atomic.link refuses to overwrite any existing file.
            try recovery.store(dir, io, data);
            return path;
        },
        else => return err,
    };
    return null;
}

test "battery RAM roundtrip, changed and wrong-sized saves" {
    const io = std.testing.io;
    const alloc = std.testing.allocator;
    var tmp = std.testing.tmpDir(.{});
    defer tmp.cleanup();
    const first = try open(tmp.dir, io, alloc, "game.NES", 8192);
    defer first.deinit(alloc);
    try std.testing.expect(!first.present);
    try std.testing.expectEqualStrings("game.sav", first.path);
    var data: [8192]u8 = @splat(0);
    try first.store(tmp.dir, io, &data);
    data[8191] = 0x5a;
    try first.store(tmp.dir, io, &data);
    const second = try open(tmp.dir, io, alloc, "game.NES", 8192);
    defer second.deinit(alloc);
    try std.testing.expectEqualSlices(u8, &data, second.bytes());
    data[0] = 0xa5;
    try second.store(tmp.dir, io, &data);
    try std.testing.expectError(error.SaveChangedOnDisk, second.store(tmp.dir, io, &data));
    try std.testing.expectError(error.InvalidSaveSize, open(tmp.dir, io, alloc, "game.NES", 2048));
    var disk: [8192]u8 = undefined;
    try std.testing.expectEqualSlices(u8, &data, try tmp.dir.readFile(io, "game.sav", &disk));
}

test "an external save change preserves both versions" {
    const io = std.testing.io;
    const alloc = std.testing.allocator;
    var tmp = std.testing.tmpDir(.{});
    defer tmp.cleanup();
    const external: [2048]u8 = @splat(0x5a);
    const progress: [2048]u8 = @splat(0x7e);
    var disk: [2048]u8 = undefined;
    const missing = try open(tmp.dir, io, alloc, "game.nes", progress.len);
    defer missing.deinit(alloc);
    try tmp.dir.writeFile(io, .{ .sub_path = missing.path, .data = &external });
    const loaded = try open(tmp.dir, io, alloc, "game.nes", progress.len);
    defer loaded.deinit(alloc);
    const path = (try missing.commit(tmp.dir, io, alloc, &progress)).?;
    defer alloc.free(path);
    try std.testing.expectEqualSlices(u8, &external, try tmp.dir.readFile(io, missing.path, &disk));
    try std.testing.expectEqualSlices(u8, &progress, try tmp.dir.readFile(io, path, &disk));
    try tmp.dir.writeFile(io, .{ .sub_path = loaded.path, .data = "changed" });
    const next = (try loaded.commit(tmp.dir, io, alloc, &progress)).?;
    defer alloc.free(next);
    try std.testing.expectEqualStrings("changed", try tmp.dir.readFile(io, loaded.path, &disk));
    try std.testing.expectEqualSlices(u8, &progress, try tmp.dir.readFile(io, next, &disk));
}
