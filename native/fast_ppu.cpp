#include "fast_ppu.hpp"

#include <algorithm>

namespace {
unsigned paletteIndex(unsigned address) {
    return address & ((address & 3) ? 31 : 15);
}

unsigned incrementX(unsigned v) {
    return (v & 31) == 31 ? ((v & ~31u) ^ 0x400) : v + 1;
}

unsigned incrementY(unsigned v) {
    if ((v & 0x7000) != 0x7000) return v + 0x1000;
    unsigned y = (v >> 5) & 31;
    if (y == 29) v ^= 0x800;
    return (v & 0xc1f) | ((y == 29 || y == 31 ? 0 : y + 1) << 5);
}

uint8_t reverseBits(uint8_t value) {
    value = (value >> 4) | (value << 4);
    value = ((value & 0xcc) >> 2) | ((value & 0x33) << 2);
    return ((value & 0xaa) >> 1) | ((value & 0x55) << 1);
}
}

unsigned FastPpu::nametableIndex(uint16_t address) const {
    const unsigned offset = address & 0x3ff;
    switch (mirroring) {
    case 1: return address & 0x7ff;
    case 2: return offset;
    case 3: return 0x400 | offset;
    case 4: return address & 0xfff;
    default: return ((address >> 1) & 0x400) | offset;
    }
}

unsigned FastPpu::patternIndex(uint16_t address) const {
    const unsigned bank = (chrBanks >> ((address >> 10) * 8)) & 255;
    return (bank << 10) | (address & 0x3ff);
}

uint8_t FastPpu::readMemory(uint16_t address) const {
    return address & 0x2000 ? ciram[nametableIndex(address)] : chr[patternIndex(address)];
}

uint8_t FastPpu::status() const {
    return ((ppuRead ? r.statusVblank : r.vblank) << 7) | (r.zeroHit << 6) |
           (r.overflow << 5) | (r.latchAge[0] ? r.ioLatch & 31 : 0);
}

uint8_t FastPpu::readRegister() const {
    const uint8_t bus = r.ioLatch & ((r.latchAge[2] ? 0xc0 : 0) |
                                    (r.latchAge[1] ? 0x20 : 0) | (r.latchAge[0] ? 31 : 0));
    switch (ppuAddress & 7) {
    case 2: return status();
    case 4:
        if ((r.mask & 0x18) && (r.scanline < 240 || r.scanline == 261)) return r.oamReadLatch;
        return r.cpuOamDataValid ? oam[r.cpuOamReadAddress] : 0;
    case 7:
        if ((r.v & 0x3fff) < 0x3f00) return r.readBuffer;
        return (bus & 0xc0) | (palette[paletteIndex(r.v)] & ((r.mask & 1) ? 0x30 : 0x3f));
    default: return bus;
    }
}

void FastPpu::updateRaster() {
    dot = r.dot;
    scanline = r.scanline;
    pixelValid = !reset && scanline < 240 && dot >= 1 && dot <= 256;
    pixelX = static_cast<uint8_t>(dot - 1);
    pixelY = static_cast<uint8_t>(scanline);
    frameStart = pixelValid && dot == 1 && scanline == 0;
    frameEnd = pixelValid && dot == 256 && scanline == 239;
    ppuNmi = (r.nmiDelay & 2) && !r.suppressNmi && (r.control & 0x80);

    const unsigned bit = 15 - r.fineX;
    const unsigned bg = ((r.patternLow >> bit) & 1) | (((r.patternHigh >> bit) & 1) << 1);
    const bool bgOpaque = (r.mask & 8) && (dot > 8 || (r.mask & 2)) && bg;
    unsigned address = bgOpaque ? bg | (((r.attributeLow >> bit) & 1) << 2) |
                                       (((r.attributeHigh >> bit) & 1) << 3) : 0;
    zeroCandidate = false;
    if ((r.mask & 16) && (dot > 8 || (r.mask & 4))) {
        for (const auto& s : r.sprites) {
            const unsigned value = (s.low >> 7) | ((s.high >> 6) & 2);
            if (!s.valid || s.counting || !value) continue;
            if (!bgOpaque || !(s.attribute & 0x20))
                address = 16 | ((s.attribute & 3) << 2) | value;
            zeroCandidate = pixelValid && bgOpaque && s.isZero && dot != 256;
            break;
        }
    }
    if (!(r.mask & 0x18) && (r.v & 0x3fff) >= 0x3f00) address = r.v;
    pixel = ((r.mask & 0xe0) << 1) | (palette[paletteIndex(address)] & ((r.mask & 1) ? 0x30 : 0x3f));
}

