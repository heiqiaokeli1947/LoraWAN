#include "sample_queue.h"
#include <string.h>
#include "board.h"
#include "node_runtime.h"
#include "stm32l1xx_hal_flash_ex.h"

#define QUEUE_FIRST_ADDRESS 0x08080600u
#define QUEUE_SECOND_ADDRESS 0x08080a00u
#define QUEUE_FIRST_SLOTS 8u
#define QUEUE_SLOTS 28u
#define QUEUE_MAGIC 0x51000000u
#define QUEUE_ACK 0x41434b31u

typedef struct {
    uint32_t sequence, boot_sequence, seconds, utc;
    uint8_t values[SAMPLE_VALUES_SIZE];
    uint8_t reserved[2];
    uint32_t generation; // offset 48, already covered by the slot checksum
    uint8_t unused[4];
    uint32_t commit, ack;
} Sample;
typedef char VerifySampleSize[sizeof(Sample) == 64 ? 1 : -1];
static bool enabled;
static bool overflow;
static uint32_t sequence;
static uint32_t boot_sequence;
static uint32_t clock_seconds;
static uint32_t clock_at;
static uint8_t latest_slot;
static uint32_t latest_runtime, latest_generation;
static bool runtime_valid;

// The tag shares the existing power-count word at offset 44.
// All pre-2.1.0.13 images wrote zeroes in the reserved bytes.
uint32_t SampleQueueRuntime(uint32_t generation)
{
    return runtime_valid && generation == latest_generation ? latest_runtime : 0;
}
static uint8_t pending[QUEUE_SLOTS];

static const volatile Sample *Slot(unsigned index)
{
    uint32_t address = index < QUEUE_FIRST_SLOTS
        ? QUEUE_FIRST_ADDRESS + index * sizeof(Sample)
        : QUEUE_SECOND_ADDRESS + (index - QUEUE_FIRST_SLOTS) * sizeof(Sample);
    return (const volatile Sample *)address;
}

static uint32_t Checksum(const Sample *sample)
{
    const uint8_t *bytes = (const uint8_t *)sample;
    uint32_t crc = 0xffffffff;
    for (unsigned i = 0; i < 56; ++i) {
        crc ^= bytes[i];
        for (unsigned b = 0; b < 8; ++b) crc = (crc >> 1) ^ ((crc & 1) ? 0xedb88320u : 0);
    }
    return QUEUE_MAGIC | (crc & 0x00ffffff);
}

static bool WriteWord(unsigned slot, unsigned offset, uint32_t value)
{
    uint32_t address = (uint32_t)Slot(slot) + offset;
    if (*(volatile const uint32_t *)address == value) return true;
    return HAL_FLASHEx_DATAEEPROM_Program(FLASH_TYPEPROGRAMDATA_WORD, address, value) == HAL_OK
        && *(volatile const uint32_t *)address == value;
}

void SampleQueueInit(void)
{
    bool blank = true;
    for (unsigned slot = 0; slot < QUEUE_SLOTS; ++slot) {
        Sample sample = *Slot(slot);
        const uint8_t *bytes = (const uint8_t *)&sample;
        for (unsigned i = 0; i < sizeof(sample); ++i) blank &= bytes[i] == 0;
        if (sample.commit != Checksum(&sample)) continue;
        if (!enabled || sample.sequence > sequence) {
            sequence = sample.sequence;
            latest_slot = slot;
            runtime_valid = sample.reserved[0] == 0x52 && sample.reserved[1] == 1;
            latest_generation = sample.generation;
            const uint8_t *p = sample.values + 24;
            latest_runtime = ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16)
                | ((uint32_t)p[2] << 8) | p[3];
        }
        enabled = true;
        pending[slot] = sample.ack != QUEUE_ACK;
    }
    enabled |= blank;
    boot_sequence = sequence + 1;
}

// Count sampling cycles even when a full EEPROM forces a live FPort 5 frame.
// Retry policy is RAM-only. After reset, wait three cycles before replaying.
static uint8_t age[QUEUE_SLOTS];
static uint8_t since_retry = 40, since_ack, recovery, retry_gap;
static uint32_t outstanding;

bool SampleQueueBeginCycle(void)
{
    if (!enabled) return false;
    if (since_retry < 40) ++since_retry;
    if (since_ack < 40) ++since_ack;
    if (recovery) --recovery;
    for (unsigned i = 0; i < QUEUE_SLOTS; ++i)
        if (pending[i] && age[i] < 3) ++age[i];
    return true;
}

static bool RetryDue(unsigned oldest)
{
    if (age[oldest] < 3) return false;
    // Never override a failed attempt with queue pressure alone.
    if (outstanding) return since_retry >= retry_gap;
    unsigned count = 0;
    for (unsigned i = 0; i < QUEUE_SLOTS; ++i) count += pending[i];
    if (count >= 24 && since_ack <= 2) return since_retry >= 1;
    return since_retry >= (recovery ? 2 : 5);
}

