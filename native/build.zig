const std = @import("std");
pub fn build(b: *std.Build) void {
    const target = b.standardTargetOptions(.{});
    const optimize = b.standardOptimizeOption(.{});
    const prefix = b.option([]const u8, "native-prefix", "SDL3 installation") orelse unreachable;
    const model = b.option([]const u8, "model-prefix", "Model installation") orelse unreachable;
    const split = b.option(bool, "split-model", "Link the experimental CPU/PPU model") orelse false;
    const module = b.createModule(.{ .root_source_file = b.path("src/main.zig"), .target = target, .optimize = optimize, .link_libc = true });
    module.addIncludePath(b.path("."));
    module.addIncludePath(.{ .cwd_relative = b.pathJoin(&.{ prefix, "include" }) });
    module.addLibraryPath(.{ .cwd_relative = b.pathJoin(&.{ prefix, "lib" }) });
    module.addLibraryPath(.{ .cwd_relative = b.pathJoin(&.{ model, if (target.result.os.tag == .windows) "lib" else "bin" }) });
    module.linkSystemLibrary("SDL3", .{});
    module.linkSystemLibrary(if (split) "famisoc_model_split" else "famisoc_model", .{});
    if (target.result.os.tag != .windows) {
        module.addRPathSpecial("$ORIGIN");
        module.addRPath(.{ .cwd_relative = b.pathJoin(&.{ prefix, "lib" }) });
    }
    const exe = b.addExecutable(.{ .name = "famisoc", .root_module = module });
    b.installArtifact(exe);
    const tests = b.addTest(.{ .root_module = b.createModule(.{ .root_source_file = b.path("src/core.zig"), .target = target, .optimize = optimize }) });
    const run = b.addRunArtifact(tests);
    b.step("test", "ROM, PCM, palette and viewport tests").dependOn(&run.step);
}
