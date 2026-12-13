<script setup>
import { computed, nextTick, onMounted, onUnmounted, ref, shallowRef } from 'vue'
import { fetchJson } from './requests'

const props = defineProps({
  gatewayNames: { type: Object, default: () => ({}) },
  initialDeviceId: { type: String, default: '' }
})
const metrics = [
  ['temperature', '板载温度', '°C'], ['humidity', '板载湿度', '%'],
  ['externalTemperature', '外接温度', '°C'], ['externalHumidity', '外接湿度', '%'],
  ['pressure', '气压', 'hPa'], ['lightLux', '光照', 'lx'], ['battery', '电池电压', 'V'],
  ['gasResistance', '气体电阻', 'kΩ'], ['accelerationX', 'X 轴加速度', 'g'],
  ['accelerationY', 'Y 轴加速度', 'g'], ['accelerationZ', 'Z 轴加速度', 'g'],
  ['latitude', '纬度', '°'], ['longitude', '经度', '°'], ['altitude', '海拔', 'm'],
  ['gpsSpeed', 'GPS 速度', 'km/h'], ['gpsCourse', 'GPS 航向', '°'],
  ['runtimeSeconds', '累计运行时长', 's'], ['powerOnCount', '上电次数', '次']
]
const palette = ['#087f70', '#4059b3', '#ad451d', '#8454ad', '#927000', '#bd397c', '#006c91', '#546432']
const devices = ref([])
const selected = ref([])
const metric = ref('temperature')
const resolution = ref(0)
const search = ref('')
const report = shallowRef(null)
const trend = shallowRef(null)
const page = shallowRef(null)
const selectedRow = shallowRef(null)
const detail = ref(null)
const picker = ref(null)
async function inspect(row) {
  selectedRow.value = row
  await nextTick()
  detail.value.showModal()
}
const hover = ref(null)
const cursors = ref([])
const busy = ref(false)
const error = ref('')
const minute = 60_000
const timeFormatter = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hourCycle: 'h23'
})
const fullTime = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', dateStyle: 'short', timeStyle: 'medium', hourCycle: 'h23'
})
const number = new Intl.NumberFormat('zh-CN', { maximumFractionDigits: 6 })
const timestamp = value => value ? fullTime.format(new Date(value)) : '—'
const display = value => Number.isFinite(value) ? number.format(value) : value ?? '—'
const toInput = epoch => new Date(epoch + 480 * minute).toISOString().slice(0, 16)
const parseInput = value => Date.parse(value + ':00+08:00')
const fromInput = ref('')
const toInputValue = ref('')
function preset(hours) {
  const end = Math.ceil((Date.now() + 1) / minute) * minute
  fromInput.value = toInput(end - hours * 60 * minute)
  toInputValue.value = toInput(end)
}
preset(24)

const names = computed(() => Object.fromEntries(devices.value.map(d => [d.id, d.name])))
const deviceName = id => names.value[id] || id.toUpperCase()
const visibleDevices = computed(() => {
  const term = search.value.trim().toLowerCase()
  return devices.value.filter(d => (d.name + ' ' + d.id).toLowerCase().includes(term))
})
const activeMetric = computed(() => metrics.find(([key]) => key === report.value?.metric) || metrics[0])
const bucketLabel = computed(() => {
  const seconds = trend.value?.bucketSeconds
  return seconds ? number.format(seconds / 60) + ' 分钟' : ''
})
const plotElement = ref(null)
const width = ref(840)
const resize = new ResizeObserver(entries => { width.value = Math.max(320, entries[0].contentRect.width) })
const height = 265
const left = 78
const right = computed(() => width.value - 16)
const top = 21
const bottom = 213
const chart = computed(() => {
  const current = report.value
  if (!current || !trend.value?.points.length) return null
  const points = trend.value.points
  const start = Date.parse(current.from)
  const end = Date.parse(current.to)
  const interval = trend.value.bucketSeconds * 1000
  const min = Math.min(...points.map(p => p.min))
  const max = Math.max(...points.map(p => p.max))
  const pad = (max - min || Math.abs(max) || 1) * .08
  const x = t => left + (Math.max(start, t) - start) / (end - start) * (right.value - left)
  const y = n => bottom - (n - min + pad) / (max - min + 2 * pad) * (bottom - top)
  const series = current.ids.map((id, index) => {
    let previous
    const values = points.filter(p => p.device === id).map(p => {
      const t = Date.parse(p.time)
      const point = { ...p, t, x: x(t), y: y(p.average), low: y(p.min), high: y(p.max),
        move: previous === undefined || t - previous > interval }
      previous = t
      return point
    })
    return { id, color: palette[index], values,
      ranges: values.map(p => 'M' + p.x + ' ' + p.low + 'V' + p.high).join(' '),
      path: values.map(p => (p.move ? 'M' : 'L') + p.x + ' ' + p.y).join(' ') }
  })
  const divisions = width.value < 490 ? 1 : width.value < 720 ? 2 : 4
  return {
    start, end, interval, x, series,
    times: Array.from({ length: divisions + 1 }, (_, i) => start + (end - start) * i / divisions),
    levels: Array.from({ length: 5 }, (_, i) => min - pad + (max - min + 2 * pad) * i / 4)
      .map(value => ({ value, y: y(value) }))
  }
})
const stats = computed(() => (chart.value?.series || []).map(({ id, color, values }) => {
  const count = values.reduce((sum, point) => sum + point.count, 0)
  if (!count) return { id, color, count }
  const weighted = values.reduce((sum, point) => sum + point.average * point.count, 0)
  const precision = ['latitude','longitude'].includes(report.value.metric) ? 6 : 3
  const format = value => display(Number(value.toFixed(precision)))
  return { id, color, count, mean: format(weighted / count),
    min: format(Math.min(...values.map(p => p.min))), max: format(Math.max(...values.map(p => p.max))) }
}))
const hoverPoints = computed(() => chart.value?.series.flatMap(series =>
  series.values.filter(p => p.t === hover.value).map(p => ({ ...p, color: series.color }))) || [])
