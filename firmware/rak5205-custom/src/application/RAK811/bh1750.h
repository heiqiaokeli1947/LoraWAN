#ifndef RAK5205_BH1750_H
#define RAK5205_BH1750_H
#include <stdint.h>

/* Bit 0: high range. Bit 1: absent/read failure. Bit 2: saturated. */
uint8_t Bh1750Read(uint16_t *value);
#endif
