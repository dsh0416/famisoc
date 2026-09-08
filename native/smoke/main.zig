const std = @import("std");
extern fn native_smoke() c_int;
pub fn main() !void {
    if(native_smoke()!=3) return error.NativeSmokeFailed;
    std.debug.print("Native Verilator -> shared library -> Zig smoke PASSED\n",.{});
}
