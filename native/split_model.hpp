#pragma once
#include "cartridge.hpp"
#include "power_on.hpp"
#include "VSplitCpuConsole.h"
#ifdef FAMISOC_SOFTWARE_PPU
#include "fast_ppu.hpp"
using SplitPpu = FastPpu;
#else
#include "VSplitPpuConsole.h"
using SplitPpu = VSplitPpuConsole;
#endif
#include <memory>

struct SplitWorker;
void bindSplitContext(VerilatedContext& context);

struct FamiModel {
    FamiPowerOn power = defaultPower();
    VerilatedContext cpuContext;
    VerilatedContext ppuContext;
    std::unique_ptr<VSplitCpuConsole> cpu;
    std::unique_ptr<SplitPpu> ppu;
    bool capturing = false;
    bool canRestore = false;
    uint32_t expected = 0;
    unsigned nmiGuard = 0;
    bool foldCpuCycles = true;
    int workers = 1;
    std::shared_ptr<SplitWorker> worker;

    FamiModel();
};
