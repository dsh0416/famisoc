#pragma once

// Models without a verified single-edge schedule use Verilator's public interface.
namespace splitclock {
template<class Top>
inline void lower(Top& model, bool) {
    model.clock = 0;
    model.eval();
}

template<class Top>
inline void rise(Top& model) {
    model.clock = 1;
    model.eval();
}
}

#ifdef FAMISOC_DIRECT_CLOCK
#include "VSplitCpuConsoleClock.hpp"
#ifndef FAMISOC_SOFTWARE_PPU
#include "VSplitPpuConsoleClock.hpp"
#endif
#endif

#ifdef FAMISOC_SOFTWARE_PPU
#include "fast_ppu.hpp"
namespace splitclock {
inline void lower(FastPpu& model, bool) { model.prepareDot(false); }
inline void rise(FastPpu& model) { model.advanceDot(); }
inline void prepareReply(FastPpu& model) { model.prepareDot(true); }
}
#else
namespace splitclock {
inline void prepareReply(VSplitPpuConsole& model) { lower(model, true); }
}
#endif