function pointAt(event) {
  const plot = chart.value
  const transform = event.currentTarget.getScreenCTM()
  if (!transform) return
  const { x } = new DOMPoint(event.clientX, event.clientY).matrixTransform(transform.inverse())
  const time = plot.start + (x - left) / (right.value - left) * (plot.end - plot.start)
  const timeAtPointer = Math.max(plot.start, Math.min(plot.end - 1, time))
  hover.value = Math.floor(timeAtPointer / plot.interval) * plot.interval
}

let controller
async function api(path, params, signal) {
  try {
    return await fetchJson(path + (params ? '?' + params : ''), signal, 30000)
  } catch (error) {
    if (error.name === 'AbortError') throw new Error('查询超时，请缩小时间范围。')
    throw new Error('请求失败，请重试（' + error.message + '）')
  }
}
function queryParams(query, cursor) {
  const params = new URLSearchParams({ from: query.from, to: query.to })
  query.ids.forEach(id => params.append('devices', id))
  if (cursor) {
    params.set('before', cursor.receivedAt)
    params.set('beforeId', cursor.id)
  }
  return params
}
async function load(cursorStack, query) {
  controller?.abort()
  const request = new AbortController()
  controller = request
  const newQuery = query !== report.value
  busy.value = true
  error.value = ''
  try {
    const rowRequest = api('/api/node-data/rows', queryParams(query, cursorStack.at(-1)), request.signal)
    const trendParams = queryParams(query)
    trendParams.set('metric', query.metric)
    trendParams.set('bucketSeconds', query.resolution)
    const [rows, trendData] = await Promise.all([
      rowRequest, newQuery ? api('/api/node-data/trend', trendParams, request.signal) : trend.value
    ])
    if (controller !== request) return
    report.value = query
    page.value = rows
    trend.value = trendData
    cursors.value = cursorStack
    selectedRow.value = null
    hover.value = null
  } catch (e) {
    if (controller === request && !request.signal.aborted) {
      error.value = e.message
      request.abort()
    }
  } finally {
    if (controller === request) busy.value = false
  }
}
function run() {
  const from = parseInput(fromInput.value)
  const to = parseInput(toInputValue.value)
  if (!selected.value.length || !(to > from) || to - from > 31 * 24 * 60 * minute) {
    error.value = '请选择 1 至 8 个节点及不超过 31 天的有效时间范围。'
    return
  }
  picker.value.open = false
  load([], { ids: [...selected.value], from: new Date(from).toISOString(), to: new Date(to).toISOString(),
    metric: metric.value, resolution: resolution.value })
}
function next() {
  const last = page.value?.rows.at(-1)
  if (last && page.value.more) load([...cursors.value, last], report.value)
}
function previous() {
  if (cursors.value.length) load(cursors.value.slice(0, -1), report.value)
}
const metricName = key => metrics.find(([name]) => name === key)?.[1] || ({
  deviceType: '设备类型', gpsTime: 'GPS 时间', lightStatus: '光照状态', cacheOverflow: '缓存溢出'
})[key] || key

