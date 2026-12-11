<script setup>
import { computed, onMounted, onUnmounted, ref } from 'vue'

const props = defineProps({ device: { type: Object, required: true } })
defineEmits(['close'])
const url = '/api/devices/' + props.device.id + '/remote-config'
const state = ref(null)
const interval = ref(null)
const gps = ref(null)
const error = ref('')
const busy = ref(false)
const checking = ref(true)
let timer
let active = true
const pending = computed(() => ['pending', 'delivery_unknown'].includes(state.value?.state))
const locked = computed(() => busy.value || checking.value || pending.value || !state.value)
const labels = {
  idle: '尚未查询节点配置',
  applied: '节点已确认实际配置',
  rejected: '节点拒绝参数，已回报当前配置',
  storage_error: '节点保存失败',
  pending: '等待节点回执',
  delivery_unknown: 'MQTT 投递状态未知，等待节点回执'
}
async function request(command) {
  const response = await fetch(url, { ...(command ? {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(command)
  } : { cache: 'no-store' }), signal: AbortSignal.timeout(10000) })
  if (!response.ok) {
    if (response.status === 409) throw new Error('上一条指令仍在等待确认。')
    if (response.status === 412) throw new Error('请等节点刷入新版固件并收到第一条环境报文后再试。')
    throw new Error('无法读取或下发节点配置。')
  }
  const previous = state.value?.state
  state.value = await response.json()
  if (!previous || pending.value === false && ['pending', 'delivery_unknown'].includes(previous)) {
    interval.value = state.value.intervalSeconds
    gps.value = state.value.gpsSeconds
  }
}
async function poll() {
  try {
    if (!busy.value && (!state.value || pending.value)) {
      await request()
      error.value = ''
    }
  } catch (problem) {
    error.value = problem.message
  } finally {
    checking.value = false
    if (active) timer = setTimeout(poll, 4000)
  }
}
async function submit(command) {
  if (locked.value) return
  busy.value = true
  error.value = ''
  try { await request(command) } catch (problem) {
    error.value = problem.message
    // Reconcile state before unlocking after a timeout or an overlapping command.
    checking.value = true
    try { await request(); checking.value = false } catch {
      state.value = null
    }
  }
  finally { busy.value = false }
}
onMounted(poll)
onUnmounted(() => { active = false; clearTimeout(timer) })
</script>

<template>
  <section class="remote-config" aria-label="节点远程配置">
    <header><h3>{{ device.name }} · 远程配置</h3><button type="button" @click="$emit('close')">关闭</button></header>
    <p role="status"><span v-if="busy || checking || pending" class="loading-spinner" aria-hidden="true"></span>
      {{ busy ? '正在提交指令…' : checking ? '正在读取状态…' : (labels[state?.state] ?? '等待重新读取状态') }}</p>
    <p v-if="state?.intervalSeconds != null">最近回执 · 上报周期 {{ state.intervalSeconds }} 秒 · GPS 超时 {{ state.gpsSeconds }} 秒</p>
    <p v-if="pending">指令等待节点下次 LoRaWAN 上行后的接收窗口。仅支持已刷入新版固件的设备。</p>
    <p v-if="error" class="notice" role="alert">{{ error }}</p>
    <form class="device-form" :aria-busy="busy || checking || pending" @submit.prevent="submit({ intervalSeconds: interval, gpsSeconds: gps })">
      <label>上报周期（秒）<input v-model.number="interval" type="number" required min="10" max="3600" :disabled="locked"></label>
      <label>GPS 定位超时（秒）<input v-model.number="gps" type="number" required min="1" max="300" :disabled="locked"></label>
      <button type="submit" :disabled="locked">下发设置</button>
      <button type="button" :disabled="locked" @click="submit({})">查询节点配置</button>
    </form>
  </section>
</template>

<style scoped>
.remote-config { margin: 16px; padding: 14px; border: 1px solid #c7dbd6; border-radius: 10px; background: #f5faf8; }
header { display: flex; justify-content: space-between; gap: 12px; align-items: center; }
h3 { margin: 0; }
.device-form { padding: 12px 0 0; margin: 0; }
.device-form input { width: 160px; max-width: 100%; }
</style>
