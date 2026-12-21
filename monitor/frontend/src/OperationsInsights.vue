<script setup>
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'

const emit = defineEmits(['history'])
const { gateways, alertsOnly, refreshKey } = defineProps({ alertsOnly: Boolean, refreshKey: Number, gateways: { type: Array, required: true } })
const source = ref('storage')
const picked = ref(null)
const metric = ref('database')
const hours = ref(24)
const minutes = ref(15)
const trend = ref(null)
const selected = ref(null)
const focusSamples = ref(false)
const alerts = ref(null)
const trendError = ref(false)
const alertError = ref(false)
const alertBusy = ref(false)
const trendBusy = ref(false)
const showResolved = ref(false)
const alertSearch = ref('')
const alertLevel = ref('')
const alertType = ref('')
const alertDays = ref(0)
const alertPage = ref(1)
const alertPageCount = computed(() => Math.max(1, Math.ceil((alerts.value?.total ?? 0) / 20)))
const ranges = [[1, '1 小时'], [6, '6 小时'], [24, '24 小时'], [168, '7 天'], [720, '30 天']]
const grains = [[1, '1 分钟'], [5, '5 分钟'], [15, '15 分钟'], [60, '1 小时'], [360, '6 小时'], [1440, '1 天']]
const storageMetrics = [
  ['database', '数据库占用', 'MiB', 1048576], ['free', '磁盘可用', 'GiB', 1073741824],
  ['hour', '最近 1 小时入库', '条', 1], ['day', '最近 24 小时入库', '条', 1]
]
const hostMetrics = [
  ['cpu', 'CPU 使用率', '%', 1], ['memory', '内存使用率', '%', 1], ['disk', '根分区使用率', '%', 1],
  ['rx', '接收速率', 'KiB/s', 1024], ['tx', '发送速率', 'KiB/s', 1024], ['wifi', 'Wi-Fi RSSI', 'dBm', 1],
  ['rssi', 'LoRa RSSI', 'dBm', 1], ['snr', 'LoRa SNR', 'dB', 1]
]
const options = computed(() => source.value === 'storage' ? storageMetrics : hostMetrics)
const colors = ['#08776a', '#435dc5', '#a14318', '#863fab', '#216785', '#9b2867']
const dashes = ['', '7 3', '3 3', '9 3 2 3']
const sources = computed(() => source.value === 'storage'
  ? [{ id: 'storage', name: '主节点存储', color: colors[0], dash: '' }]
  : gateways.map((gateway, index) => ({
    ...gateway, color: colors[index % colors.length], dash: dashes[index % dashes.length]
  })).filter(gateway => picked.value === null || picked.value.includes(gateway.id)))
const activeMetric = computed(() => options.value.find(([key]) => key === metric.value) || options.value[0])
const validGrains = computed(() => grains.filter(([step]) =>
  hours.value * 60 / step <= 720 && step <= hours.value * 60 / 3 && hours.value * 60 % step === 0))
const date = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hour12: false
})
const number = new Intl.NumberFormat('zh-CN', { maximumFractionDigits: 2 })
const scaled = value => number.format(value / activeMetric.value[3])
const label = value => `${scaled(value)} ${activeMetric.value[2]}`
const clock = timestamp => date.format(timestamp)
function elapsed(alert) {
  const minutes = Math.floor(((alert.resolvedAt || Date.now()) - alert.startedAt)/60000)
  if (minutes < 1) return '不足 1 分钟'
  if (minutes >= 1440) return Math.floor(minutes / 1440) + ' 天 ' + Math.floor(minutes % 1440 / 60) + ' 小时'
  if (minutes >= 60) return Math.floor(minutes / 60) + ' 小时 ' + minutes % 60 + ' 分钟'
  return minutes + ' 分钟'
}
const duration = seconds => seconds % 60 === 0 ? `${seconds / 60} 分钟` : `${seconds} 秒`
const alertGroups = computed(() => {
  const groups = new Map()
  for (const alert of alerts.value?.rows ?? []) {
    const key = alert.level + ':' + alert.title
    if (!groups.has(key)) groups.set(key, [])
    groups.get(key).push(alert)
  }
  return [...groups.values()]
})

function changeSource() {
  metric.value = options.value[0][0]
}

function toggleGateway(id, checked) {
  const ids = sources.value.map(gateway => gateway.id)
  picked.value = checked ? [...ids, id] : ids.filter(value => value !== id)
}

