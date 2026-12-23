#pragma once

#include <array>
#include <cstdint>

class VerilatedContext;

// Software implementation of the SplitPpuConsole port contract. Both the
// pixel path and CPU-visible side effects advance one dot on each rising edge.
class FastPpu {
public:
    explicit FastPpu(VerilatedContext*) {}
    void eval();
    void prepareDot(bool readBus);
    void advanceDot();
    void final() {}

    bool clock{}, reset{}, load{}, chrRam{}, ppuA12{};
    uint8_t mirroring{};
    uint64_t chrBanks{};
    bool softReset{}, loadOam{}, loadPalette{};
    uint8_t powerFlags{};
    uint32_t loadAddress{};
    uint16_t inspectAddress{}, ppuAddress{};
    uint8_t loadData{}, inspectData{}, ppuWriteData{};
    bool ppuReadStart{}, ppuWriteStart{}, ppuRead{}, ppuWrite{};
    uint8_t ppuReadData{}, ppuReadMask{};
    bool ppuNmi{}, pixelValid{}, frameStart{}, frameEnd{};
    uint16_t dot{}, scanline{}, pixel{};
    uint8_t pixelX{}, pixelY{};
    uint64_t ppuState{};
    uint32_t frames{}, nmis{};

private:
    struct Sprite {
        uint8_t x{}, y{}, tile{}, attribute{}, row{}, low{}, high{};
        bool valid{}, counting{}, isZero{true};
    };
    struct Registers {
        uint8_t control{}, maskWrite{}, mask{}, ioLatch{};
        std::array<uint32_t, 3> latchAge{};
        uint16_t v{}, t{}, addressValue{};
        uint8_t fineX{}, readBuffer{}, addressLoad{}, dataReadPipeline{}, addressLatch{}, lastMemoryData{};
        bool secondWrite{};
        uint16_t dot{}, scanline{};
        bool warmingUp{}, oddFrame{}, vblank{}, suppressVblank{}, statusVblank{}, suppressNmi{};
        uint8_t nmiDelay{};
        bool previousNmi{}, zeroHit{}, zeroPending{}, overflow{}, overflowPending{};
        uint8_t nextTile{}, nextAttribute{}, nextPatternLow{};
        uint16_t patternLow{}, patternHigh{}, attributeLow{}, attributeHigh{};
        uint8_t oamAddress{}, oamReadLatch{}, evaluationLatch{};
        uint8_t cpuOamReadAddress{}, evaluationAddress{};
        bool cpuOamDataValid{}, evaluationDataValid{};
        std::array<uint8_t, 8> firstOamRow{};
        std::array<uint8_t, 32> secondary{};
        uint8_t secondaryAddress{}, evaluationCopy{}, overflowCopy{}, counterStart{}, corruptionSeed{};
        bool secondaryFull{}, evaluationDone{}, overflowFound{}, evaluatedZero{}, wasRendering{}, corruptionPending{};
        std::array<Sprite, 8> sprites{};
    };
    Registers r{};
    std::array<uint8_t, 256 * 1024> chr{};
    std::array<uint8_t, 4096> ciram{};
    std::array<uint8_t, 256> oam{};
    std::array<uint8_t, 32> palette{};

    bool previousClock{}, initialized{}, previousReset{}, zeroCandidate{};
    void tick();
    void updateRaster();
    void updateReadPorts();
    void updateBus();
    uint8_t readMemory(uint16_t address) const;
    uint16_t fetchAddress() const;
    unsigned patternIndex(uint16_t address) const;
    unsigned nametableIndex(uint16_t address) const;
    uint8_t status() const;
    uint8_t readRegister() const;
    void spriteEvaluation(Registers& n, bool rendering, uint8_t height);
};
