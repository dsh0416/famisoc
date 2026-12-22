#include "split_model.hpp"
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <stdexcept>

namespace {
// Verilator 5.052 also writes a process-wide fallback pointer when binding
// thread-local context or constructing/destroying a VerilatedContext.
std::mutex contextBinding;

void deleteModel(FamiModel* model) {
    std::lock_guard lock(contextBinding);
    delete model;
}
}

void bindSplitContext(VerilatedContext& context) {
    std::lock_guard lock(contextBinding);
    Verilated::threadContextp(&context);
}

FamiModel::FamiModel() {
    if (const char* value = std::getenv("FAMISOC_SPLIT_CPU_FOLD")) {
        if (std::strcmp(value, "0") == 0) foldCpuCycles = false;
        else if (std::strcmp(value, "1") != 0) {
            throw std::invalid_argument("FAMISOC_SPLIT_CPU_FOLD must be 0 or 1");
        }
    }
    if (const char* value = std::getenv("FAMISOC_SPLIT_WORKERS")) {
        if (std::strcmp(value, "2") == 0) workers = 2;
        else if (std::strcmp(value, "1") != 0) {
            throw std::invalid_argument("FAMISOC_SPLIT_WORKERS must be 1 or 2");
        }
    }
    cpuContext.threads(1);
    ppuContext.threads(1);
    cpuContext.randReset(0);
    ppuContext.randReset(0);
    // fami_create holds contextBinding through both constructors.
    Verilated::threadContextp(&cpuContext);
    cpu = std::make_unique<VSplitCpuConsole>(&cpuContext);
    Verilated::threadContextp(&ppuContext);
    ppu = std::make_unique<SplitPpu>(&ppuContext);
}

namespace {
// ROM loading and reset keep both domains in reset with an idle PPU bus.
template <class Top>
void resetTick(VerilatedContext& context, Top& top) {
    top.clock = 0;
    top.eval();
    context.timeInc(1);
    top.clock = 1;
    top.eval();
    context.timeInc(1);
}

void holdReset(FamiModel& m) {
    m.worker.reset();
    m.cpu->reset = 1;
    m.cpu->requestFold = 0;
    m.ppu->reset = 1;
    m.cpu->ppuReadData = 0;
    m.cpu->ppuReadMask = 0;
    m.cpu->ppuNmi = 0;
    m.ppu->ppuAddress = 0x2000;
    m.ppu->ppuWriteData = 0;
    m.ppu->ppuReadStart = 0;
    m.ppu->ppuWriteStart = 0;
    m.ppu->ppuRead = 0;
    m.ppu->ppuWrite = 0;
}
}

uint32_t fami_abi() { return FAMISOC_ABI; }
uint32_t fami_threads() { return 1; }

FamiModel* fami_create() {
    try {
        std::lock_guard lock(contextBinding);
        return new FamiModel;
    }
    catch (...) { return nullptr; }
}

void fami_destroy(FamiModel* model) {
    try {
        std::unique_ptr<FamiModel, decltype(&deleteModel)> m(model, deleteModel);
        if (!m) return;
        m->worker.reset();
        bindSplitContext(m->cpuContext);
        m->cpu->final();
        m->cpu.reset();
        bindSplitContext(m->ppuContext);
        m->ppu->final();
        m->ppu.reset();
    } catch (...) {}
}

static int resetConsole(FamiModel* m, bool soft) {
    if (!m) return -1;
    try {
        holdReset(*m);
        m->cpu->power_softReset = soft;
        m->ppu->softReset = soft;
        m->ppu->reset = !soft || m->cpu->power_nesMode;
        m->capturing = false;
        m->expected = 0;
        m->nmiGuard = 0;
        m->cpu->buttons1 = m->cpu->buttons2 = 0;
        m->cpu->load = m->ppu->load = 0;
        bindSplitContext(m->cpuContext);
        if (!soft) preloadRam(*m->cpu, m->power, [&] { resetTick(m->cpuContext, *m->cpu); });
        resetTick(m->cpuContext, *m->cpu);
        resetTick(m->cpuContext, *m->cpu);
        m->cpu->power_softReset = 0;
        m->cpu->reset = m->cpu->clock = 0;
        m->cpu->eval();
        bindSplitContext(m->ppuContext);
        if (!soft) {
            preloadPpu(m->power, [&](bool palette, unsigned index, uint8_t value) {
                m->ppu->loadAddress = index;
                m->ppu->loadData = value;
                m->ppu->loadOam = !palette;
                m->ppu->loadPalette = palette;
                resetTick(m->ppuContext, *m->ppu);
            });
            m->ppu->loadOam = m->ppu->loadPalette = 0;
        }
        resetTick(m->ppuContext, *m->ppu);
        resetTick(m->ppuContext, *m->ppu);
        m->ppu->softReset = 0;
        m->ppu->reset = m->ppu->clock = 0;
        m->ppu->eval();
        return 0;
    } catch (...) { return -2; }
}

