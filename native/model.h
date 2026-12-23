#pragma once
#include <stdint.h>
#if defined(_WIN32)
# ifdef FAMISOC_EXPORTS
#  define API __declspec(dllexport)
# else
#  define API __declspec(dllimport)
# endif
#else
# define API __attribute__((visibility("default")))
#endif
#ifdef __cplusplus
extern "C" {
#endif
#define FAMISOC_ABI 1
#define FAMISOC_PIXELS 61440
#define FAMISOC_BATCH_DOTS 4096
typedef struct FamiModel FamiModel;
typedef struct { uint64_t cycle; uint16_t address; uint8_t data; uint8_t reserved[5]; } FamiEvent;
typedef struct {
    uint64_t cpu_cycles, cpu_state; /* packed opcode, P, SP, Y, X, A (low byte) */
    uint32_t dots, frames, nmis, sample_count, event_count;
    uint16_t pc;
    uint8_t frame_complete, jammed;
    uint32_t samples[64];
    FamiEvent events[2048];
} FamiBatch;
typedef struct {
    uint64_t cpu_cycles, cpu_state, ppu_state;
    uint32_t frames, nmis;
    uint16_t pc;
    uint8_t jammed, vertical;
    uint8_t vram[16384];
} FamiSnapshot;
/* A handle belongs to one worker. All output memory belongs to the caller.
 * Return 0 on success. No exception may cross the ABI. */
API uint32_t fami_abi(void);
API uint32_t fami_threads(void);
API FamiModel* fami_create(void);
API void fami_destroy(FamiModel*);
API int fami_load(FamiModel*, const uint8_t* prg, uint32_t prg_size, const uint8_t* chr, uint32_t vertical);
/* A null CHR image selects 8 KiB of volatile CHR-RAM. PRG-RAM sizes are
 * zero, 2048, 4096 or 8192 bytes. Only a new load clears cartridge RAM. */
API int fami_load_nrom(FamiModel*, const uint8_t* prg, uint32_t prg_size, const uint8_t* chr,
                       uint32_t vertical, uint32_t prg_ram_size);
/* Mapper 0/1/2/3/4/7. Flags: bit 0 vertical, bit 1 four-screen, bit 2
 * wired-AND bus conflicts. chr=NULL and chr_size=0 select 8 KiB CHR-RAM.
 * Snapshots return current mirroring in vertical (0 H, 1 V, 2/3 single, 4 four). */
API int fami_load_cart(FamiModel*, const uint8_t* prg, uint32_t prg_size, const uint8_t* chr,
                       uint32_t chr_size, uint32_t mapper, uint32_t flags, uint32_t prg_ram_size);
/* Write restores the entire PRG-RAM immediately after loading, before run/reset.
 * Reads are side-effect-free and bypass mapper enable and protection bits. */
API int fami_prg_ram(FamiModel*, uint8_t* bytes, uint32_t size, uint32_t write);
/* Configuration is copied, then sampled at the next ROM load. PPU flags:
 * bit 7 VBlank, bit 5 overflow, bit 0 odd frame. dot_offset is 0..2. */
typedef struct {
    uint8_t nes, put_first, dmc_reload, dot_offset, late_strobe;
    uint8_t ane_mask, lxa_mask, ppu_flags;
    uint8_t ram[2048], oam[256], palette[32];
} FamiPowerOn;
API int fami_set_power(FamiModel*, const FamiPowerOn*);
/* Reset button: CPU/APU on both machines, PPU only on NES-001. */
API int fami_reset(FamiModel*);
/* Worker-thread input: bits A, B, Select, Start, Up, Down, Left, Right. */
API int fami_set_buttons(FamiModel*, uint8_t pad1, uint8_t pad2);
/* Advances <=4096 dots, stopping on frame completion, jam or requested budget.
 * Capture uses pre-rising-edge signals, matching the former RTL file writers. */
API int fami_run(FamiModel*, uint32_t dots, uint16_t* pixels, FamiBatch*);
/* Same worker as fami_run, no clocks or bus side effects. Caller owns snapshot. */
API int fami_snapshot(FamiModel*, FamiSnapshot*);
/* Read the 2 KiB CPU RAM without executing bus transactions or clocks. */
API int fami_cpu_ram(FamiModel*, uint8_t* bytes, uint32_t size);
API int fami_choose_rom(char* utf8, uint32_t capacity);
/* UTF-8 path; packed RGBA8, top left origin; no menu in this image. */
API int fami_png(const char* path, const uint8_t* rgba, uint32_t width, uint32_t height);
#ifdef __cplusplus
}
#endif
