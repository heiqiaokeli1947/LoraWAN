#include "node_runtime.h"
#include "sample_queue.h"
#include "board.h"
#include "stm32l1xx_hal_flash_ex.h"

#define STATE_ADDRESS 0x08080400u
#define SLOT_COUNT 32u
#define STATE_MAGIC 0x52410000u

typedef struct {
    uint32_t sequence;
    uint32_t seconds;
    uint32_t type_and_boots;
    uint32_t commit;
} Record;

static bool enabled;
static uint8_t slot = SLOT_COUNT - 1;
static Record saved;
static uint32_t last_tick;
static uint32_t elapsed_seconds;
static uint32_t session_seconds;
static uint32_t fraction_ms;

static uint16_t crc16(const Record *entry)
{
    const uint8_t *bytes = (const uint8_t *)entry;
    uint16_t crc = 0xffff;
    for (unsigned i = 0; i < 12; ++i) {
        crc ^= (uint16_t)bytes[i] << 8;
        for (unsigned bit = 0; bit < 8; ++bit) crc = (crc << 1) ^ ((crc & 0x8000) ? 0x1021 : 0);
    }
    return crc;
}

static uint32_t SaturatingAdd(uint32_t a, uint32_t b)
{
    return b > UINT32_MAX - a ? UINT32_MAX : a + b;
}

static void UpdateTime(void)
{
    uint32_t now = TimerGetCurrentTime();
    uint32_t elapsed = now - last_tick;
    last_tick = now;
    uint32_t remainder = fraction_ms + elapsed % 1000;
    uint32_t seconds = elapsed / 1000 + remainder / 1000;
    fraction_ms = remainder % 1000;
    session_seconds = SaturatingAdd(session_seconds, seconds);
    elapsed_seconds = SaturatingAdd(elapsed_seconds, seconds);
}

static bool WriteWord(uint32_t address, uint32_t value)
{
    if (*(volatile const uint32_t *)address == value) return true;
    return HAL_FLASHEx_DATAEEPROM_Program(FLASH_TYPEPROGRAMDATA_WORD, address, value) == HAL_OK
        && *(volatile const uint32_t *)address == value;
}

void NodeRuntimeInit(bool power_on)
{
    const volatile Record *records = (const volatile Record *)STATE_ADDRESS;
    bool empty = true;
    for (unsigned i = 0; i < SLOT_COUNT; ++i) {
        Record item = records[i];
        if (item.sequence || item.seconds || item.type_and_boots || item.commit) empty = false;
        if (item.commit != (STATE_MAGIC | crc16(&item))) continue;
        if (!enabled || (int32_t)(item.sequence - saved.sequence) > 0) {
            enabled = true;
            saved = item;
            slot = i;
        }
    }
    enabled |= empty;
    if (enabled && !empty) {
        uint32_t recovered = SampleQueueRuntime(saved.sequence);
        if (recovered > saved.seconds) saved.seconds = recovered;
    }
    last_tick = TimerGetCurrentTime();
    if (enabled && power_on && NodePowerCount() < UINT16_MAX) {
        if (!NodeSetStats(saved.seconds, NodeType(), NodePowerCount() + 1)) enabled = false;
    }
}

uint32_t NodeRuntimeGeneration(void) { return saved.sequence; }
bool NodeRuntimeReady(void) { return enabled; }
uint16_t NodeType(void) { return saved.type_and_boots >> 16; }
uint16_t NodePowerCount(void) { return saved.type_and_boots & 0xffff; }
uint32_t NodeRuntimeSeconds(void) { UpdateTime(); return SaturatingAdd(saved.seconds, elapsed_seconds); }
uint32_t NodeSessionSeconds(void) { UpdateTime(); return session_seconds; }

bool NodeSetStats(uint32_t seconds, uint16_t type, uint16_t power_count)
{
    if (!enabled) return false;
    UpdateTime();
    Record next = { saved.sequence + 1, seconds, ((uint32_t)type << 16) | power_count, 0 };
    next.commit = STATE_MAGIC | crc16(&next);
    uint8_t next_slot = (slot + 1) % SLOT_COUNT;
    uint32_t address = STATE_ADDRESS + sizeof(Record) * next_slot;
    if ((FLASH->PECR & FLASH_PECR_PELOCK) != 0 && HAL_FLASHEx_DATAEEPROM_Unlock() != HAL_OK) return false;
    bool written = WriteWord(address + 12, 0) && WriteWord(address, next.sequence)
        && WriteWord(address + 4, next.seconds) && WriteWord(address + 8, next.type_and_boots)
        && WriteWord(address + 12, next.commit);
    HAL_FLASHEx_DATAEEPROM_Lock();
    if (!written) return false;
    slot = next_slot;
    saved = next;
    elapsed_seconds = 0;
    return true;
}

void NodeRuntimeCheckpoint(void)
{
    uint32_t seconds = NodeRuntimeSeconds();
    if (enabled && elapsed_seconds >= 900) NodeSetStats(seconds, NodeType(), NodePowerCount());
}
