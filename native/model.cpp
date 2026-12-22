#include "model.h"
#include "power_on.hpp"
#include "VNativeConsole.h"
#include "verilated.h"
#include <memory>

struct FamiModel {
    FamiPowerOn power = defaultPower();
    VerilatedContext context;
    std::unique_ptr<VNativeConsole> top;
    uint32_t expected = 0;
    bool capturing = false;
    FamiModel() {
        context.threads(MODEL_THREADS);
        context.randReset(0);
        top = std::make_unique<VNativeConsole>(&context);
    }
    void tick() {
        top->clock = 0; top->eval(); context.timeInc(1);
        top->clock = 1; top->eval(); context.timeInc(1);
    }
};
uint32_t fami_abi() { return FAMISOC_ABI; }
uint32_t fami_threads() { return MODEL_THREADS; }
int fami_cpu_ram(FamiModel* m, uint8_t* bytes, uint32_t size) {
    if (!m || !bytes || size != 2048) return -1;
    try {
        auto& t = *m->top;
        for (uint32_t address = 0; address < size; ++address) {
            t.inspectCpuAddress = address; t.eval(); bytes[address] = t.inspectCpuData;
        }
        t.inspectCpuAddress = 0; t.eval();
        return 0;
    } catch (...) { return -2; }
}
int fami_snapshot(FamiModel* m, FamiSnapshot* out) {
    if (!m || !out) return -1;
    try {
        auto& t = *m->top;
        // Keep the existing clock level: eval must never introduce an edge.
        out->cpu_cycles = t.cpuCycles; out->cpu_state = t.cpuState;
        out->ppu_state = t.ppuState; out->pc = t.pc; out->jammed = t.jammed;
        out->frames = t.frames; out->nmis = t.nmis; out->vertical = t.vertical;
        for (uint32_t address = 0; address < 16384; ++address) {
            t.inspectAddress = address; t.eval(); out->vram[address] = t.inspectData;
        }
        t.inspectAddress = 0; t.eval();
        return 0;
    } catch (...) { return -2; }
}
FamiModel* fami_create() { try { return new FamiModel; } catch (...) { return nullptr; } }
void fami_destroy(FamiModel* m) { try { if(m) m->top->final(); delete m; } catch (...) {} }
static int resetConsole(FamiModel* m, bool soft) {
    if(!m) return -1;
    try {
        m->capturing = false; m->expected = 0;
        m->top->buttons1 = 0; m->top->buttons2 = 0;
        auto& t = *m->top;
        t.load = 0;
        t.reset = 1;
        t.power_softReset = soft;
        if (!soft) {
            preloadRam(t, m->power, [&] { m->tick(); });
            preloadPpu(m->power, [&](bool palette, unsigned index, uint8_t value) {
                t.power_address = index;
                t.power_data = value;
                t.power_loadOam = !palette;
                t.power_loadPalette = palette;
                m->tick();
            });
            t.power_loadOam = t.power_loadPalette = 0;
        }
        m->tick(); m->tick();
        t.power_softReset = t.reset = t.clock = 0;
        t.eval();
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

int fami_set_buttons(FamiModel* m, uint8_t pad1, uint8_t pad2) {
    if (!m) return -1;
    m->top->buttons1 = pad1; m->top->buttons2 = pad2;
    return 0;
}
int fami_load(FamiModel* m, const uint8_t* prg, uint32_t size, const uint8_t* chr, uint32_t vertical) {
    return chr ? fami_load_nrom(m, prg, size, chr, vertical, 0) : -1;
}
int fami_load_nrom(FamiModel* m, const uint8_t* prg, uint32_t size, const uint8_t* chr,
                   uint32_t vertical, uint32_t ramSize) {
    if (!m || !prg || (size != 16384 && size != 32768) || vertical > 1 ||
        (ramSize && ramSize != 2048 && ramSize != 4096 && ramSize != 8192)) return -1;
    try {
        auto& t = *m->top;
        configurePower(t, m->power);
        t.reset = 1; t.prg32 = size == 32768; t.vertical = vertical;
        t.prgRamMask = ramSize ? ramSize - 1 : 0;
        t.chrRam = !chr;
        t.load = 1;
        for(uint32_t bank = 0; bank < 2; ++bank) {
            t.loadChr = bank;
            const auto count = bank ? 8192u : size;
            for(uint32_t i = 0; i < count; ++i) {
                t.loadAddress = i; t.loadData = bank ? (chr ? chr[i] : 0) : prg[i]; m->tick();
            }
        }
        return power_on(m);
    } catch (...) { return -2; }
}
int fami_run(FamiModel* m, uint32_t dots, uint16_t* pixels, FamiBatch* out) {
    if(!m || !pixels || !out || dots == 0 || dots > FAMISOC_BATCH_DOTS) return -1;
    try {
        auto& t = *m->top;
        out->dots = out->sample_count = out->event_count = 0;
        out->frame_complete = 0;
        for(uint32_t i = 0; i < dots; ++i) {
            t.clock = 0; t.eval();
            if(t.jammed || m->context.gotFinish()) break;
            if(t.pixelValid) {
                if(t.frameStart) { if(m->capturing) return -3; m->capturing = true; m->expected = 0; }
                if(m->capturing) {
                    const uint32_t pos = uint32_t(t.pixelY) * 256 + t.pixelX;
                    if(pos != m->expected || pos >= FAMISOC_PIXELS) return -3;
                    pixels[pos] = t.pixel; ++m->expected;
                    if(t.frameEnd) {
                        if(m->expected != FAMISOC_PIXELS) return -3;
                        m->capturing = false; out->frame_complete = 1;
                    }
                }
            }
            if(t.sampleValid) {
                if(out->sample_count == 64) return -4;
                out->samples[out->sample_count++] = t.sampleRecord;
            }
            if(t.apuWrite) {
                if(out->event_count == 2048) return -4;
                auto& e = out->events[out->event_count++];
                e.cycle = t.cpuCycles; e.address = t.apuAddress; e.data = t.apuData;
            }
            m->context.timeInc(1); t.clock = 1; t.eval(); m->context.timeInc(1);
            ++out->dots;
            if(out->frame_complete) break;
        }
        out->cpu_cycles = t.cpuCycles; out->cpu_state = t.cpuState; out->frames = t.frames; out->nmis = t.nmis;
        out->pc = t.pc; out->jammed = t.jammed || m->context.gotFinish();
        return 0;
    } catch (...) { return -2; }
}
