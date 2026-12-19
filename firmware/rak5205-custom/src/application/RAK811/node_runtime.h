#ifndef RAK5205_NODE_RUNTIME_H
#define RAK5205_NODE_RUNTIME_H
#include <stdbool.h>
#include <stdint.h>

void NodeRuntimeInit(bool power_on);
bool NodeRuntimeReady(void);
uint32_t NodeRuntimeGeneration(void);
uint32_t NodeRuntimeSeconds(void);
uint32_t NodeSessionSeconds(void);
uint16_t NodeType(void);
uint16_t NodePowerCount(void);
bool NodeSetStats(uint32_t seconds, uint16_t type, uint16_t power_count);
void NodeRuntimeCheckpoint(void);
#endif