int fami_set_power(FamiModel* m, const FamiPowerOn* power) {
    if (!m || !power || !validPower(*power)) return -1;
    m->power = *power;
    return 0;
}

static int power_on(FamiModel* m) { return resetConsole(m, false); }
int fami_reset(FamiModel* m) { return resetConsole(m, true); }

int fami_load(FamiModel* m, const uint8_t* prg, uint32_t size, const uint8_t* chr, uint32_t vertical) {
    return chr ? fami_load_nrom(m, prg, size, chr, vertical, 0) : -1;
}

int fami_load_nrom(FamiModel* m, const uint8_t* prg, uint32_t size, const uint8_t* chr,
                   uint32_t vertical, uint32_t ramSize) {
    if (!m || !prg || (size != 16384 && size != 32768) || vertical > 1 ||
        (ramSize && ramSize != 2048 && ramSize != 4096 && ramSize != 8192)) return -1;
    try {
        holdReset(*m);
        configurePower(*m->cpu, m->power);
        m->ppu->powerFlags = m->power.ppu_flags;
        m->cpu->prg32 = size == 32768;
        m->cpu->prgRamMask = ramSize ? ramSize - 1 : 0;
        m->ppu->chrRam = !chr;
        m->ppu->vertical = vertical;
        // Preserve the reference model's reset edge count, including clocks
        // used for loading the other domain's memory.
        bindSplitContext(m->cpuContext);
        for (uint32_t i = 0; i < size + 8192; ++i) {
            m->cpu->load = i < size;
            if (m->cpu->load) {
                m->cpu->loadAddress = i;
                m->cpu->loadData = prg[i];
            }
            resetTick(m->cpuContext, *m->cpu);
        }
        bindSplitContext(m->ppuContext);
        for (uint32_t i = 0; i < size + 8192; ++i) {
            m->ppu->load = i >= size;
            if (m->ppu->load) {
                m->ppu->loadAddress = i - size;
                m->ppu->loadData = chr ? chr[i - size] : 0;
            }
            resetTick(m->ppuContext, *m->ppu);
        }
        return power_on(m);
    } catch (...) { return -2; }
}

int fami_set_buttons(FamiModel* m, uint8_t pad1, uint8_t pad2) {
    if (!m) return -1;
    m->cpu->buttons1 = pad1;
    m->cpu->buttons2 = pad2;
    return 0;
}

int fami_cpu_ram(FamiModel* m, uint8_t* bytes, uint32_t size) {
    if (!m || !bytes || size != 2048) return -1;
    try {
        bindSplitContext(m->cpuContext);
        auto& cpu = *m->cpu;
        for (uint32_t address = 0; address < size; ++address) {
            cpu.inspectCpuAddress = address;
            cpu.eval();
            bytes[address] = cpu.inspectCpuData;
        }
        cpu.inspectCpuAddress = 0;
        cpu.eval();
        return 0;
    } catch (...) { return -2; }
}

int fami_snapshot(FamiModel* m, FamiSnapshot* out) {
    if (!m || !out) return -1;
    try {
        auto& cpu = *m->cpu;
        auto& ppu = *m->ppu;
        // Status for inspection includes the current $2002 bus phase. Bring
        // combinational inputs up to date without changing either clock.
        bindSplitContext(m->ppuContext);
        ppu.ppuAddress = cpu.ppuAddress;
        ppu.ppuWriteData = cpu.ppuWriteData;
        ppu.ppuReadStart = cpu.ppuReadStart;
        ppu.ppuWriteStart = cpu.ppuWriteStart;
        ppu.ppuRead = cpu.ppuRead;
        ppu.ppuWrite = cpu.ppuWrite;
        ppu.eval();
        out->cpu_cycles = cpu.cpuCycles;
        out->cpu_state = cpu.cpuState;
        out->pc = cpu.pc;
        out->jammed = cpu.jammed;
        out->ppu_state = ppu.ppuState;
        out->frames = ppu.frames;
        out->nmis = ppu.nmis;
        out->vertical = ppu.vertical;
        for (uint32_t address = 0; address < sizeof(out->vram); ++address) {
            ppu.inspectAddress = address;
            ppu.eval();
            out->vram[address] = ppu.inspectData;
        }
        ppu.inspectAddress = 0;
        ppu.eval();
        return 0;
    } catch (...) { return -2; }
}