void FastPpu::updateBus() {
    const auto address = ppuWrite && (ppuAddress & 7) == 7 ? r.v : fetchAddress();
    ppuA12 = (address & 0x1000) != 0;
    ppuReadData = readRegister();
    ppuReadMask = 0xff;
}

void FastPpu::updateReadPorts() {
    updateBus();
    inspectData = inspectAddress >= 0x3f00 ? palette[paletteIndex(inspectAddress)] : readMemory(inspectAddress);
    ppuState = (uint64_t(status()) << 49) | (uint64_t(r.mask) << 41) | (uint64_t(r.control) << 33) |
               (uint64_t(r.v) << 18) | (uint64_t(r.dot) << 9) | r.scanline;
}

void FastPpu::eval() {
    const bool edge = clock && !previousClock;
    previousClock = clock;
    if (edge) tick();
    if (edge || !initialized || previousReset != reset) updateRaster();
    updateReadPorts();
    initialized = true;
    previousReset = reset;
}

// During a run only the raster and NMI are sampled every dot. The CPU samples
// its read port at a coupled dot, and the inspector calls eval() explicitly.
void FastPpu::prepareDot(bool readBus) {
    clock = previousClock = false;
    if (!initialized || previousReset != reset) {
        updateRaster();
        initialized = true;
        previousReset = reset;
    }
    if (readBus) updateBus();
}

void FastPpu::advanceDot() {
    clock = previousClock = true;
    tick();
    updateRaster();
}

// The primary OAM read ports are synchronous. The evaluator consumes the byte
// selected on the preceding odd dot, including the overflow address walk.
void FastPpu::spriteEvaluation(Registers& n, bool rendering, uint8_t height) {
    const bool renderLine = r.scanline < 240 || r.scanline == 261;
    const bool evaluating = rendering && r.scanline < 240 && r.dot >= 65 && r.dot <= 256;
    const uint8_t data = r.evaluationDataValid ? oam[r.evaluationAddress] : 0;
    n.evaluationDataValid = evaluating && (r.dot & 1);
    if (n.evaluationDataValid) n.evaluationAddress = r.oamAddress;
    n.oamReadLatch = renderLine && r.dot >= 2 && r.dot <= 64 ? 255 :
                     evaluating && !(r.dot & 1) ? data : r.evaluationLatch;
    if (!rendering || !renderLine) return;
    if (r.dot >= 257) n.evaluationLatch = r.secondary[r.secondaryAddress];
    if (r.dot == 0 || r.dot == 256) n.secondaryAddress = 0;
    if (r.dot == 63 || r.dot == 255 || r.dot == 339) n.secondaryFull = false;
    if (r.scanline >= 240) return;
    if (r.dot >= 1 && r.dot <= 64) {
        if (!(r.dot & 1)) {
            n.secondary[r.secondaryAddress] = 255;
            n.secondaryAddress = (r.secondaryAddress + 1) & 31;
        }
        n.evaluationCopy = n.overflowCopy = 0;
        n.evaluationDone = n.evaluatedZero = n.overflowFound = false;
        n.evaluationLatch = 255;
    } else if (evaluating && !(r.dot & 1)) {
        const bool inRange = r.scanline >= data && r.scanline - data < height;
        n.evaluationLatch = r.secondaryFull || r.evaluationDone ? r.secondary[r.secondaryAddress] : data;
        if (r.evaluationDone) {
            n.oamAddress = r.oamAddress + 4;
        } else if (!r.secondaryFull) {
            n.secondary[r.secondaryAddress] = data;
            if (r.evaluationCopy || inRange) {
                n.secondaryAddress = (r.secondaryAddress + 1) & 31;
                if (r.secondaryAddress == 31) n.secondaryFull = true;
                n.evaluationCopy = (r.evaluationCopy + 1) & 3;
                n.oamAddress = r.oamAddress + 1;
                if (r.evaluationCopy == 3 && !inRange) n.oamAddress &= 0xfc;
                if (r.dot == 66) n.evaluatedZero = true;
                if (r.oamAddress == 255) n.evaluationDone = true;
            } else {
                n.oamAddress = (r.oamAddress + 4) & 0xfc;
                if ((r.oamAddress >> 2) == 63) n.evaluationDone = true;
            }
        } else {
            if (r.overflowCopy) {
                n.oamAddress = r.oamAddress + 1;
                n.overflowCopy = r.overflowCopy - 1;
                if (r.overflowCopy == 1) {
                    n.oamAddress &= 0xfc;
                    n.overflowFound = true;
                }
            } else if (r.overflowFound) {
                n.oamAddress = r.oamAddress + 4;
            } else if (inRange) {
                n.overflowPending = true;
                n.oamAddress = r.oamAddress + 1;
                n.overflowCopy = 3;
            } else {
                n.oamAddress = ((r.oamAddress + 4) & 0xfc) | ((r.oamAddress + 1) & 3);
            }
            if ((r.oamAddress >> 2) == 63 && !r.overflowCopy) n.evaluationDone = true;
        }
    }
}

