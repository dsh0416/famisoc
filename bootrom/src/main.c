#include "platform.h"

/* This first firmware exercises the NROM/PPU/input path. EEPROM/MMIO and SD
 * commands stay unavailable until their shared hardware ABI is implemented. */
static uint8_t selection;

static void draw_selection(void)
{
    row_write(7, selection == 0 ? "> SYSTEM SETTINGS" : "  SYSTEM SETTINGS");
    row_write(9, selection == 1 ? "> BOOT FROM SD CARD" : "  BOOT FROM SD CARD");
    row_write(11, selection == 2 ? "> ABOUT" : "  ABOUT");
    row_write(15, "");
}

int main(void)
{
    uint8_t buttons, pressed, previous = 0;
    screen_init();
    row_write(3, "FAMISOC");
    draw_selection();
    for (;;) {
        wait_frame();
        buttons = pad_read();
        pressed = buttons & (uint8_t)~previous;
        previous = buttons;
        if (pressed & PAD_UP) {
            selection = selection == 0 ? 2 : selection - 1;
            draw_selection();
        } else if (pressed & (PAD_DOWN | PAD_SELECT)) {
            selection = selection == 2 ? 0 : selection + 1;
            draw_selection();
        }
        if (pressed & (PAD_A | PAD_START)) {
            if (selection == 0) row_write(15, "CONFIG DEVICE NOT INSTALLED");
            else if (selection == 1) row_write(15, "SD LOADER NOT INSTALLED");
            else row_write(15, "FAMISOC BOOT ROM");
        }
        if (pressed & PAD_B) row_write(15, "");
    }
}
