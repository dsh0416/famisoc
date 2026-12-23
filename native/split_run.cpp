#include "split_model.hpp"
#include "split_clock.hpp"
#include <algorithm>
#include <array>
#include <atomic>
#include <exception>
#include <latch>
#include <thread>

namespace {
struct CaptureError { int code; };

// With two RTL models the active context follows the domain being evaluated.
// The software PPU only touches its own state. Its caller can keep the CPU
// context bound from entry to fami_run until it returns.
inline void bindRunContext(VerilatedContext& context) {
#ifndef FAMISOC_SOFTWARE_PPU
    bindSplitContext(context);
#endif
}

struct PpuBus {
    uint64_t chrBanks;
    uint8_t mirroring;
    uint16_t address;
    uint8_t data, readStart, writeStart, read, write;

    PpuBus() = default;
    explicit PpuBus(const VSplitCpuConsole& c)
        : chrBanks(c.chrBanks), mirroring(c.mirroring), address(c.ppuAddress), data(c.ppuWriteData), readStart(c.ppuReadStart),
          writeStart(c.ppuWriteStart), read(c.ppuRead), write(c.ppuWrite) {}

    void drive(SplitPpu& p) const {
        p.chrBanks = chrBanks;
        p.mirroring = mirroring;
        p.ppuAddress = address;
        p.ppuWriteData = data;
        p.ppuReadStart = readStart;
        p.ppuWriteStart = writeStart;
        p.ppuRead = read;
        p.ppuWrite = write;
    }
    bool canChangeNmi(bool vblankLine) const {
        if (!vblankLine) return false;
        return ((address & 7) == 0 && (writeStart || write)) ||
               ((address & 7) == 2 && readStart);
    }
};

void captureCpu(const VSplitCpuConsole& c, FamiBatch& out) {
    if (c.sampleValid) {
        if (out.sample_count == std::size(out.samples)) throw CaptureError{-4};
        out.samples[out.sample_count++] = c.sampleRecord;
    }
    if (c.apuWrite) {
        if (out.event_count == std::size(out.events)) throw CaptureError{-4};
        auto& event = out.events[out.event_count++];
        event.cycle = c.cpuCycles;
        event.address = c.apuAddress;
        event.data = c.apuData;
    }
}

void capturePixel(FamiModel& m, uint16_t* pixels, FamiBatch& out) {
    const auto& p = *m.ppu;
    if (!p.pixelValid) return;
    if (p.frameStart) {
        if (m.capturing) throw CaptureError{-3};
        m.capturing = true;
        m.expected = 0;
    }
    if (!m.capturing) return;
    const uint32_t pos = uint32_t(p.pixelY) * 256 + p.pixelX;
    if (pos != m.expected || pos >= FAMISOC_PIXELS) throw CaptureError{-3};
    pixels[pos] = p.pixel;
    ++m.expected;
    if (p.frameEnd) {
        if (m.expected != FAMISOC_PIXELS) throw CaptureError{-3};
        m.capturing = false;
        out.frame_complete = 1;
    }
}

template<class Top>
void rising(Top& top, VerilatedContext& context) {
    context.timeInc(1);
    splitclock::rise(top);
    context.timeInc(1);
}

// All reads that need a reply, possible NMI changes, and the odd-frame skip
// meet here. Save both inputs before clocking either side.
void coupledDot(FamiModel& m, uint16_t* pixels, FamiBatch& out) {
    auto& c = *m.cpu;
    auto& p = *m.ppu;
    bindRunContext(m.cpuContext);
    const bool foldChanged = c.requestFold;
    c.requestFold = 0;
    splitclock::lower(c, foldChanged);
    const PpuBus bus(c);
    const bool vblankLine = p.scanline >= 241;
    bus.drive(p);
    bindRunContext(m.ppuContext);
    splitclock::prepareReply(p);
    const bool replyChanged = c.ppuReadData != p.ppuReadData || c.ppuReadMask != p.ppuReadMask ||
                              bool(c.ppuNmi) != bool(p.ppuNmi) || bool(c.ppuA12) != bool(p.ppuA12);
    c.ppuA12 = p.ppuA12;
    c.ppuReadData = p.ppuReadData;
    c.ppuReadMask = p.ppuReadMask;
    c.ppuNmi = p.ppuNmi;
    capturePixel(m, pixels, out);
    rising(p, m.ppuContext);
    bindRunContext(m.cpuContext);
    if (replyChanged) splitclock::lower(c, true);
    captureCpu(c, out);
    rising(c, m.cpuContext);
    ++out.dots;
    if (bus.canChangeNmi(vblankLine)) m.nmiGuard = 2;
    else if (m.nmiGuard) --m.nmiGuard;
}

// A block is committed by the CPU before the PPU can consume it. Only dots
// with bus strobes or mapping changes need a payload. Never coalesce two OAM DMA writes.
constexpr unsigned blockSize = 256;
struct BusEvent { unsigned offset; PpuBus bus; };
struct Block {
    unsigned dots = 0, events = 0;
    std::array<BusEvent, blockSize> bus;
};

void renderBlock(FamiModel& m, const Block& block, uint16_t* pixels, FamiBatch& out) {
    auto& p = *m.ppu;
    unsigned event = 0;
    bool previousStrobe = true; // Inputs may have changed at the preceding block boundary.
    for (unsigned i = 0; i < block.dots; ++i) {
        const bool strobe = event < block.events && block.bus[event].offset == i;
        if (strobe) {
            block.bus[event++].bus.drive(p);
        } else {
            p.ppuReadStart = p.ppuWriteStart = p.ppuRead = p.ppuWrite = 0;
        }
        splitclock::lower(p, strobe || previousStrobe);
        previousStrobe = strobe;
        capturePixel(m, pixels, out);
        rising(p, m.ppuContext);
    }
}

// Never cross frame publication, an autonomous NMI transition, or the
// variable-length pre-render line. Register-driven NMI changes stop the CPU
// within a block; the next two dots flush the PPU's NMI delay register.
unsigned independentDots(const FamiModel& m) {
    const unsigned line = m.ppu->scanline, dot = m.ppu->dot;
    // MMC3 IRQ and MMC1 SNROM/SUROM address selection depend on PPU
    // address pins, even on dots with no CPU register strobes.
    if (m.cpu->config_mapper == 4 || (m.cpu->config_mapper == 1 && m.cpu->config_chrRam)) return 0;
    if (m.nmiGuard || line == 241 || line == 261) return 0;
    if (line < 239 || (line == 239 && dot <= 256))
        return (239 - line) * 341 + 257 - dot;
    const unsigned endLine = line <= 240 ? 241 : 261;
    return (endLine - line) * 341 - dot;
}
} // namespace