function changeRange() {
  if (!validGrains.value.some(([step]) => step === minutes.value)) minutes.value = validGrains.value[0][0]
}

const chartPanel = ref(null)
const chartWidth = ref(800)
const chartObserver = new ResizeObserver(entries => {
  chartWidth.value = Math.max(280, Math.min(1200, entries[0].contentRect.width - 24))
})
const plot = computed(() => {
  const data = trend.value
  if (!data) return null
  const values = data.series.flatMap(series => series.points)
  if (!values.length) return null
  let low = Infinity
  let high = -Infinity
  for (const value of values) {
    low = Math.min(low, value.min)
    high = Math.max(high, value.max)
  }
  const padding = high === low ? Math.max(Math.abs(high) * 0.04, activeMetric.value[3] * 0.01) : (high - low) * 0.1
  const percent = activeMetric.value[2] === '%'
  const min = percent ? Math.max(0, low - padding) : low - padding
  const max = percent ? Math.min(100, high + padding) : high + padding
  const first = values.reduce((earliest, point) => Math.min(earliest, point.time), data.end)
  const last = values.reduce((latest, point) => Math.max(latest, point.time), data.start)
  const start = focusSamples.value ? first : data.start
  const end = focusSamples.value ? last + data.step : data.end
  const slots = (end - start) / data.step
  const left = chartWidth.value < 550 ? 59 : 82
  const right = chartWidth.value - 13
  const x = time => left + (time - start) / (end - start) * (right - left)
  const y = value => 207 - (value - min) / (max - min) * 171
  const series = data.series.map(device => {
    const segments = []
    for (const point of device.points) {
      const segment = segments.at(-1)
      if (!segment || point.time - segment.at(-1).time > data.step) segments.push([point])
      else segment.push(point)
    }
    return { ...device, segments, byTime: new Map(device.points.map(point => [point.time, point])) }
  })
  const marks = chartWidth.value < 480 ? [start, end] :
    [...new Set([start, start + Math.round(slots / 2) * data.step, end])]
  return { series, left, right, start, end, slots, step: data.step, first, last, x, y, marks, ticks: [max, (min + max) / 2, min] }
})

const time = computed(() => plot.value
  ? plot.value.start + (selected.value ?? plot.value.slots - 1) * plot.value.step : undefined)
const readings = computed(() => plot.value?.series.map(series => ({
  ...series, point: series.byTime.get(time.value)
})) || [])

function hover(event) {
  const graph = event.currentTarget
  const matrix = graph.getScreenCTM()
  if (!matrix) return
  const { x } = new DOMPoint(event.clientX, event.clientY).matrixTransform(matrix.inverse())
  const fraction = (x - plot.value.left) / (plot.value.right - plot.value.left)
  selected.value = fraction >= 0 && fraction <= 1
    ? Math.min(plot.value.slots - 1, Math.round(fraction * plot.value.slots)) : null
}

let trendRequest
let alertRequest
let timer
async function get(url, request) {
  const timeout = setTimeout(() => request.abort(), 6000)
  try {
    const response = await fetch(url, { signal: request.signal, cache: 'no-store' })
    if (!response.ok) throw new Error('Operations request failed')
    return await response.json()
  } finally {
    clearTimeout(timeout)
  }
}

async function loadTrend() {
  if (alertsOnly) return
  trendRequest?.abort()
  const request = new AbortController()
  trendRequest = request
  const devices = sources.value
  trendBusy.value = devices.length > 0
  if (!devices.length) { trend.value = null; return }
  const query = new URLSearchParams({ metric: metric.value, hours: hours.value, minutes: minutes.value })
  try {
    const fetchSeries = async (device, windowEnd) => {
      const parameters = new URLSearchParams(query)
      parameters.set('source', device.id)
      if (windowEnd !== undefined) parameters.set('windowEnd', windowEnd)
      return { ...device, ...await get('/api/operations/trend?' + parameters, request) }
    }
    const [first, ...remaining] = devices
    const initial = await fetchSeries(first)
    if (trendRequest !== request) return
    const results = await Promise.allSettled(remaining.map(device => fetchSeries(device, initial.end)))
    if (trendRequest !== request) return
    const series = [initial, ...results.filter(result => result.status === 'fulfilled').map(result => result.value)]
    const failed = results.some(result => result.status === 'rejected')
    if (series.length) {
      trend.value = {
        start: initial.start,
        end: initial.end,
        step: initial.step,
        series
      }
    }
    selected.value = null
    trendError.value = failed
  } catch {
    if (trendRequest === request) trendError.value = true
  } finally {
    if (trendRequest === request) trendBusy.value = false
  }
}