// A12 is the actual address pin, including idle and CPU-driven accesses.
// The mapper samples it before this dot advances, independently of /RD.
uint16_t FastPpu::fetchAddress() const {
    const bool active = (r.mask & 0x18) && (r.scanline < 240 || r.scanline == 261);
    const bool dataRead = ppuRead && (ppuAddress & 7) == 7;
    const uint16_t cpuAddress = r.v & 0x3fff;
    const bool cpuPalette = cpuAddress >= 0x3f00;
    const uint16_t cpuMemory = dataRead && cpuPalette ? cpuAddress - 0x1000 : cpuAddress;
    const bool spriteFetch = active && r.dot >= 257 && r.dot <= 320;
    const unsigned phase = r.dot & 7;
    const unsigned slot = ((r.dot - 1u) >> 3) & 7, spritePhase = (r.dot - 1u) & 7;
    const uint8_t height = (r.control & 0x20) ? 16 : 8;
    const bool cadence = active && r.dot >= 1 && r.dot <= 340;
    // Mirror PpuCore's idle pattern address and skipped-dot exception.
    if (active && r.scanline < 240 && r.dot == 0) {
        if (r.counterStart & 1) return 0x2000 | (r.v & 0xfff);
        return ((r.control & 16) << 8) | (r.nextTile << 4) | ((r.v >> 12) & 7);
    }
    uint16_t address = cpuMemory;
    if (cadence) {
        address = 0x2000 | (r.v & 0xfff);
        if (spriteFetch && spritePhase >= 4) {
            const auto& s = r.sprites[slot];
            const unsigned base = height == 16 ? ((s.tile & 1) << 12) | ((s.tile & 0xfe) << 4) | ((s.row & 8) << 1)
                                               : ((r.control & 8) << 9) | (s.tile << 4);
            address = base + (s.row & 7) + (spritePhase >= 6 ? 8 : 0);
        } else if (!spriteFetch && r.dot < 337) {
            if (phase == 3 || phase == 4)
                address = 0x23c0 | (r.v & 0xc00) | ((r.v >> 4) & 0x38) | ((r.v >> 2) & 7);
            else if (phase != 1 && phase != 2)
                address = ((r.control & 16) << 8) | (r.nextTile << 4) | ((r.v >> 12) & 7) |
                          (phase == 7 || phase == 0 ? 8 : 0);
        }
    }
    return address;
}

