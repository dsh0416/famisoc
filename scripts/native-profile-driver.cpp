// Linux-only diagnostic driver; not part of the simulator runtime.
// Compile with native/model.h, the model shared library and Valgrind headers.
// Deliberately accepts only the repository's 16 KiB horizontal fixture.
#include "model.h"
#include <valgrind/callgrind.h>
#include <algorithm>
#include <chrono>
#include <cstdint>
#include <fstream>
#include <iostream>
#include <iterator>
#include <memory>
#include <stdexcept>
#include <vector>

int main(int argc, char** argv) {
    try {
        if (argc != 2) throw std::runtime_error("Usage: profile-driver fixture.nes");
        std::ifstream file(argv[1], std::ios::binary);
        std::vector<uint8_t> rom((std::istreambuf_iterator<char>(file)), {});
        if (rom.size() != 16 + 16384 + 8192 || rom[0] != 'N' || rom[1] != 'E' ||
            rom[2] != 'S' || rom[3] != 0x1a || rom[4] != 1 || rom[5] != 1 ||
            rom[6] != 0 || rom[7] != 8 ||
            !std::all_of(rom.begin() + 8, rom.begin() + 16, [](uint8_t b) { return b == 0; }))
            throw std::runtime_error("Expected 16 KiB horizontal NES 2.0 fixture");
        std::unique_ptr<FamiModel, decltype(&fami_destroy)> model(fami_create(), fami_destroy);
        if (!model || fami_load(model.get(), rom.data() + 16, 16384,
                               rom.data() + 16 + 16384, 0))
            throw std::runtime_error("Model initialization failed");
        std::vector<uint16_t> pixels(FAMISOC_PIXELS);
        auto batch = std::make_unique<FamiBatch>();
        auto advance = [&](uint64_t dots) {
            while (dots) {
                if (fami_run(model.get(), uint32_t(std::min<uint64_t>(dots, 4096)),
                             pixels.data(), batch.get()) || batch->jammed || !batch->dots)
                    throw std::runtime_error("Model failed or jammed");
                dots -= batch->dots;
            }
        };
        advance(10738636); // round(2 * 236250000 / 44), outside instrumentation
        CALLGRIND_START_INSTRUMENTATION;
        advance(536932); // round(0.1 * 236250000 / 44)
        CALLGRIND_STOP_INSTRUMENTATION;
        CALLGRIND_DUMP_STATS;
        std::cout << "profile_dots=536932 cpu_cycles=" << batch->cpu_cycles
                  << " frames=" << batch->frames << " pc=" << batch->pc << '\n';
        auto snapshot = std::make_unique<FamiSnapshot>();
        const auto start = std::chrono::steady_clock::now();
        for (int i = 0; i < 100; ++i) {
            if (fami_snapshot(model.get(), snapshot.get()) ||
                snapshot->cpu_cycles != batch->cpu_cycles || snapshot->pc != batch->pc ||
                snapshot->frames != batch->frames || snapshot->cpu_state != batch->cpu_state)
                throw std::runtime_error("Snapshot changed model state");
        }
        const auto seconds = std::chrono::duration<double>(std::chrono::steady_clock::now() - start).count();
        std::cout << "snapshot_mean_ms=" << seconds * 10
                  << " (use native execution, not Valgrind, for timing)\n";
        return 0;
    } catch (const std::exception& e) {
        std::cerr << e.what() << '\n';
        return 1;
    }
}