const acting = ref(null)
const actionError = ref('')
async function changeAlert(alert, action) {
  if (acting.value) return
  acting.value = alert.id
  actionError.value = ''
  try {
    const result = await fetch('/api/operations/alerts/' + alert.id, {
      method:'PUT', headers:{'Content-Type':'application/json'}, body:JSON.stringify(action),
      signal:AbortSignal.timeout(15000)
    })
    if (!result.ok) throw new Error()
  } catch {
    actionError.value = '操作未确认，请核对刷新后的告警状态。'
  } finally {
    await loadAlerts()
    acting.value = null
  }
}
function advice(key) {
  if (key.endsWith(':device')) return '检查供电与入网。计划离线可在设备管理中切换为维护。'
  if (key.endsWith(':offline')) return '检查网关供电、网络和采集心跳。'
  if (key.endsWith(':spool-errors')) return '检查缓存容量、磁盘空间及 SQLite 写入日志。'
  if (key === 'inbox-invalid') return '核对会话、帧完整性与报文格式。隔离副本不等于采样丢失。'
  if (key === 'broker') return '检查 MQTT 和采集进程。'
  return '在运维监控中查看对应指标的趋势和采集时间。'
}
const muted = a => a.mutedUntil > Date.now()
const reasonNames = {MissingSession:'缺少会话', 'Invalid MIC':'完整性校验失败', 'Invalid capture time':'采集时间异常',
  'Unsupported port':'不支持的端口', 'Empty frame':'空帧', 'Invalid uplink':'无效上行', IllegalArgumentException:'参数或格式异常'}
async function loadAlerts() {
  alertRequest?.abort()
  const request = new AbortController()
  alertRequest = request
  alertBusy.value = true
  try {
    const params = new URLSearchParams({ resolved: showResolved.value, search: alertSearch.value,
      type: alertType.value, days: alertDays.value, page: alertPage.value })
    if (alertLevel.value) params.set('level', alertLevel.value)
    const data = await get('/api/operations/alerts?' + params, request)
    if (alertRequest !== request) return
    alerts.value = data
    alertPage.value = data.page
    alertError.value = false
  } catch {
    if (alertRequest === request) alertError.value = true
  } finally {
    if (alertRequest === request) alertBusy.value = false
  }
}
function filterAlerts() {
  alertPage.value = 1
  loadAlerts()
}
function turnAlertPage(step) {
  alertPage.value += step
  loadAlerts()
}
watch([showResolved, alertLevel, alertType, alertDays], filterAlerts)

watch([source, metric, hours, minutes, () => sources.value.map(device => device.id).join(',')], () => {
  trend.value = null
  trendError.value = false
  loadTrend()
})
watch(focusSamples, () => { selected.value = null })
function refreshInsights() {
  if (document.hidden) return
  if (alertsOnly) loadAlerts()
  else loadTrend()
}
watch(() => refreshKey, refreshInsights)
onMounted(() => {
  if (chartPanel.value) chartObserver.observe(chartPanel.value)
  refreshInsights()
  document.addEventListener('visibilitychange', refreshInsights)
  timer = setInterval(refreshInsights, 30_000)
})
onUnmounted(() => {
  document.removeEventListener('visibilitychange', refreshInsights)
  chartObserver.disconnect()
  clearInterval(timer)
  trendRequest?.abort()
  alertRequest?.abort()
})
</script>

