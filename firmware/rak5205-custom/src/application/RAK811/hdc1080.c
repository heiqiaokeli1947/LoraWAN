#include "hdc1080.h"
#include "board.h"
#include "delay.h"

/* STM32 HAL takes the seven-bit address shifted left by one. */
#define HDC1080_ADDRESS (0x40u << 1)
#define HDC1080_TIMEOUT_MS 10u

static bool read_id(uint8_t reg, uint16_t expected)
{
    uint8_t data[2];
    if (HAL_I2C_Mem_Read(&I2c.I2c, HDC1080_ADDRESS, reg, I2C_MEMADD_SIZE_8BIT,
                         data, sizeof(data), HDC1080_TIMEOUT_MS) != HAL_OK) {
        return false;
    }
    return (((uint16_t)data[0] << 8) | data[1]) == expected;
}

bool Hdc1080Read(int16_t *temperature_centi_c, uint16_t *humidity_centi_pct)
{
    uint8_t config[] = {0x10, 0x00};
    uint8_t trigger = 0x00;
    uint8_t data[4];

    // A sensor may have been unplugged or power-cycled since the last sample.
    if (!read_id(0xFE, 0x5449) || !read_id(0xFF, 0x1050)
        || HAL_I2C_Mem_Write(&I2c.I2c, HDC1080_ADDRESS, 0x02, I2C_MEMADD_SIZE_8BIT,
                            config, sizeof(config), HDC1080_TIMEOUT_MS) != HAL_OK) {
        return false;
    }
    if (HAL_I2C_Master_Transmit(&I2c.I2c, HDC1080_ADDRESS, &trigger, 1,
                                HDC1080_TIMEOUT_MS) != HAL_OK) {
        return false;
    }
    DelayMs(20);
    if (HAL_I2C_Master_Receive(&I2c.I2c, HDC1080_ADDRESS, data, sizeof(data),
                               HDC1080_TIMEOUT_MS) != HAL_OK) {
        return false;
    }

    uint32_t raw_temperature = ((uint32_t)data[0] << 8) | data[1];
    uint32_t raw_humidity = ((uint32_t)data[2] << 8) | data[3];
    *temperature_centi_c = (int16_t)((int32_t)((raw_temperature * 16500u + 32768u) >> 16) - 4000);
    *humidity_centi_pct = (uint16_t)((raw_humidity * 10000u + 32768u) >> 16);
    return true;
}