const directoryRequest = new AbortController()
onMounted(async () => {
  resize.observe(plotElement.value)
  try {
    devices.value = await api('/api/devices', null, directoryRequest.signal)
    selected.value = devices.value.some(d => d.id === props.initialDeviceId) ? [props.initialDeviceId] :
      [...devices.value].filter(d => d.lastSeen)
      .sort((a, b) => Date.parse(b.lastSeen) - Date.parse(a.lastSeen)).slice(0, 1).map(d => d.id)
    if (selected.value.length) run()
  } catch (e) {
    if (!directoryRequest.signal.aborted) error.value = e.message
  }
})
onUnmounted(() => {
  resize.disconnect()
  directoryRequest.abort()
  controller?.abort()
})
</script>

<template>
  <section ref="plotElement" class="node-query" aria-labelledby="node-data-title">
    <form class="query-panel" @submit.prevent="run">
      <header><h2 id="node-data-title">节点数据查询</h2><p>按收包时间查询 · 北京时间</p></header>
      <div class="query-controls">
        <label>开始时间 <input v-model="fromInput" type="datetime-local" required></label>
        <label>结束时间 <input v-model="toInputValue" type="datetime-local" required></label>
        <label>趋势指标 <select v-model="metric">
          <option v-for="[key, label, unit] in metrics" :key="key" :value="key">{{ label }}（{{ unit }}）</option>
        </select></label>
        <label>聚合粒度 <select v-model.number="resolution">
          <option :value="0">自动</option><option :value="60">1 分钟</option>
          <option :value="300">5 分钟</option><option :value="900">15 分钟</option>
          <option :value="3600">1 小时</option><option :value="86400">1 天</option>
        </select></label>
      </div>
      <div class="query-presets">
        <button v-for="[hours, label] in [[1, '近 1 小时'], [24, '近 24 小时'], [168, '近 7 天'], [720, '近 30 天']]"
          :key="hours" type="button" @click="preset(hours)">{{ label }}</button>
      </div>
      <details ref="picker" class="query-picker">
        <summary>对比节点（{{ selected.length }}/8）<span v-for="id in selected" :key="id">{{ deviceName(id) }}</span></summary>
        <input v-model="search" type="search" placeholder="搜索名称或 DevEUI" aria-label="搜索节点">
        <div class="query-nodes">
          <label v-for="device in visibleDevices" :key="device.id">
            <input v-model="selected" type="checkbox" :value="device.id"
              :disabled="selected.length >= 8 && !selected.includes(device.id)">
            <span>{{ device.name }} <small>{{ device.id.toUpperCase() }}</small></span>
          </label>
        </div>
        <p v-if="!visibleDevices.length">没有匹配的设备。</p>
      </details>
      <button class="query-submit primary" :disabled="busy || !selected.length">查询数据</button>
      <p v-if="busy" role="status"><span class="loading-spinner" aria-hidden="true"></span>正在读取节点数据…</p>
      <p v-if="error" role="alert" class="notice">{{ error }}</p>
    </form>

    <section v-if="report" class="query-panel">
      <header><h2>{{ activeMetric[1] }}趋势</h2>
        <p>{{ timestamp(report.from) }} 至 {{ timestamp(report.to) }} · {{ activeMetric[2] }} · {{ bucketLabel }}聚合</p>
      </header>
      <ul v-if="!chart" class="query-legend">
        <li v-for="(id, i) in report.ids" :key="id">
          <span :style="{ background: palette[i] }"></span>{{ deviceName(id) }}
        </li>
      </ul>
      <template v-if="chart">
        <div class="series-summary" aria-label="各节点指标统计">
          <div v-for="item in stats" :key="item.id" :style="{ borderLeftColor: item.color }">
            <b>{{ deviceName(item.id) }}</b>
            <template v-if="item.count">
              <strong>{{ item.mean }} {{ activeMetric[2] }}</strong>
              <small>均值 · {{ number.format(item.count) }} 个样本</small>
              <small>最小 {{ item.min }} · 最大 {{ item.max }}</small>
            </template>
            <small v-else>暂无有效样本</small>
          </div>
        </div>
        <svg :viewBox="'0 0 ' + width + ' ' + height" role="img" :aria-label="activeMetric[1] + '时间趋势图'"
          @pointerdown="pointAt" @pointermove="pointAt" @pointerleave="$event.pointerType === 'mouse' && (hover = null)">
          <g v-for="level in chart.levels" :key="level.value">
            <line :x1="left" :x2="right" :y1="level.y" :y2="level.y" class="chart-grid"/>
            <text :x="left - 9" :y="level.y + 4" text-anchor="end">{{ display(Number(level.value.toFixed(3))) }}</text>
          </g>
          <g v-for="(time, index) in chart.times" :key="time">
            <line :x1="chart.x(time)" :x2="chart.x(time)" :y1="top" :y2="bottom" class="chart-grid"/>
            <text :x="chart.x(time)" :y="bottom + 25"
              :text-anchor="index === 0 ? 'start' : index === chart.times.length - 1 ? 'end' : 'middle'">{{ timeFormatter.format(time) }}</text>
          </g>
          <g v-for="series in chart.series" :key="series.id" :stroke="series.color" :fill="series.color">
            <path :d="series.ranges" fill="none" opacity=".35" stroke-width="2"/>
            <path :d="series.path" fill="none" stroke-width="2.1"/>
            <circle v-for="point in series.values.filter(p => p.move || p.t === hover)" :key="point.t"
              :cx="point.x" :cy="point.y" :r="point.t === hover ? 4 : 2"/>
          </g>
          <line v-if="hoverPoints.length" :x1="hoverPoints[0].x" :x2="hoverPoints[0].x"
            :y1="top" :y2="bottom" stroke="#687e85" stroke-dasharray="4 4"/>
        </svg>
        <div class="query-tooltip">
          <template v-if="hoverPoints.length">
            <strong>{{ timestamp(Math.max(hover, chart.start)) }}</strong>
            <span v-for="point in hoverPoints" :key="point.device" :style="{ color: point.color }">
              {{ deviceName(point.device) }} · 均值 {{ display(point.average) }} · 最小 {{ display(point.min) }} ·
              最大 {{ display(point.max) }} · {{ point.count }} 个样本
            </span>
          </template>
          <span v-else>轻触或悬停在曲线上查看各节点的均值、范围和样本数。</span>
        </div>
      </template>
      <p v-else>所选节点在该时段没有此指标的有效值。</p>
    </section>

    <section v-if="page" class="query-panel">
      <header><h2>原始报文</h2><p>点开一行可查看全部字段、设备采样时间和接收网关。</p></header>
      <div v-if="page.rows.length" class="query-table" tabindex="0" aria-label="原始报文表格">
        <table>
          <thead><tr><th>收包时间</th><th>节点</th><th>采样时间</th>
            <th>{{ activeMetric[1] }}（{{ activeMetric[2] }}）</th><th>帧号</th><th>端口</th><th>详情</th></tr></thead>
          <tbody>
            <tr v-for="row in page.rows" :key="row.id">
              <td>{{ timestamp(row.receivedAt) }}</td><td>{{ deviceName(row.device) }}</td>
              <td>{{ timestamp(row.sampledAt) }}</td><td>{{ display(row.metrics[activeMetric[0]]) }}</td>
              <td>{{ row.frame }}</td><td>{{ row.port ?? '—' }}</td>
              <td><button type="button" @click="inspect(row)">查看</button></td>
            </tr>
          </tbody>
        </table>
      </div>
      <p v-else>该时段没有原始报文。</p>
      <div v-if="page.rows.length" class="query-pages">
        <button type="button" :disabled="busy || !cursors.length" @click="previous">上一页</button>
        <span>第 {{ cursors.length + 1 }} 页 · 本页 {{ page.rows.length }} 条</span>
        <button type="button" :disabled="busy || !page.more" @click="next">下一页</button>
      </div>
      <dialog v-if="selectedRow" ref="detail" class="query-detail modal" aria-labelledby="query-detail-title" @close="selectedRow = null">
        <header><h3 id="query-detail-title">{{ deviceName(selectedRow.device) }} · 报文详情</h3>
          <button type="button" autofocus @click="detail.close()">关闭</button></header>
        <dl>
          <dt>收包时间</dt><dd>{{ timestamp(selectedRow.receivedAt) }}</dd>
          <dt>设备采样时间</dt><dd>{{ timestamp(selectedRow.sampledAt) }}</dd>
          <dt>采样序号</dt><dd>{{ selectedRow.sequence ?? '—' }}</dd>
        </dl>
        <table><tbody>
          <tr v-for="(value, key) in selectedRow.metrics" :key="key"><th scope="row">{{ metricName(key) }}</th><td>{{ key === 'gpsTime' && value ? timestamp(value * 1000) : display(value) }} {{ metrics.find(m => m[0] === key)?.[2] }}</td></tr>
        </tbody></table>
        <h4>接收网关</h4>
        <ul v-if="selectedRow.gateways.length">
          <li v-for="gateway in selectedRow.gateways" :key="gateway.id">
            {{ props.gatewayNames[gateway.id.toLowerCase()] || gateway.id }}
            · RSSI {{ display(gateway.rssi) }} dBm · SNR {{ display(gateway.snr) }} dB
          </li>
        </ul>
        <p v-else>暂无接收网关信息。</p>
      </dialog>
    </section>
  </section>
