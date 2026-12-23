#include "fast_ppu.hpp"
#include "VSplitPpuConsole.h"

#include <array>
#include <bit>
#include <charconv>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <string_view>

namespace {
constexpr int chrSize = 8192;
constexpr int setupStart = 90000; // Past pre-render dot 1 on the initial frame.
constexpr int setupEnd = setupStart + 48000;
constexpr int warmReset = 491211;
constexpr int quietStart = warmReset + setupStart + 3000;
constexpr int comparisonDots = 2400000;

struct Bus {
    uint16_t address{};
    uint8_t data{};
    bool read{}, write{};
};

struct Stimulus {
    uint32_t state;
    const bool chrRam = (state & 1) != 0;
    Bus bus{};
    uint16_t inspect{};
    uint8_t chrByte{};

    uint32_t random() {
        state ^= state << 13;
        state ^= state >> 17;
        state ^= state << 5;
        return state;
    }

    // One CPU transaction spans three PPU dots. Set up both pattern planes,
    // palettes, nametables and sprite memory before enabling rendering.
    void advance(int step) {
        chrByte = static_cast<uint8_t>(random());
        inspect = random() & 0x3fff;
        if (step < 0 || step % 3 != 0) return;
        const uint32_t bits = random();
        const uint8_t data = static_cast<uint8_t>(bits >> 18);
        if (step == warmReset) {
            bus = {};
        } else if (step < setupStart) {
            // Exercise the locked registers before setting up the renderer.
            bus = {static_cast<uint16_t>(step / 3 % 8), data, false, true};
        } else if (step < setupStart + 768) {
            bus = {4, data, false, true};
        } else if (step < setupEnd) {
            const unsigned slot = (step - setupStart - 768) / 3;
            if (slot == 0) bus = {6, 0x3f, false, true};
            else if (slot == 1) bus = {6, 0, false, true};
            else if (slot >= 3 && slot < 35)
                bus = {7, static_cast<uint8_t>(slot * 3), false, true};
            else if (slot == 35) bus = {6, 0x20, false, true};
            else if (slot == 36) bus = {6, 0, false, true};
            else if (slot >= 38 && slot < 2086) bus = {7, data, false, true};
            else if (slot == 2086 || slot == 2087) bus = {6, 0, false, true};
            else if (slot == 2088) bus = {0, 0x80, false, true};
            else if (slot == 2089) bus = {1, 0x1e, false, true};
            else bus = {};
        } else if (step == quietStart - 6) bus = {1, 0x1e, false, true};
        else if (step == quietStart - 3) bus = {0, 0x80, false, true};
        else if (step < quietStart) {
            bus = {static_cast<uint16_t>((bits >> 12) & 7), data, (bits & 7) == 1, (bits & 7) == 0};
        } else {
            // Keep inspecting the registers after the open bus ages out.
            bus = {static_cast<uint16_t>((bits >> 12) & 7), 0, false, false};
        }
    }