void FastPpu::tick() {
    if (reset) {
        if (load) {
            chr[loadAddress & 0x3ffff] = loadData;
            if (loadAddress < ciram.size()) ciram[loadAddress] = 0;
        }
        // SplitPpuConsole's CIRAM write port is independent of PPU reset.
        const auto address = r.v & 0x3fff;
        if (ppuWrite && (ppuAddress & 7) == 7 && address >= 0x2000 && address < 0x3f00)
            ciram[nametableIndex(address)] = ppuWriteData;
        // A front-loader reset leaves OAM, palette, v and OAMADDR intact.
        // Cold boot supplies a complete RAM image over successive reset edges.
        Registers initial{};
        initial.warmingUp = true;
        initial.oddFrame = !softReset && (powerFlags & 1);
        initial.vblank = softReset ? r.vblank : (powerFlags & 0x80) != 0;
        initial.overflow = softReset ? r.overflow : (powerFlags & 0x20) != 0;
        initial.oamReadLatch = initial.evaluationLatch = 255;
        initial.secondary.fill(255);
        if (softReset) {
            initial.v = r.v;
            initial.oamAddress = r.oamAddress;
        } else {
            if (loadPalette) palette[loadAddress & 31] = loadData & 63;
            if (loadOam)
                oam[loadAddress & 255] = loadData & ((loadAddress & 3) == 2 ? 0xe3 : 0xff);
        }
        std::copy_n(oam.begin(), initial.firstOamRow.size(), initial.firstOamRow.begin());
        r = initial;
        frames = nmis = 0;
        return;
    }

    Registers n = r; // All right-hand sides see pre-edge state.
    if (frameEnd) ++frames;
    if (ppuNmi && !r.previousNmi) ++nmis;
    n.previousNmi = ppuNmi;
    n.mask = r.maskWrite;
    n.nmiDelay = ((r.nmiDelay << 1) | (r.vblank && (r.control & 0x80))) & 3;
    n.zeroPending = zeroCandidate;
    if (r.zeroPending) n.zeroHit = true;
    n.overflowPending = false;
    if (r.overflowPending) n.overflow = true;
    for (auto& age : n.latchAge) if (age) --age;

    const bool rendering = r.mask & 0x18;
    const bool renderLine = r.scanline < 240 || r.scanline == 261;
    const bool active = rendering && renderLine;
    const unsigned reg = ppuAddress & 7;
    const bool statusRead = ppuReadStart && reg == 2;
    const bool dataRead = ppuRead && reg == 7;
    const bool dataWrite = ppuWrite && reg == 7;
    const uint16_t cpuAddress = r.v & 0x3fff;
    const bool cpuPalette = cpuAddress >= 0x3f00;
    const unsigned phase = r.dot & 7;
    const unsigned slot = ((r.dot - 1u) >> 3) & 7, spritePhase = (r.dot - 1u) & 7;
    const uint8_t height = (r.control & 0x20) ? 16 : 8;
    const bool spriteFetch = active && r.dot >= 257 && r.dot <= 320;
    const bool cadence = active && r.dot >= 1 && r.dot <= 340;
    const bool ale = (cadence && (r.dot & 1)) || (r.dataReadPipeline & 1);
    const bool memoryRead = (cadence && !(r.dot & 1)) || (r.dataReadPipeline & 4);
    const uint16_t address = fetchAddress();
    const uint16_t externalAddress = dataWrite ? cpuAddress : (memoryRead ?
        (address & 0x3f00) | (ale ? r.lastMemoryData : r.addressLatch) : address);
    const uint8_t memoryData = readMemory(externalAddress);
    if (ale) n.addressLatch = memoryRead ? r.lastMemoryData : static_cast<uint8_t>(address);
    if (memoryRead) n.lastMemoryData = memoryData;
    n.dataReadPipeline = ((r.dataReadPipeline << 1) | unsigned(dataRead)) & 7;
    if (r.addressLoad) --n.addressLoad;
    if (r.dataReadPipeline & 4) n.readBuffer = memoryData;
    if (dataWrite && !cpuPalette) {
        if (externalAddress & 0x2000) ciram[nametableIndex(externalAddress)] = ppuWriteData;
        else if (chrRam) chr[patternIndex(externalAddress)] = ppuWriteData;
    }

    if (statusRead) {
        n.statusVblank = r.vblank;
        n.vblank = false;
        n.secondWrite = false;
        n.suppressNmi = true;
        if (r.scanline == 241 && r.dot <= 1) n.suppressVblank = true;
    }
    if (ppuWriteStart && !r.warmingUp && reg == 0) n.control = ppuWriteData;
    if (ppuWriteStart && !r.warmingUp && reg == 1) n.maskWrite = ppuWriteData;
    if (ppuWrite) {
        n.ioLatch = ppuWriteData;
        n.latchAge.fill(1786840);
    }
    const bool heldInReset = r.warmingUp && (reg < 2 || reg == 5 || reg == 6);
    if (ppuWrite && !heldInReset) {
        switch (reg) {
        case 0:
            n.control = ppuWriteData;
            n.t = (r.t & ~0xc00) | ((ppuWriteData & 3) << 10);
            break;
        case 1: n.maskWrite = ppuWriteData; break;
        case 3: n.oamAddress = ppuWriteData; break;
        case 4: n.oamAddress = active ? (r.oamAddress + 4) & 0xfc : r.oamAddress + 1; break;
        case 5:
            if (r.secondWrite) {
                n.t = ((ppuWriteData & 7) << 12) | (r.t & 0xc1f) | ((ppuWriteData & 0xf8) << 2);
            } else {
                n.fineX = ppuWriteData & 7;
                n.t = (r.t & ~31) | (ppuWriteData >> 3);
            }
            n.secondWrite = !r.secondWrite;
            break;
        case 6:
            if (r.secondWrite) {
                n.t = (r.t & 0x7f00) | ppuWriteData;
                n.addressValue = n.t;
                n.addressLoad = 3;
            } else n.t = ((ppuWriteData & 63) << 8) | (r.t & 0xff);
            n.secondWrite = !r.secondWrite;
            break;
        case 7:
            if (cpuPalette) palette[paletteIndex(cpuAddress)] = ppuWriteData & 63;
            break;
        }
    }
    if (ppuRead && (reg == 2 || reg == 4 || reg == 7)) {
        n.ioLatch = readRegister();
        if (reg != 2) n.latchAge[0] = 1786840;
        n.latchAge[1] = 1786840;
        if (reg != 7 || !cpuPalette) n.latchAge[2] = 1786840;
    }

    spriteEvaluation(n, rendering, height);
    if (spriteFetch) {
        n.oamAddress = 0;
        auto& s = n.sprites[slot];
        const auto& old = r.sprites[slot];
        const auto data = r.secondary[r.secondaryAddress];
        if ((spritePhase < 3 || spritePhase == 7) && !r.secondaryFull) {
            n.secondaryAddress = (r.secondaryAddress + 1) & 31;
            if (r.secondaryAddress == 31) n.secondaryFull = true;
        }
        switch (spritePhase) {
        case 0: s.y = data; s.isZero = slot == 0 && r.evaluatedZero; break;
        case 1: s.tile = data; break;
        case 2: s.attribute = data; break;
        case 3: {
            const uint8_t delta = static_cast<uint8_t>(r.scanline) - old.y;
            s.x = data;
            s.valid = static_cast<uint8_t>(r.scanline) >= old.y && delta < height;
            s.row = (delta & 15) ^ ((old.attribute & 0x80) ? height - 1 : 0);
            break;
        }
        case 5: s.low = (old.attribute & 0x40) ? reverseBits(memoryData) : memoryData; break;
        case 7: s.high = (old.attribute & 0x40) ? reverseBits(memoryData) : memoryData; break;
        }
    }
    if (ppuWrite && reg == 3) n.oamAddress = ppuWriteData;

    const bool fetch = active && ((r.dot >= 1 && r.dot <= 256) || (r.dot >= 321 && r.dot <= 336));
    if (fetch) {
        n.patternLow <<= 1;
        n.patternHigh = (r.patternHigh << 1) | 1;
        n.attributeLow <<= 1;
        n.attributeHigh <<= 1;
        switch (phase) {
        case 2: n.nextTile = memoryData; break;
        case 4: n.nextAttribute = (memoryData >> (((r.v >> 4) & 4) | (r.v & 2))) & 3; break;
        case 6: n.nextPatternLow = memoryData; break;
        case 0:
            n.patternLow = (n.patternLow & 0xff00) | r.nextPatternLow;
            n.patternHigh = (n.patternHigh & 0xff00) | memoryData;
            n.attributeLow = (n.attributeLow & 0xff00) | ((r.nextAttribute & 1) ? 0xff : 0);
            n.attributeHigh = (n.attributeHigh & 0xff00) | ((r.nextAttribute & 2) ? 0xff : 0);
            n.v = incrementX(r.v);
            break;
        }
    }
    if (active && r.dot == 256) n.v = incrementY(incrementX(r.v));
    if (active && r.dot == 257) n.v = (r.v & ~0x41f) | (r.t & 0x41f);
    if (active && r.scanline == 261 && r.dot >= 280 && r.dot <= 304) n.v = (r.t & 0x7be0) | (r.v & 0x41f);
    if (active && r.dot == 64) n.secondaryAddress = 0;
    if (dataWrite || (r.dataReadPipeline & 4))
        n.v = active ? incrementY(incrementX(r.v)) : (r.v + ((r.control & 4) ? 32 : 1)) & 0x7fff;
    if (r.addressLoad == 1) n.v = r.addressValue;
    if (r.scanline == 241 && r.dot == 1 && !r.suppressVblank && !statusRead) {
        n.vblank = true;
        n.suppressNmi = false;
    }
    if (r.scanline == 261 && r.dot == 1) {
        n.warmingUp = false;
        n.vblank = n.zeroHit = n.overflow = n.suppressVblank = false;
    }
    if (r.dot == 340 || (r.scanline == 261 && r.dot == 339 && r.oddFrame && rendering)) {
        n.dot = 0;
        n.scanline = r.scanline == 261 ? 0 : r.scanline + 1;
        if (r.scanline == 261) n.oddFrame = !r.oddFrame;
    } else ++n.dot;

    n.counterStart = ((r.counterStart << 1) | (active && r.dot == 339)) & 3;
    if ((r.counterStart & 2) || pixelValid) {
        for (unsigned i = 0; i < r.sprites.size(); ++i) {
            const auto& s = r.sprites[i];
            auto& next = n.sprites[i];
            if (r.counterStart & 2) {
                next.counting = s.x != 0;
                if (pixelValid && s.x) { next.x = s.x - 1; next.counting = s.x > 1; }
            }
            if (pixelValid) {
                if (s.counting) {
                    next.x = s.x - 1;
                    if (s.x == 1) next.counting = false;
                } else if (rendering) {
                    next.low = s.low << 1;
                    next.high = s.high << 1;
                }
            }
        }
    }
    n.wasRendering = rendering;
    if (r.wasRendering && !rendering && renderLine) {
        n.corruptionPending = true;
        n.corruptionSeed = (r.dot >= 65 && r.dot <= 256) ? (r.secondaryAddress + 3) & 0x1c : r.secondaryAddress;
    }
    const bool corrupt = active && r.corruptionPending;
    const uint8_t cpuOamAddress = ppuWrite && reg == 3 ? ppuWriteData : r.oamAddress;
    const bool cpuOamWrite = ppuWrite && reg == 4 && !active;
    n.cpuOamReadAddress = cpuOamAddress;
    n.cpuOamDataValid = !cpuOamWrite && !corrupt;
    if (cpuOamWrite) {
        const uint8_t data = ppuWriteData & ((cpuOamAddress & 3) == 2 ? 0xe3 : 0xff);
        oam[cpuOamAddress] = data;
        if (cpuOamAddress < 8) n.firstOamRow[cpuOamAddress] = data;
    }
    if (corrupt) {
        std::copy(r.firstOamRow.begin(), r.firstOamRow.end(), oam.begin() + 8 * r.corruptionSeed);
        n.secondary[r.corruptionSeed] = r.secondary[0];
        n.corruptionPending = false;
    }
    r = n;
}
