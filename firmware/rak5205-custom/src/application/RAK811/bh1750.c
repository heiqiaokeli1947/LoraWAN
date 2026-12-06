#include "bh1750.h"
#include "board.h"
#include "delay.h"

#define BH1750_TIMEOUT_MS 10u
#define BH1750_SWITCH_LUX 2000u

static bool command(uint16_t address, uint8_t value)
{
    return HAL_I2C_Master_Transmit(&I2c.I2c, address, &value, 1, BH1750_TIMEOUT_MS) == HAL_OK;
}

static bool measure(uint16_t address, uint8_t mtreg, uint8_t mode, uint16_t delay, uint16_t *raw)
{
    uint8_t bytes[2];
    if (!command(address, 0x01) || !command(address, 0x40 | (mtreg >> 5))
        || !command(address, 0x60 | (mtreg & 31)) || !command(address, mode)) {
        return false;
    }
    DelayMs(delay);
    if (HAL_I2C_Master_Receive(&I2c.I2c, address, bytes, sizeof(bytes), BH1750_TIMEOUT_MS) != HAL_OK) {
        return false;
    }
    *raw = ((uint16_t)bytes[0] << 8) | bytes[1];
    return true;
}

uint8_t Bh1750Read(uint16_t *value)
{
    uint16_t address = 0x23u << 1;
    uint16_t raw;
    *value = 0;
    if (!measure(address, 31, 0x20, 90, &raw)) {
        address = 0x5cu << 1;
        if (!measure(address, 31, 0x20, 90, &raw)) return 2;
    }
    if (raw == UINT16_MAX) return 5;
    /* H-res MTreg=31, scale 69 / (1.2 * 31). The wire unit is 2 lx. */
    uint16_t high = ((uint32_t)raw * 345 + 186) / 372;
    if (2u * high < BH1750_SWITCH_LUX) {
        if (!measure(address, 69, 0x21, 185, &raw)) return 2;
        if (raw == UINT16_MAX) {
            if (!measure(address, 31, 0x20, 90, &raw)) return 3;
            if (raw == UINT16_MAX) return 5;
            *value = ((uint32_t)raw * 345 + 186) / 372;
            return 1;
        }
        /* H-res mode 2 at default MTreg. The wire unit is 0.5 lx. */
        *value = ((uint32_t)raw * 5 + 3) / 6;
        return 0;
    }
    *value = high;
    return 1;
}