void SampleQueueRetrySent(uint32_t id)
{
    retry_gap = outstanding ? (retry_gap >= 20 ? 40 : retry_gap * 2) : 5;
    outstanding = id;
    since_retry = 0;
}

void SampleClockSet(uint32_t utc)
{
    uint32_t now = NodeSessionSeconds();
    if (utc >= 1704067200u && (!clock_seconds || now - clock_at >= 86400)) {
        clock_seconds = utc;
        clock_at = now;
    }
}

void SampleClockSetFromPacket(uint32_t utc, uint32_t sample_sequence)
{
    for (unsigned slot = 0; slot < QUEUE_SLOTS; ++slot) {
        if (pending[slot] && Slot(slot)->sequence == sample_sequence && Slot(slot)->boot_sequence == boot_sequence) {
            uint32_t now = NodeSessionSeconds();
            if (now >= Slot(slot)->seconds) SampleClockSet(utc + now - Slot(slot)->seconds);
            return;
        }
    }
}

bool SampleQueuePush(const uint8_t values[SAMPLE_VALUES_SIZE])
{
    if (!enabled || sequence == UINT32_MAX) return false;
    unsigned slot = (latest_slot + 1) % QUEUE_SLOTS;
    while (slot != latest_slot && pending[slot]) slot = (slot + 1) % QUEUE_SLOTS;
    if (slot == latest_slot && sequence != 0) {
        overflow = true;
        return false;
    }
    Sample sample = {0};
    sample.sequence = sequence + 1;
    sample.boot_sequence = boot_sequence;
    sample.seconds = NodeSessionSeconds();
    sample.utc = clock_seconds ? clock_seconds + (sample.seconds - clock_at) : 0;
    memcpy(sample.values, values, SAMPLE_VALUES_SIZE);
    if (NodeRuntimeReady()) {
        sample.reserved[0] = 0x52;
        sample.reserved[1] = 1;
        sample.generation = NodeRuntimeGeneration();
    }
    sample.commit = Checksum(&sample);
    if ((FLASH->PECR & FLASH_PECR_PELOCK) != 0 && HAL_FLASHEx_DATAEEPROM_Unlock() != HAL_OK) return false;
    bool ok = WriteWord(slot, 56, 0) && WriteWord(slot, 60, 0);
    for (unsigned offset = 0; ok && offset < 56; offset += 4) {
        uint32_t word;
        memcpy(&word, (const uint8_t *)&sample + offset, sizeof(word));
        ok = WriteWord(slot, offset, word);
    }
    if (ok) ok = WriteWord(slot, 56, sample.commit);
    HAL_FLASHEx_DATAEEPROM_Lock();
    if (!ok) return false;
    latest_slot = slot;
    sequence = sample.sequence;
    age[slot] = 0;
    pending[slot] = 1;
    return true;
}

static void Encode32(uint8_t *bytes, uint32_t value)
{
    for (unsigned i = 0; i < 4; ++i) bytes[i] = value >> (24 - 8 * i);
}

bool SampleQueueNext(uint8_t frame[SAMPLE_FRAME_SIZE], bool prefer_oldest)
{
    unsigned slot = QUEUE_SLOTS;
    for (unsigned i = 0; i < QUEUE_SLOTS; ++i) {
        if (!pending[i]) continue;
        if (slot == QUEUE_SLOTS || (prefer_oldest ? Slot(i)->sequence < Slot(slot)->sequence
                                                  : Slot(i)->sequence > Slot(slot)->sequence)) slot = i;
    }
    if (slot == QUEUE_SLOTS || (prefer_oldest && !RetryDue(slot))) return false;
    Sample sample = *Slot(slot);
    uint32_t utc = sample.utc;
    if (!utc && clock_seconds && sample.boot_sequence == boot_sequence) {
        utc = sample.seconds >= clock_at ? clock_seconds + (sample.seconds - clock_at)
                                         : clock_seconds - (clock_at - sample.seconds);
    }
    frame[0] = 1;
    frame[1] = overflow ? 1 : 0;
    Encode32(frame + 2, sample.sequence);
    Encode32(frame + 6, utc);
    memcpy(frame + 10, sample.values, SAMPLE_VALUES_SIZE);
    return true;
}

void SampleQueueAck(uint32_t sequence_to_ack)
{
    for (unsigned slot = 0; slot < QUEUE_SLOTS; ++slot) {
        if (!pending[slot] || Slot(slot)->sequence != sequence_to_ack) continue;
        if ((FLASH->PECR & FLASH_PECR_PELOCK) != 0 && HAL_FLASHEx_DATAEEPROM_Unlock() != HAL_OK) return;
        if (WriteWord(slot, 60, QUEUE_ACK)) {
            pending[slot] = 0;
            if (since_ack >= 3) {
                recovery = 7; // six following cycles
                outstanding = 0;
            }
            since_ack = 0;
            if (sequence_to_ack == outstanding) outstanding = 0;
        }
        HAL_FLASHEx_DATAEEPROM_Lock();
        return;
    }
}
