<script setup>
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { Satellite, SatelliteDish } from 'lucide-vue-next'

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
const locked = computed(() => busy.value || checking.value || pending.value || state.value?.state === 'timeout' || !state.value)
const gpsKnown = computed(() => typeof state.value?.gpsEnabled === 'boolean')
const gpsStatus = computed(() => {
  if (pending.value && state.value.requestedGpsEnabled != null)
    return state.value.requestedGpsEnabled ? '等待开启回执' : '等待关闭回执'
  if (state.value?.state === 'timeout') return '状态待核实'
  if (gpsKnown.value) return state.value.gpsEnabled ? '按需定位' : '已关闭'
  return state.value?.intervalSeconds != null ? '未返回开关状态' : '待查询'
})
const labels = {
  idle: '尚未查询节点配置',
  applied: '节点已确认实际配置',
  rejected: '节点拒绝参数，已回报当前配置',
  storage_error: '节点保存失败',
  mismatch: '节点回读值与下发目标不一致，请核对后再设置',
  timeout: '自动查询已结束，仍未收到回执。请检查节点并重新查询。',
  pending: '等待节点回执',
  delivery_unknown: 'MQTT 投递状态未知，等待节点回执'
}
async function request(command) {
  const response = await fetch(url, { ...(command ? {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(command)
  } : { cache: 'no-store' }), signal: AbortSignal.timeout(10000) })
  if (!response.ok) {
    if (response.status === 409) throw new Error('上一条指令仍在等待确认。')
    if (response.status === 412) throw new Error('需要支持相应指令的果园固件。收到环境上报后，请先查询节点配置。')
    throw new Error('无法读取或下发节点配置。')
  }
  const previous = state.value?.state
  state.value = await response.json()
  if (!previous || (!pending.value && (command || ['pending', 'delivery_unknown', 'timeout'].includes(previous)))) {
    interval.value = state.value.intervalSeconds
    gps.value = state.value.gpsSeconds
  }
}
async function poll() {
  try {
    if (!busy.value && (!state.value || pending.value || state.value.state === 'timeout')) {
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
  const requery = state.value?.canRequery && !Object.keys(command).length
  if (busy.value || checking.value || (locked.value && !requery)) return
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
onMounted(async () => {
  await poll()
  if (active && state.value?.state === 'idle') await submit({})
})
onUnmounted(() => { active = false; clearTimeout(timer) })
</script>

<template>
  <section class="remote-config" aria-label="节点远程配置">
    <header><h3>{{ device.name }} · 远程配置</h3><button type="button" @click="$emit('close')">关闭</button></header>
    <p role="status"><span v-if="busy || checking || pending" class="loading-spinner" aria-hidden="true"></span>
      {{ busy ? '正在提交指令…' : checking ? '正在读取状态…' : (labels[state?.state] ?? '等待重新读取状态') }}</p>
    <p v-if="pending">
      {{ state.retryCount ? '已自动查询 ' + state.retryCount + ' / 3 次。' : '等待节点下次上报。' }}
      <template v-if="state.retryAt">{{ state.retryCount >= 3 ? '等待至' : '未收到回执将于' }} {{ new Date(state.retryAt).toLocaleTimeString('zh-CN', { hour12: false }) }}{{ state.retryCount >= 3 ? '。' : ' 自动查询。' }}</template>
      <span v-if="state.retryCount < 3">重新入网后优先查询。</span>关闭窗口不影响处理，不重复下发设置。
      <span v-if="state.canRequery">也可手动重新查询。</span>
    </p>
    <p v-if="error" class="notice" role="alert">{{ error }}</p>
    <div class="gps-policy" :class="{ enabled: state?.gpsEnabled }">
      <div class="gps-heading">
        <component :is="state?.gpsEnabled ? SatelliteDish : Satellite" :size="19" aria-hidden="true" />
        <strong>GPS 定位</strong><span role="status">{{ gpsStatus }}</span>
      </div>
      <template v-if="gpsKnown">
        <p v-if="state.state === 'timeout'">上次回执仅供参考，请重新查询后再设置。</p>
        <p v-else>{{ state.gpsEnabled ? '静止时定期定位，移动时加密采样。关闭可节省电量。' : 'GPS 模块已断电，移动时也不会启动。环境数据照常上报。' }}</p>
        <button type="button" :disabled="locked" @click="submit({ gpsEnabled: !state.gpsEnabled })">
          {{ state.gpsEnabled ? '关闭 GPS' : '开启 GPS' }}
        </button>
      </template>
      <p v-else>请先查询节点配置。果园固件 2.1.0.11 起支持独立开关，旧版仍可调整周期和超时。</p>
    </div>
    <p v-if="state?.intervalSeconds != null">最近回执 · 上报周期 {{ state.intervalSeconds }} 秒 · GPS 超时 {{ state.gpsSeconds }} 秒</p>
    <form class="device-form" :aria-busy="busy || checking || pending" @submit.prevent="submit({ intervalSeconds: interval, gpsSeconds: gps })">
      <label>上报周期（秒）<input v-model.number="interval" type="number" required min="10" max="3600" :disabled="locked"></label>
      <label>GPS 定位超时（秒）<input v-model.number="gps" type="number" required min="1" max="300" :disabled="locked"></label>
      <button type="submit" :disabled="locked">下发设置</button>
      <button type="button" :disabled="busy || checking || (locked && !state?.canRequery)" @click="submit({})">查询节点配置</button>
    </form>
  </section>
</template>

<style scoped>
.remote-config { display:grid;gap:10px;overflow-wrap:anywhere; }
header { display: flex; justify-content: space-between; gap: 12px; align-items: center; }
h3 { margin: 0; }
.device-form { padding: 12px 0 0; margin: 0; }
.device-form input { width: 100%; max-width: 100%; }
.gps-policy { display:grid; gap:8px; padding:14px; background:#f4f7f8; border:1px solid var(--edge); border-radius:12px; }
.gps-heading { display:flex; align-items:center; gap:7px; font-size:.94rem; }
.gps-heading span { margin-left:auto; color:var(--muted); font-size:.84rem; }
.gps-policy.enabled { background:#eff9f5; border-color:#c7e8dc; }
.enabled .gps-heading { color:var(--accent); }
.gps-policy button { justify-self:start; min-height:40px; }
@media (max-width:380px) {
  .device-form { grid-template-columns:1fr; }
  .gps-heading { flex-wrap:wrap; }
}
</style>