<template>
  <article v-if="alertsOnly" class="node insight alarms">
    <header>
      <h2>告警记录</h2>
      <div class="alert-toggles">
        <button type="button" :aria-pressed="!showResolved" @click="showResolved = false">当前</button>
        <button type="button" :aria-pressed="showResolved" @click="showResolved = true">已结束</button>
      </div>
    </header>
    <div v-if="alerts?.summary" class="alert-totals">
      <button @click="showResolved = false; alertLevel = 'CRITICAL'">当前严重 <strong>{{ alerts.summary.critical }}</strong></button>
      <button @click="showResolved = false; alertLevel = 'WARNING'">当前警告 <strong>{{ alerts.summary.warning }}</strong></button>
      <button @click="showResolved = false; alertLevel = ''; alertType = ''; alertSearch = ''; filterAlerts()">涉及来源 <strong>{{ alerts.summary.sources }}</strong></button>
    </div>
    <form class="trend-filters" @submit.prevent="filterAlerts">
      <label>设备或来源 <input v-model="alertSearch" type="search" placeholder="名称或设备标识"></label>
      <label>级别 <select v-model="alertLevel"><option value="">全部</option>
        <option value="CRITICAL">严重</option><option value="WARNING">警告</option></select></label>
      <label>类型 <select v-model="alertType"><option value="">全部</option>
        <option v-for="type in alerts?.types" :key="type">{{ type }}</option></select></label>
      <label v-if="showResolved">恢复时间 <select v-model.number="alertDays">
        <option :value="0">全部</option><option :value="1">近一天</option><option :value="7">近七天</option>
        <option :value="30">近三十天</option></select></label>
      <div><button type="submit" :disabled="alertBusy">查询</button></div>
    </form>
    <p v-if="actionError" class="notice" role="alert">{{ actionError }}</p>
    <small>确认仅标记已知晓。静默期间保留记录并从顶部计数中排除，级别变化会重新提醒。</small>
    <p v-if="alertBusy" role="status"><span class="loading-spinner" aria-hidden="true"></span>正在读取告警…</p>
    <p v-if="alertError || alerts?.storageStale" class="notice" role="status">告警数据暂时无法完整刷新，请核查数据库状态。</p>
    <p v-else-if="!alertBusy && !alertGroups.length" role="status">没有符合条件的告警。</p>
    <div v-for="group in alertGroups" :key="group[0].level + group[0].title">
      <details :open="group.length === 1">
        <summary>{{ group[0].level === 'CRITICAL' ? '严重' : '警告' }} · {{ group[0].title }} · 本页 {{ group.length }} 条</summary>
        <ul class="alert-list">
      <li v-for="alert in group" :key="alert.id">
        <span class="alert-level" :class="alert.level.toLowerCase()">{{ alert.level === 'CRITICAL' ? '严重' : '警告' }}</span>
        <div class="alarm-info"><strong>{{ alert.source }}</strong>
          <small>{{ alert.title }} · 持续 {{ elapsed(alert) }}</small>
          <small v-if="!alert.resolvedAt">{{ advice(alert.key) }}</small>
          <small v-if="!alert.resolvedAt && alert.key === 'inbox-invalid'">近 15 分钟
            <span v-for="(n, reason) in alerts.recentReasons" :key="reason">{{ reasonNames[reason] || reason }} × {{ n }}　</span>
          </small>
          <small v-if="alert.acknowledgedAt">已确认 · {{ clock(alert.acknowledgedAt) }}</small>
          <small v-if="!alert.resolvedAt && muted(alert)">静默至 {{ clock(alert.mutedUntil) }}</small>
        </div>
        <template v-if="!alert.resolvedAt">
          <span v-if="acting === alert.id" class="loading-spinner" role="status" aria-label="正在处理"></span>
          <button v-if="!alert.acknowledgedAt" :disabled="!!acting" @click="changeAlert(alert,'ACK')">确认</button>
          <button :disabled="!!acting" @click="changeAlert(alert, muted(alert)?'UNMUTE':'MUTE')">{{ muted(alert)?'取消静默':'静默 1 小时' }}</button>
        </template>
        <button v-if="alert.key.endsWith(':device')" class="text-action" @click="emit('history', alert.key.split(':')[0])">查看数据</button>
        <small>{{ alert.resolvedAt ? (alert.closedByMode ? '监控关闭于 ' : '恢复于 ') + clock(alert.resolvedAt) : '开始于 ' + clock(alert.startedAt) }}</small>
      </li>
        </ul>
      </details>
    </div>
    <div v-if="alertPageCount > 1" class="alert-toggles">
      <button type="button" :disabled="alertBusy || alertPage <= 1" @click="turnAlertPage(-1)">上一页</button>
      <span>第 {{ alertPage }} / {{ alertPageCount }} 页 · {{ alerts.total }} 条</span>
      <button type="button" :disabled="alertBusy || alertPage >= alertPageCount" @click="turnAlertPage(1)">下一页</button>
    </div>
    <details>
      <summary>告警规则</summary>
      <p>网关采集达到 90 秒未更新发出警告，180 秒为严重。节点警告阈值取 2 个上报周期加 30 秒与以下下限的较大值，严重取 3 个周期加 60 秒与对应下限的较大值。下限为
        {{ duration(alerts?.nodeWarning ?? 300) }}警告，{{ duration(alerts?.nodeCritical ?? 900) }}为严重。未确认周期时使用下限。近 15 分钟内副本异常达到 1 / 5 次、隔离达到 1 / 100 条分别触发警告和严重。</p>
      <p>CPU 使用率 80% / 95%，内存和磁盘 80% / 90%，Wi‑Fi −75 / −85 dBm，LoRa RSSI −115 / −125 dBm。资源和信号规则连续 3 次评估满足同一级别后生效，评估间隔约 30 秒。</p>
    </details>
  </article>

  <article v-else ref="chartPanel" class="node insight">
    <header>
      <h2>指标趋势</h2>
      <span class="chart-key">折线为均值 · 竖线为最小值至最大值</span>
    </header>
    <p v-if="trendBusy" role="status"><span class="loading-spinner" aria-hidden="true"></span>正在读取趋势…</p>
    <div class="trend-filters">
      <label>监控对象<select v-model="source" @change="changeSource">
        <option value="storage">主节点存储</option>
        <option value="gateways">网关对比</option>
      </select></label>
      <label>指标<select v-model="metric">
        <option v-for="[key, name] in options" :key="key" :value="key">{{ name }}</option>
      </select></label>
      <label>时间范围<select v-model.number="hours" @change="changeRange">
        <option v-for="[value, name] in ranges" :key="value" :value="value">{{ name }}</option>
      </select></label>
      <label>聚合粒度<select v-model.number="minutes">
        <option v-for="[value, name] in validGrains" :key="value" :value="value">{{ name }}</option>
      </select></label>
    </div>
    <fieldset v-if="source === 'gateways'" class="chart-legend">
      <legend>选择网关</legend>
      <label v-for="(gateway, index) in gateways" :key="gateway.id">
        <input type="checkbox" :checked="picked === null || picked.includes(gateway.id)"
          @change="toggleGateway(gateway.id, $event.target.checked)" />
        <svg viewBox="0 0 24 8" aria-hidden="true">
          <line x1="0" x2="24" y1="4" y2="4" :stroke="colors[index % colors.length]"
            :stroke-dasharray="dashes[index % dashes.length]" stroke-width="3" />
        </svg>
        {{ gateway.name }}
      </label>
    </fieldset>
    <p v-if="!sources.length" class="chart-empty" role="status">请选择至少一台网关。</p>
    <p v-else-if="trendError" class="notice" role="status">部分或全部指标趋势暂时无法刷新。</p>
    <div v-if="plot" class="chart-wrap">
      <div class="chart-coverage">
        <span>有样本时段 {{ clock(plot.first) }} 至 {{ clock(plot.last + plot.step) }}（北京时间）</span>
        <label><input v-model="focusSamples" type="checkbox" /> 仅查看有样本时段</label>
      </div>
      <svg :viewBox="'0 0 ' + chartWidth + ' 242'" role="img" :aria-label="activeMetric[1] + '趋势图'" @pointerdown="hover" @pointermove="hover" @pointerleave="$event.pointerType === 'mouse' && (selected = null)">
        <g v-for="tick in plot.ticks" :key="tick" class="chart-axis">
          <line :x1="plot.left" :x2="plot.right" :y1="plot.y(tick)" :y2="plot.y(tick)" />
          <text :x="plot.left - 7" :y="plot.y(tick) + 4" text-anchor="end">{{ scaled(tick) }}</text>
        </g>
        <text :x="plot.left" y="23" class="chart-axis">{{ activeMetric[2] }}</text>
        <text v-for="(mark, index) in plot.marks" :key="mark" :x="plot.x(mark)" y="231"
          :text-anchor="index === 0 ? 'start' : index === plot.marks.length - 1 ? 'end' : 'middle'" class="chart-axis">{{ clock(mark) }}</text>
        <line v-if="time !== undefined" :x1="plot.x(time)" :x2="plot.x(time)" y1="36" y2="207" class="chart-cursor" />
        <g v-for="device in plot.series" :key="device.id" :aria-label="device.name">
          <line v-for="value in device.points" :key="value.time" :x1="plot.x(value.time)" :x2="plot.x(value.time)"
            :y1="plot.y(value.min)" :y2="plot.y(value.max)" :stroke="device.color" class="chart-range" />
          <polyline v-for="segment in device.segments" :key="segment[0].time"
            :points="segment.map(value => plot.x(value.time) + ',' + plot.y(value.average)).join(' ')"
            :stroke="device.color" :stroke-dasharray="device.dash" class="chart-series" />
          <circle v-for="segment in device.segments.filter(segment => segment.length === 1)" :key="segment[0].time"
            :cx="plot.x(segment[0].time)" :cy="plot.y(segment[0].average)" r="3" :fill="device.color" />
          <circle v-if="device.byTime.has(time)" :cx="plot.x(time)" :cy="plot.y(device.byTime.get(time).average)"
            r="5" :stroke="device.color" fill="white" />
        </g>
      </svg>
      <p v-if="time !== undefined" class="chart-reading">{{ clock(time) }} 至 {{ clock(time + plot.step) }}（北京时间）</p>
      <p v-for="{ id, name, color, point } in readings" :key="id" class="chart-reading">
        <strong :style="{ color }">{{ name }}</strong>
        <template v-if="point"> · 均值 {{ label(point.average) }} · 最小 {{ label(point.min) }} ·
          最大 {{ label(point.max) }} · {{ point.count }} 个样本</template>
        <template v-else> · 该时段无样本</template>
      </p>
      <label v-if="plot.slots > 1" class="chart-slider">查看统计时段
        <input type="range" min="0" :max="plot.slots - 1" :value="selected ?? plot.slots - 1"
          :aria-valuetext="clock(time)" @input="selected = Number($event.target.value)" />
      </label>
    </div>
    <p v-else-if="sources.length && !trendError && !trendBusy" class="chart-empty" role="status">所选时段暂无样本。运维指标从功能启用时开始累计。</p>
  </article>
