#ifndef FAMISOC_BOOT_PLATFORM_H
#define FAMISOC_BOOT_PLATFORM_H
#include <stdint.h>

#define REG8(address) (*(volatile uint8_t *)(address))
#define PPU_CTRL REG8(0x2000)
#define PPU_MASK REG8(0x2001)
#define PPU_STATUS REG8(0x2002)
#define PPU_SCROLL REG8(0x2005)
#define PPU_ADDR REG8(0x2006)
#define PPU_DATA REG8(0x2007)
#define JOYPAD REG8(0x4016)

#define PAD_A      0x01
#define PAD_B      0x02
#define PAD_SELECT 0x04
#define PAD_START  0x08
#define PAD_UP     0x10
#define PAD_DOWN   0x20
#define PAD_LEFT   0x40
#define PAD_RIGHT  0x80

extern volatile uint8_t frame_counter;
extern volatile uint8_t update_ready;
extern uint16_t update_address;
extern uint8_t update_text[28];
uint8_t pad_read(void);
void wait_frame(void);
void screen_init(void);
void row_write(uint8_t row, const char *text);
#endif
