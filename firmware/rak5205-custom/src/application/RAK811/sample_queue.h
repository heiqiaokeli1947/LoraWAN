#ifndef RAK5205_SAMPLE_QUEUE_H
#define RAK5205_SAMPLE_QUEUE_H
#include <stdbool.h>
#include <stdint.h>

#define SAMPLE_VALUES_SIZE 30
#define SAMPLE_FRAME_SIZE 40

void SampleQueueInit(void);
uint32_t SampleQueueRuntime(uint32_t generation);
bool SampleQueueBeginCycle(void);
void SampleQueueRetrySent(uint32_t id);
void SampleClockSet(uint32_t utc);
void SampleClockSetFromPacket(uint32_t utc, uint32_t sample_sequence);
bool SampleQueuePush(const uint8_t values[SAMPLE_VALUES_SIZE]);
bool SampleQueueNext(uint8_t frame[SAMPLE_FRAME_SIZE], bool prefer_oldest);
void SampleQueueAck(uint32_t sequence);
#endif
