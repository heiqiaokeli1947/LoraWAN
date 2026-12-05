#ifndef RAK5205_HDC1080_H
#define RAK5205_HDC1080_H

#include <stdbool.h>
#include <stdint.h>

bool Hdc1080Read(int16_t *temperature_centi_c, uint16_t *humidity_centi_pct);

#endif
