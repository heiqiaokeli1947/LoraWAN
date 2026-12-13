<script setup>
import { computed, onMounted, onUnmounted, ref, shallowRef, watch } from 'vue'
import { fetchJson } from './requests'

const props = defineProps({ refreshKey: Number })
const hours = ref(24)
const plot = ref(null)
const width = ref(620)
const series = shallowRef(null)
const loading = ref(true)
const error = ref(false)
const cursor = ref(null)
const options = [[6, '6 小时'], [24, '24 小时'], [168, '7 天']]
const clock = new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', hour: '2-digit', minute: '2-digit', hourCycle: 'h23' })
const date = new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', month: '2-digit', day: '2-digit' })
let observer, controller, timer
async function load() {
  clearTimeout(timer)
  controller?.abort()
  if (document.hidden) return
  const request = new AbortController()
  controller = request
  const minutes = hours.value === 6 ? 5 : hours.value === 24 ? 15 : 60
  loading.value = !series.value
  try {
    const data = await fetchJson('/api/operations/trend?' + new URLSearchParams({
      source: 'storage', metric: 'hour', hours: hours.value, minutes
    }), request.signal)
    if (request.signal.aborted) return
    series.value = data
    cursor.value = null
    error.value = false
  } catch {
    if (!request.signal.aborted) error.value = true
  } finally {
    if (!request.signal.aborted) {
      loading.value = false
      timer = setTimeout(load, 60000)
    }
  }
}
const top = 14
const bottom = 176
const left = 46
const right = computed(() => width.value - 17)
const graph = computed(() => {
  const data = series.value
  if (!data?.points.length) return null
  const values = data.points.map(p => p.average)
  const max = Math.max(...values)
  const min = Math.min(...values)
  const range = Math.max(max - min, max * .08, 4)
  const base = 10 ** Math.floor(Math.log10(range / 4))
  const step = [1, 2, 2.5, 5, 10].map(v => v * base).find(v => v >= range / 4) || base * 10
  const low = Math.max(0, Math.floor((min - range * .05) / step) * step)
  const high = Math.max(low + step * 2, Math.ceil((max + range * .05) / step) * step)
  const x = t => left + (t - data.start) / (data.end - data.start) * (right.value - left)
  const y = n => bottom - (n - low) / (high - low) * (bottom - top)
  const segments = []
  const points = data.points.map((p, index) => {
    if (!index || p.time - data.points[index - 1].time > data.step) segments.push([])
    const dot = { x: x(p.time), y: y(p.average), time: p.time, value: Math.round(p.average) }
    segments.at(-1).push(dot)
    return dot
  })
  const lines = segments.map(s => ({
    path: s.map((p, i) => (i ? 'L' : 'M') + p.x + ',' + p.y).join(' '),
    start: s[0], end: s.at(-1)
  }))
  const ticks = Math.min(6, Math.max(2, Math.floor(width.value / 95)))
  const labels = Array.from({ length: ticks + 1 }, (_, i) => {
    const time = data.start + i / ticks * (data.end - data.start)
    return { x: x(time), text: (hours.value > 24 ? date : clock).format(time) }
  })
  const levels = Array.from({ length: Math.round((high - low) / step) + 1 }, (_, i) => low + i * step)
  return { points, lines, labels, levels, y }
})
const current = computed(() => graph.value?.points[cursor.value] || graph.value?.points.at(-1))
function inspect(event) {
  const rect = event.currentTarget.getBoundingClientRect()
  const pos = (event.clientX - rect.left) * width.value / rect.width
  const points = graph.value.points
  cursor.value = points.reduce((idx, point, i) =>
    Math.abs(point.x - pos) < Math.abs(points[idx].x - pos) ? i : idx, 0)
}
watch(hours, () => { series.value = null; load() })
watch(() => props.refreshKey, load)
onMounted(() => {
  observer = new ResizeObserver(([entry]) => { width.value = Math.max(190, entry.contentRect.width) })
  observer.observe(plot.value)
  document.addEventListener('visibilitychange', load)
  load()
})
onUnmounted(() => {
  controller?.abort()
  clearTimeout(timer)
  observer?.disconnect()
  document.removeEventListener('visibilitychange', load)
})
</script>
<template>
  <section class="panel traffic">
    <header class="panel-title">
      <h2>上报趋势</h2>
      <div class="segments">
        <button v-for="[n, label] in options" :key="n" :aria-pressed="hours === n" @click="hours = n">{{ label }}</button>
      </div>
    </header>
    <div class="chart-caption"><span>滚动 1 小时入库量（条）</span>
      <strong v-if="current">{{ date.format(current.time) }} {{ clock.format(current.time) }} · {{ current.value }} 条</strong>
    </div>
    <div class="traffic-plot" ref="plot">
      <p v-if="loading" role="status"><span class="loading-spinner"></span>正在读取趋势…</p>
      <p v-else-if="error" role="alert">趋势暂时无法刷新。<button @click="load">重试</button></p>
      <p v-else-if="!graph">所选时间内暂无统计样本</p>
      <svg v-else :viewBox="'0 0 ' + width + ' 207'" role="img" aria-label="滚动一小时入库量趋势"
        @pointermove="inspect" @pointerdown="inspect" @pointerleave="cursor = null">
        <defs><linearGradient id="uplink-shade" x1="0" y1="0" x2="0" y2="1">
          <stop offset="0" stop-color="#10ac80" stop-opacity=".27"/>
          <stop offset="1" stop-color="#10ac80" stop-opacity=".015"/>
        </linearGradient></defs>
        <g v-for="n in graph.levels" :key="n">
          <line :x1="left" :x2="right" :y1="graph.y(n)" :y2="graph.y(n)" stroke="#dce5e6" stroke-dasharray="4 4"/>
          <text :x="left-8" :y="graph.y(n)+4" text-anchor="end">{{ n.toLocaleString('zh-CN') }}</text>
        </g>
        <text v-for="(label, i) in graph.labels" :key="i" :x="label.x" y="198"
          :text-anchor="!i ? 'start' : i === graph.labels.length-1 ? 'end' : 'middle'">{{ label.text }}</text>
        <g v-for="line in graph.lines" :key="line.start.time">
          <path :d="line.path + ' V' + bottom + ' H' + line.start.x + ' Z'" fill="url(#uplink-shade)"/>
          <path :d="line.path" fill="none" stroke="#059669" stroke-width="2.4" stroke-linejoin="round"/>
          <circle v-if="line.start === line.end" :cx="line.start.x" :cy="line.start.y" r="2" fill="#059669"/>
        </g>
        <line :x1="current.x" :x2="current.x" :y1="top" :y2="bottom" stroke="#0ba57d" stroke-dasharray="3 4" opacity=".6"/>
        <circle :cx="current.x" :cy="current.y" r="9" fill="#0ca87f" opacity=".16"/>
        <circle :cx="current.x" :cy="current.y" r="4.5" fill="#059669" stroke="#fff" stroke-width="2"/>
      </svg>
    </div>
  </section>
</template>