</template>

<style scoped>
.node-query { display: grid; gap: 1rem; min-width: 0; }
.query-panel { background: white; border: 1px solid #d5e4e5; border-radius: 1rem; padding: clamp(.85rem, 2vw, 1.4rem); min-width: 0; }
.query-panel h2 { margin: 0; }
.query-panel header p { margin: .25rem 0 .9rem; color: #496676; }
.query-controls { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 13rem), 1fr)); gap: .65rem; }
.query-controls label { display: grid; gap: .25rem; min-width: 0; }
.query-panel input:not([type=checkbox]), .query-panel select { width: 100%; min-width: 0; }
.query-panel .query-submit { margin-top: .9rem; }
.query-picker { border-top: 1px solid var(--edge); padding-top: 10px; margin-top: 14px; }
.query-picker summary { color: var(--accent); font-weight: 550; }
.query-picker summary span { display: inline-block; font-weight: 400; background: #e7f6ef; padding: 4px 9px; border-radius: 7px; margin: 2px 4px; font-size: .86rem; overflow-wrap: anywhere; }
.query-picker[open] summary { margin-bottom: 10px; }
.query-nodes label { padding: 7px; border-radius: 6px; background: #f4f8f8; cursor: pointer; }
.query-nodes label:has(:checked) { background: #dff6ec; }
.query-nodes small { display: block; }
.query-presets, .query-pages, .query-legend { display: flex; align-items: center; flex-wrap: wrap; gap: .5rem; margin: .65rem 0; }
.query-panel fieldset { border: 1px solid #d5e4e5; border-radius: .65rem; min-width: 0; }
.query-panel input[type=search] { max-width: 23rem; }
.query-nodes { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 15rem), 1fr)); gap: .3rem; max-height: 9rem; overflow: auto; margin-top: .45rem; }
.query-nodes label { display: flex; gap: .4rem; align-items: baseline; overflow-wrap: anywhere; }
.query-nodes small { color: #496676; }
.series-summary {display:flex;overflow:auto;gap:9px;padding-bottom:10px;scroll-snap-type:x proximity}
.series-summary div {flex:0 0 auto;display:grid;grid-template-columns:auto 1fr;gap:4px 10px;border-left:3px solid;background:#f5f8fa;border-radius:5px;padding:9px 14px;align-items:center;scroll-snap-align:start}
.series-summary b,.series-summary small:last-child {grid-column:1/-1}
.series-summary b {font-size:.88rem;font-weight:550;overflow-wrap:anywhere;max-width:280px}
.series-summary strong {font-size:1.02rem}
.query-legend { list-style: none; padding: 0; gap: .5rem 1.1rem; }
.query-legend li { display: flex; align-items: center; gap: .35rem; }
.query-legend li span { width: 1.25rem; height: .23rem; border-radius: .15rem; }
.query-panel svg { display: block; width: 100%; touch-action:pan-y; cursor:crosshair; border-radius: .75rem; }
.query-panel svg text { fill: #385263; font-size: 12px; }
.chart-grid { stroke: #d2e3e1; }
.query-tooltip { min-height: 2rem; display: flex; flex-wrap: wrap; gap: .25rem 1rem; margin-top: .5rem; font-size: .9rem; }
.query-table { overflow: auto; max-height: 34rem; }
.query-table table { min-width: 43rem; width: 100%; }
.query-table thead { position: sticky; top: 0; background: #f0f7f6; }
.query-pages { justify-content: flex-end; }
.query-detail { width:min(37rem,94vw) }
.query-detail header, .query-detail dl { display: grid; grid-template-columns: 1fr auto; align-items: center; gap: .3rem; }
.query-detail dd { margin: 0; }
.query-detail li { overflow-wrap: anywhere; }
.query-table button { color:var(--accent); }
.query-table th:last-child, .query-table td:last-child { position: sticky; right:0; background:white; }
.query-table thead { z-index:1; }
.query-detail th,.query-detail td { white-space:normal; overflow-wrap:anywhere; padding:9px; }
.query-detail dl { margin-block:14px; font-size:.9rem }
.query-presets button { flex:1; white-space:nowrap; max-width:108px; padding-inline:6px; }
@container shell (max-width:600px) {
  .query-controls { grid-template-columns:repeat(2,minmax(0,1fr)) }
  .query-controls label:nth-child(-n+2) { grid-column:span 2 }
  .query-submit { width:100% }
  .query-presets button { font-size:.78rem }
  .query-pages { justify-content:center; font-size:.81rem }
  .query-pages button { padding-inline:6px }
}
</style>