</template>

<style scoped>
.insight { min-width: 0; padding: clamp(14px, 2vw, 24px); }
header { display: flex; justify-content: space-between; gap: 10px; align-items: center; flex-wrap: wrap; }
h2 { margin: 0; }
.alert-toggles { display: flex; gap: 6px; }
.alert-toggles button { padding: 5px 10px; border: 1px solid #c4d9d6; border-radius: 8px; background: #eef6f4; color: #214b48; }
.alert-toggles button[aria-pressed=true] { background: #164943; color: #fff; }
.alert-list { list-style: none; padding: 0; }
.alert-list li { display: flex; gap: 10px; align-items: center; flex-wrap: wrap; border-top: 1px solid #deebe8; padding: 9px 0; }
.alert-list li div { flex: 1 1 230px; overflow-wrap:anywhere; }
.alert-list li div small { display: block; margin-top: 3px; }
.alert-level { font-size: .82rem; padding: 4px 8px; border-radius: 12px; }
.critical { background: #fce8e6; color: #94321f; }
.warning { background: #faefd1; color: #79520c; }
details { color: #425b68; font-size: .86rem; }
summary { cursor: pointer; }
.trend-filters { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 135px), 1fr)); gap: 8px; margin-top: 15px; }
.trend-filters label { display: grid; gap: 5px; font-size: .84rem; color: #425b68; min-width: 0; }
select { min-width: 0; padding: 7px; border: 1px solid #c4d9d6; border-radius: 7px; background: #f4f9f8; color: #173a41; font: inherit; }
.chart-wrap { background: #f4f9f8; border: 1px solid #dbe9e5; border-radius: 9px; margin-top: 12px; padding: 6px; }
.chart-coverage { display: flex; justify-content: space-between; flex-wrap: wrap; gap: 4px 12px; margin: 4px 9px; font-size: .85rem; color: #425b68; }
svg { width: 100%; display: block; touch-action:pan-y; }
.chart-axis { font-size: 12px; fill: #425b68; }
.chart-axis line { stroke: #cddfda; }
.chart-legend { display: flex; flex-wrap: wrap; gap: 5px 16px; border: 1px solid #dbe9e5; border-radius: 8px; margin: 12px 0 0; }
.chart-legend legend { font-size: .84rem; color: #425b68; }
.chart-legend label { display: inline-flex; align-items: center; gap: 5px; cursor: pointer; }
.chart-legend svg { width: 24px; }
.chart-range { stroke-opacity: .38; stroke-width: 2; }
.chart-series { fill: none; stroke-width: 2.4; }
.chart-cursor { stroke: #7c918e; stroke-dasharray: 3 3; }
.chart-reading, .chart-slider, .chart-key, .chart-empty { font-size: .85rem; color: #425b68; }
.chart-reading, .chart-slider { margin: 4px 9px; }
.chart-slider { display: flex; gap: 8px; align-items: center; }
.chart-slider input { min-width: 0; flex: 1; }
</style>
