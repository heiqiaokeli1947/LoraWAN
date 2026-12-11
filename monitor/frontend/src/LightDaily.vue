<script setup>
import { computed, onMounted, ref } from 'vue'
const props = defineProps({ deviceId: String, rawLux: Number })
const url = '/api/devices/' + props.deviceId
const exposure = ref(null)
const transmission = ref(null)
const status = ref('')
const busy = ref('')
const lux = computed(() => exposure.value && Number.isFinite(props.rawLux) ? props.rawLux / exposure.value.transmission : null)
const number = new Intl.NumberFormat('zh-CN', { maximumFractionDigits: 2 })
async function refresh() {
  const response = await fetch(url + '/light-exposure', { cache: 'no-store' })
  if (!response.ok) throw new Error('无法读取光照统计。')
  exposure.value = await response.json()
  transmission.value = exposure.value.transmission
}
async function request(save = false) {
  if (busy.value) return
  busy.value = save ? '正在保存校准…' : '正在读取光照统计…'
  status.value = ''
  try {
    if (save) {
      const response = await fetch(url + '/light-calibration', { method: 'PUT',
        headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ transmission: transmission.value }) })
      if (!response.ok) throw new Error('无法保存透过率。')
    }
    await refresh()
    status.value = save ? '透过率已保存。' : ''
  } catch (error) {
    status.value = error.message
  } finally {
    busy.value = ''
  }
}
onMounted(() => request())
</script>

<template>
  <section class="history">
    <header class="section-head"><h2>光照统计</h2></header>
    <div v-if="exposure" class="light-content">
      <p>校准照度 {{ lux === null ? '—' : number.format(lux) + ' lx' }} ·
        估算 PPFD {{ lux === null ? '—' : number.format(lux * exposure.daylightFactor) + ' µmol/m²/s' }}</p>
      <p>今日估算 DLI {{ exposure.estimatedDli === null ? '—' : number.format(exposure.estimatedDli) + ' mol/m²' }} ·
        有效样本覆盖 {{ number.format(exposure.coveredSeconds / 3600) }} / {{ number.format(exposure.elapsedSeconds / 3600) }} 小时</p>
      <form @submit.prevent="request(true)">
        <label>透光罩及滤片实测透过率
          <input v-model.number="transmission" type="number" required min="0.01" max="1" step="0.01" :disabled="!!busy">
        </label>
        <button type="submit" :disabled="!!busy">保存校准</button>
        <button type="button" :disabled="!!busy" @click="request()">刷新统计</button>
      </form>
    </div>
    <p v-if="busy || status" class="light-content" role="status"><span v-if="busy" class="loading-spinner" aria-hidden="true"></span>{{ busy || status }}</p>
    <button v-if="!exposure && !busy && status" type="button" @click="request()">重试</button>
  </section>
</template>

<style scoped>
.light-content { margin: 0 18px 14px; }
form { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; margin-top: 12px; }
input { width: 6em; padding: 5px; }
button { background: #e3f2ee; }
</style>
