#include "cartridge.hpp"
#include <bit>

int fami_load(FamiModel* m, const uint8_t* prg, uint32_t size, const uint8_t* chr, uint32_t vertical) {
    return chr ? fami_load_nrom(m, prg, size, chr, vertical, 0) : -1;
}

int fami_load_nrom(FamiModel* m, const uint8_t* prg, uint32_t size, const uint8_t* chr,
                   uint32_t vertical, uint32_t ramSize) {
    if (vertical > 1) return -1;
    return fami_load_cart(m, prg, size, chr, chr ? 8192 : 0, 0, vertical, ramSize);
}

int fami_load_cart(FamiModel* m, const uint8_t* prg, uint32_t size, const uint8_t* chr,
                   uint32_t chrSize, uint32_t mapper, uint32_t flags, uint32_t ramSize) {
    if (!m || !prg || !std::has_single_bit(size) || size < 16384 || size > 524288 ||
        bool(chr) != bool(chrSize) || (chr && (!std::has_single_bit(chrSize) ||
        chrSize < 8192 || chrSize > 262144)) || (flags & ~7u) ||
        ((flags & 2) && mapper != 4) || ((flags & 4) && mapper != 2 && mapper != 3 && mapper != 7) ||
        (ramSize && ramSize != 2048 && ramSize != 4096 && ramSize != 8192)) return -1;
    switch (mapper) {
    case 0: if (size > 32768 || chrSize > 8192) return -1; break;
    case 1: if (size < 32768 || (size > 262144 && chr) || chrSize > 131072) return -1; break;
    case 2: if (size < 32768 || chrSize > 8192) return -1; break;
    case 3: if (size > 32768 || !chr) return -1; break;
    case 4: if (size < 32768) return -1; break;
    case 7: if (size < 32768 || size > 262144 || chrSize > 8192) return -1; break;
    default: return -1;
    }
    return loadCartridge(m, {prg, chr, size, chr ? chrSize : 8192u, mapper, flags, ramSize});
}
