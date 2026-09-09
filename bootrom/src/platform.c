#include "platform.h"

volatile uint8_t frame_counter;
volatile uint8_t update_ready;
uint16_t update_address;
uint8_t update_text[28];

void wait_frame(void)
{
    uint8_t previous = frame_counter;
    while (frame_counter == previous) {}
}

uint8_t pad_read(void)
{
    uint8_t i, buttons = 0, bit = 1;
    JOYPAD = 1;
    JOYPAD = 0;
    for (i = 0; i != 8; ++i) {
        if (JOYPAD & 1) buttons |= bit;
        bit <<= 1;
    }
    return buttons;
}

void screen_init(void)
{
    uint16_t i;
    PPU_CTRL = 0;
    PPU_MASK = 0;
    (void)PPU_STATUS;
    PPU_ADDR = 0x20;
    PPU_ADDR = 0;
    for (i = 0; i != 2048; ++i) PPU_DATA = 0;
    PPU_ADDR = 0x3f;
    PPU_ADDR = 0;
    for (i = 0; i != 8; ++i) {
        PPU_DATA = 0x0f;
        PPU_DATA = 0x30;
        PPU_DATA = 0x21;
        PPU_DATA = 0x11;
    }
    PPU_SCROLL = 0;
    PPU_SCROLL = 0;
    PPU_CTRL = 0x80;
    PPU_MASK = 0x0a;
}

void row_write(uint8_t row, const char *text)
{
    uint8_t i;
    while (update_ready) {}
    update_address = 0x2002 + ((uint16_t)row << 5);
    for (i = 0; i != 28; ++i) {
        update_text[i] = *text ? (uint8_t)*text++ : (uint8_t)' ';
    }
    update_ready = 1;
}