// At most one block in flight. Its storage and output buffers remain owned
// by fami_run until wait() acquires the worker's completion.
struct SplitWorker {
    FamiModel& model;
    enum State { idle, ready, stop };
    std::atomic<State> state{idle};
    std::latch started{1};
    const Block* block = nullptr;
    uint16_t* pixels = nullptr;
    FamiBatch* out = nullptr;
    std::exception_ptr failure;
    std::thread thread;

    explicit SplitWorker(FamiModel& m) : model(m), thread([this] {
        bindRunContext(model.ppuContext);
        started.count_down();
        for (;;) {
            state.wait(idle, std::memory_order_acquire);
            if (state.load(std::memory_order_acquire) == stop) return;
            try { renderBlock(model, *block, pixels, *out); }
            catch (...) { failure = std::current_exception(); }
            state.store(idle, std::memory_order_release);
            state.notify_one();
        }
    }) { started.wait(); }

    void wait() {
        state.wait(ready, std::memory_order_acquire);
        if (failure) std::rethrow_exception(failure);
    }
    void submit(const Block& next, uint16_t* dst, FamiBatch& batch) {
        block = &next;
        pixels = dst;
        out = &batch;
        state.store(ready, std::memory_order_release);
        state.notify_one();
    }
    ~SplitWorker() {
        state.store(stop, std::memory_order_release);
        state.notify_one();
        thread.join();
    }
};