    template<class Ppu>
    void drive(Ppu& ppu, int step) const {
        ppu.reset = step < 0 || step == warmReset;
        ppu.softReset = step == warmReset;
        ppu.powerFlags = 0xa1;
        ppu.loadOam = step < 0 && step >= -256;
        ppu.loadPalette = step < 0 && step >= -32;
        ppu.chrRam = chrRam;
        ppu.load = step < 0;
        ppu.loadAddress = static_cast<unsigned>(step) & (chrSize - 1);
        ppu.loadData = chrByte;
        ppu.mirroring = step < warmReset ? 1 : (step / 2137) % 5;
        ppu.chrBanks = step < warmReset ? 0x0706050403020100ull : 0x0005030104070206ull;
        ppu.inspectAddress = inspect;
        ppu.ppuAddress = 0x2000 | bus.address;
        ppu.ppuWriteData = bus.data;
        ppu.ppuReadStart = bus.read && step % 3 == 0;
        ppu.ppuWriteStart = bus.write && step % 3 == 0;
        ppu.ppuRead = bus.read && step % 3 == 2;
        ppu.ppuWrite = bus.write && step % 3 == 2;
    }
};

constexpr std::array portNames{"inspectData", "ppuReadData", "ppuReadMask", "ppuNmi",
    "dot", "scanline", "ppuState", "pixelValid", "pixelX", "pixelY", "pixel",
    "frameStart", "frameEnd", "frames", "nmis", "ppuA12"};

template<class Ppu>
std::array<uint64_t, portNames.size()> outputs(const Ppu& p) {
    return {p.inspectData, p.ppuReadData, p.ppuReadMask, p.ppuNmi,
            p.dot, p.scanline, p.ppuState, p.pixelValid, p.pixelX, p.pixelY,
            p.pixel, p.frameStart, p.frameEnd, p.frames, p.nmis, p.ppuA12};
}

bool match(const VSplitPpuConsole& reference, const FastPpu& candidate, uint32_t seed, int step) {
    const auto expected = outputs(reference);
    const auto actual = outputs(candidate);
    if (actual == expected) return true;
    for (unsigned i = 0; i < portNames.size(); ++i) {
        if (actual[i] != expected[i]) {
            std::fprintf(stderr, "seed %u, dot %d, clock %u, raster %u/%u, register $%04x, "
                "%s got %llx, RTL %llx\n", seed, step, unsigned(reference.clock), reference.scanline,
                reference.dot, reference.ppuAddress, portNames[i],
                static_cast<unsigned long long>(actual[i]), static_cast<unsigned long long>(expected[i]));
        }
    }
    return false;
}

bool compare(VerilatedContext& context, uint32_t seed) {
    VSplitPpuConsole reference(&context);
    FastPpu candidate(&context);
    // Before the first reset edge, snapshots and register reads see the
    // Verilator power-on state. Inspect each register without clocking it.
    if (!match(reference, candidate, seed, -chrSize - 1)) return false;
    for (unsigned reg = 0; reg < 8; ++reg) {
        reference.ppuAddress = candidate.ppuAddress = 0x2000 | reg;
        reference.ppuRead = candidate.ppuRead = true;
        reference.eval();
        candidate.eval();
        if (!match(reference, candidate, seed, -chrSize - 1)) return false;
    }
    Stimulus inputs{seed};
    uint64_t colors = 0;
    bool zeroHit = false, overflow = false;
    for (int step = -chrSize; step < comparisonDots; ++step) {
        inputs.advance(step);
        inputs.drive(reference, step);
        inputs.drive(candidate, step);
        for (int edge = 0; edge < 2; ++edge) {
            reference.clock = edge;
            candidate.clock = edge;
            reference.eval();
            candidate.eval();
            if (!match(reference, candidate, seed, step)) return false;
            if (candidate.pixelValid) colors |= uint64_t{1} << (candidate.pixel & 63);
            zeroHit |= (candidate.ppuState >> 55) & 1;
            if (step >= setupStart) overflow |= (candidate.ppuState >> 54) & 1;
        }
    }
    std::printf("%d dots matched on both clock levels, seed %u, %d colors, "
                "sprite zero hit %d, overflow %d\n", comparisonDots, seed, std::popcount(colors), zeroHit, overflow);
    return true;
}

template<class Ppu>
uint64_t benchmark(VerilatedContext& context, uint32_t seed, const char* name) {
    Ppu ppu(&context);
    Stimulus inputs{seed};
    for (int step = -chrSize; step < setupEnd; ++step) {
        inputs.advance(step);
        inputs.drive(ppu, step);
        ppu.clock = 0;
        ppu.eval();
        ppu.clock = 1;
        ppu.eval();
    }
    constexpr int dots = 5369318 * 4;
    uint64_t checksum = 0;
    const auto start = std::chrono::steady_clock::now();
    for (int i = 0; i < dots; ++i) {
        ppu.clock = 0;
        ppu.eval();
        ppu.clock = 1;
        ppu.eval();
        if (ppu.pixelValid) checksum = (checksum << 7) ^ (checksum >> 57) ^ ppu.pixel;
    }
    const double seconds = std::chrono::duration<double>(std::chrono::steady_clock::now() - start).count();
    std::printf("%s %.2f Mdot/s, %.2fx NTSC PPU, %u frames, pixel checksum %016llx\n",
                name, dots / seconds / 1e6, 4 / seconds, unsigned(ppu.frames), static_cast<unsigned long long>(checksum));
    return checksum;
}
}

int main(int argc, char** argv) {
    const bool timing = argc >= 2 && std::string_view(argv[1]) == "--benchmark";
    const int seedArg = timing ? 2 : 1;
    uint32_t seed = 218135;
    if (argc > seedArg) {
        const std::string_view arg = argv[seedArg];
        const auto parsed = std::from_chars(arg.data(), arg.data() + arg.size(), seed);
        if (!seed || parsed.ec != std::errc{} || parsed.ptr != arg.data() + arg.size() || argc != seedArg + 1) {
            std::fprintf(stderr, "Usage: %s [--benchmark] [positive decimal seed]\n", argv[0]);
            return 2;
        }
    }
    VerilatedContext context;
    context.threads(1);
    if (timing) {
        const auto rtl = benchmark<VSplitPpuConsole>(context, seed, "RTL");
        const auto software = benchmark<FastPpu>(context, seed, "software");
        return rtl == software ? 0 : 1;
    }
    return compare(context, seed) ? 0 : 1;
}
