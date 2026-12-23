#pragma once
#include "model.h"

struct CartridgeImage {
    const uint8_t *prg, *chr;
    uint32_t prgSize, chrSize, mapper, flags, ramSize;

    template<class Cpu>
    void configure(Cpu& cpu) const {
        cpu.config_mapper = mapper;
        cpu.config_prgMask = prgSize / 8192 - 1;
        cpu.config_chrMask = chrSize / 1024 - 1;
        cpu.config_vertical = flags & 1;
        cpu.config_fourScreen = (flags >> 1) & 1;
        cpu.config_busConflicts = (flags >> 2) & 1;
        cpu.config_prgRamMask = ramSize ? ramSize - 1 : 0;
        cpu.config_chrRam = !chr;
        cpu.saveWrite = 0;
    }
};

int loadCartridge(FamiModel*, const CartridgeImage&);

template<class Cpu, class Tick>
int transferRam(Cpu& cpu, uint8_t* bytes, uint32_t size, uint32_t write, bool canRestore, Tick tick) {
    if (!bytes || !size || size != cpu.config_prgRamMask + 1u || !cpu.config_prgRamMask ||
        write > 1 || (write && !canRestore)) return -1;
    if (write) {
        cpu.reset = cpu.saveWrite = 1;
        for (uint32_t i = 0; i < size; ++i) {
            cpu.loadAddress = i;
            cpu.loadData = bytes[i];
            tick();
        }
        cpu.reset = cpu.saveWrite = cpu.clock = 0;
    } else {
        for (uint32_t i = 0; i < size; ++i) {
            cpu.loadAddress = i;
            cpu.eval();
            bytes[i] = cpu.saveData;
        }
    }
    cpu.loadAddress = 0;
    cpu.eval();
    return 0;
}