namespace {
// Returns early at a dependent read, NMI-sensitive access or jam. Short
// prefixes (e.g. status polling loops) are cheaper to replay on this thread.
void advanceIndependent(FamiModel& m, unsigned limit, uint16_t* pixels, FamiBatch& out) {
    Block blocks[2];
    unsigned slot = 0;
    bool pending = false;
    auto& c = *m.cpu;
    // independentDots stops before lines 241 and 261. Throughout a visible
    // or post-render span, vblank and both stages of the NMI delay are clear.
    // Register strobes still reach the renderer at their original offsets.
    const bool vblankLine = m.ppu->scanline >= 241;
    bool nmiChanged = bool(c.ppuNmi) != bool(m.ppu->ppuNmi);
    c.ppuNmi = m.ppu->ppuNmi;
    try {
        while (limit) {
            auto& block = blocks[slot];
            block.dots = block.events = 0;
            const unsigned target = std::min(limit, blockSize);
            bindRunContext(m.cpuContext);
            while (block.dots < target) {
                const bool requestFold = m.foldCpuCycles && target - block.dots >= 3;
                const bool inputsChanged = nmiChanged || requestFold != bool(c.requestFold);
                nmiChanged = false;
                c.requestFold = requestFold;
                splitclock::lower(c, inputsChanged);
                const PpuBus bus(c);
                if (c.jammed || m.cpuContext.gotFinish() || bus.read || bus.canChangeNmi(vblankLine)) break;
                // A bank write at M2 takes effect on the following dot. Keep
                // each block self-contained when the PPU worker trails the CPU.
                const bool remap = c.config_mapper && (!block.events ||
                    block.bus[block.events - 1].bus.chrBanks != bus.chrBanks ||
                    block.bus[block.events - 1].bus.mirroring != bus.mirroring);
                if (remap || bus.readStart || bus.writeStart || bus.write)
                    block.bus[block.events++] = {block.dots, bus};
                captureCpu(c, out);
                const bool folded = c.folded;
                if (folded) m.cpuContext.timeInc(4);
                rising(c, m.cpuContext);
                block.dots += folded ? 3 : 1;
            }
            if (pending) {
                m.worker->wait();
                pending = false;
            }
            if (block.dots) {
                out.dots += block.dots;
                limit -= block.dots;
                if (m.worker && block.dots >= 64 && limit && block.dots == target) {
                    m.worker->submit(block, pixels, out);
                    pending = true;
                } else {
                    bindRunContext(m.ppuContext);
                    renderBlock(m, block, pixels, out);
                }
            }
            if (block.dots < target) break;
            slot ^= 1;
        }
    } catch (...) {
        if (pending) m.worker->wait();
        throw;
    }
}
} // namespace

int fami_run(FamiModel* m, uint32_t dots, uint16_t* pixels, FamiBatch* out) {
    if (!m || !pixels || !out || !dots || dots > FAMISOC_BATCH_DOTS) return -1;
    try {
        m->canRestore = false;
        if (m->workers == 2 && !m->worker) m->worker = std::make_shared<SplitWorker>(*m);
        bindSplitContext(m->cpuContext);
        splitclock::lower(*m->cpu, true); // Includes input changes since the last host call.
        out->dots = out->sample_count = out->event_count = 0;
        out->frame_complete = 0;
        while (out->dots < dots && !out->frame_complete && !m->cpu->jammed &&
               !m->cpuContext.gotFinish() && !m->ppuContext.gotFinish()) {
            const unsigned limit = std::min(independentDots(*m), dots - out->dots);
            if (limit) {
                const unsigned before = out->dots;
                advanceIndependent(*m, limit, pixels, *out);
                if (out->dots - before == limit || m->cpu->jammed || m->cpuContext.gotFinish()) continue;
            }
            coupledDot(*m, pixels, *out);
        }
        out->cpu_cycles = m->cpu->cpuCycles;
        out->cpu_state = m->cpu->cpuState;
        out->pc = m->cpu->pc;
        out->jammed = m->cpu->jammed || m->cpuContext.gotFinish() || m->ppuContext.gotFinish();
        out->frames = m->ppu->frames;
        out->nmis = m->ppu->nmis;
        return 0;
    } catch (const CaptureError& error) { return error.code; }
    catch (...) { return -2; }
}
