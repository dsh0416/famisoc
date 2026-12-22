#pragma once
#include "model.h"

// Both simulation tops use the same byte stream on the RTL preload ports.
// ROM loading and power configuration never advance the emulated raster.
inline FamiPowerOn defaultPower() {
    FamiPowerOn p{};
    p.ane_mask = p.lxa_mask = 0xee;
    return p;
}

template<class Cpu>
void configurePower(Cpu& cpu, const FamiPowerOn& p) {
    cpu.power_nesMode = p.nes;
    cpu.power_putFirst = p.put_first;
    cpu.power_dmcReload = p.dmc_reload;
    cpu.power_dotOffset = p.dot_offset;
    cpu.power_lateStrobe = p.late_strobe;
    cpu.power_aneMask = p.ane_mask;
    cpu.power_lxaMask = p.lxa_mask;
    cpu.power_ppuFlags = p.ppu_flags;
    cpu.power_softReset = 0;
}

template<class Cpu, class Tick>
void preloadRam(Cpu& cpu, const FamiPowerOn& p, Tick tick) {
    cpu.power_loadRam = 1;
    for (unsigned i = 0; i < sizeof p.ram; ++i) {
        cpu.power_address = i;
        cpu.power_data = p.ram[i];
        tick();
    }
    cpu.power_loadRam = 0;
}

template<class Write>
void preloadPpu(const FamiPowerOn& p, Write write) {
    for (unsigned i = 0; i < sizeof p.oam; ++i) write(false, i, p.oam[i]);
    for (unsigned i = 0; i < sizeof p.palette; ++i) write(true, i, p.palette[i]);
}

inline bool validPower(const FamiPowerOn& p) {
    return p.nes <= 1 && p.put_first <= 1 && p.dmc_reload <= 1 &&
           p.dot_offset < 3 && p.late_strobe <= 1;
}
