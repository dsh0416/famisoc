#pragma once
#include "model.h"
#include "VSplitCpuConsole.h"
#include "VSplitPpuConsole.h"
#include <memory>

struct SplitWorker;
void bindSplitContext(VerilatedContext& context);

struct FamiModel {
    VerilatedContext cpuContext;
    VerilatedContext ppuContext;
    std::unique_ptr<VSplitCpuConsole> cpu;
    std::unique_ptr<VSplitPpuConsole> ppu;
    bool capturing = false;
    uint32_t expected = 0;
    unsigned nmiGuard = 0;
    int workers = 1;
    std::shared_ptr<SplitWorker> worker;

    FamiModel();
};
