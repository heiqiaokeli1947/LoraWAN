<script setup>
import { computed, nextTick, onMounted, onUnmounted, ref, shallowRef, watch } from 'vue'
import { Map as MapIcon, Satellite, Route, Waypoints, LocateFixed, Maximize2, Minimize2, SlidersHorizontal } from 'lucide-vue-next'
import { fetchJson } from './requests'
import L from 'leaflet'
import 'leaflet/dist/leaflet.css'
import { createAmap, trackCoordinate } from './amap'
import { medianTrack } from './trackSmoothing'
import { gatewayMarker } from './gatewayMarker'

const props = defineProps({
  refreshKey: Number,
  sensors: { type: Array, required: true },
  gatewayNames: { type: Object, default: () => ({}) },
  initialDeviceId: { type: String, default: '' }
})
const palette = ['#08795c', '#a74515', '#7543a8', '#9f245b', '#725100', '#00758a',
  '#4161cc', '#bf4567', '#196940', '#734134', '#5933c7', '#978600']
const nodes = computed(() => props.sensors.map(({ device }, index) => ({
  ...device, color: palette[index] ?? 'hsl(' + Math.round(index * 137.5 % 360) + ' 72% 36%)'
})))
const emit = defineEmits(['history'])
const expanded = ref(false)
const showFilters = ref(false)
const showGateways = ref(true)
const latestFix = computed(() => props.sensors
  .filter(sensor => selectedIds.value.includes(sensor.device.id) && sensor.lastPosition?.time)
  .reduce((latest, sensor) => Math.max(latest, Date.parse(sensor.lastPosition.time)), 0))
function showLatestFix() {
  const end = Math.ceil(latestFix.value / minute) * minute + minute
  baseStart.value = editorTime(end - 60 * minute)
  baseEnd.value = editorTime(end)
  low.value = 0
  high.value = 1000
}
function closeExpanded(event) {
  if (event.key === 'Escape') expanded.value = false
}
function initialSelection() {
  if (props.initialDeviceId) return nodes.value.filter(n => n.id === props.initialDeviceId).map(n => n.id)
  const latest = [...props.sensors].filter(s => s.lastPosition?.time)
    .sort((a, b) => Date.parse(b.lastPosition.time) - Date.parse(a.lastPosition.time))[0]
  const id = latest?.device.id || nodes.value[0]?.id
  return id ? [id] : []
}
const selectedIds = ref(initialSelection())
const nodeSearch = ref('')
const matchingNodes = computed(() => {
  const term = nodeSearch.value.trim().toLowerCase()
  return nodes.value.filter(node => [node.name, node.id, node.port]
    .some(value => value?.toLowerCase().includes(term)))
})
const selectedNodes = computed(() => nodes.value.filter(node => selectedIds.value.includes(node.id)))
const histories = shallowRef([])
const rows = computed(() => histories.value.flatMap(({ node, readings }) =>
  readings.map(row => ({ ...row, node, epoch: Date.parse(row.time) }))
).sort((a, b) => b.epoch - a.epoch))
const mapElement = ref()
const basemap = ref('street')
const trackMode = ref('smooth')
const basemapUnavailable = ref(false)
const mapReady = ref(false)
const mapNotice = ref('')
const gatewayLocations = ref([])
const gateways = computed(() => gatewayLocations.value.map(gateway => ({
  ...gateway, name: props.gatewayNames[gateway.id] || gateway.name
})))
const gatewayNamesKey = computed(() => JSON.stringify(gateways.value.map(gateway => gateway.name)))
const page = ref(0)
const error = ref('')
const loading = ref(false)
const truncated = computed(() => histories.value.some(history => history.truncated))
const baseStart = ref('')
const baseEnd = ref('')
const low = ref(0)
const high = ref(1000)
const minute = 60_000
const pageSize = 25
const format = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', month: '2-digit', day: '2-digit', hour: '2-digit',
  minute: '2-digit', second: '2-digit', hour12: false
})
const displayTime = value => format.format(new Date(value))
const editorTime = time => new Date(time + 8 * 60 * minute).toISOString().slice(0, 16)
const domainStart = computed(() => Date.parse(baseStart.value + ':00+08:00'))
const domainEnd = computed(() => Date.parse(baseEnd.value + ':00+08:00'))
const interval = computed(() => {
  const duration = domainEnd.value - domainStart.value
  if (!(duration > 0 && duration <= 7 * 24 * 60 * minute)) return null
  return [low.value, high.value].map(value => domainStart.value + duration * value / 1000)
})
const hasPosition = value => Number.isFinite(value?.latitude) && Number.isFinite(value?.longitude)
  && Math.abs(value.latitude) <= 90 && Math.abs(value.longitude) <= 180
  && (value.latitude !== 0 || value.longitude !== 0)
const tracks = computed(() => histories.value.map(({ node, readings }) => ({
  node,
  points: readings.filter(row => hasPosition(row.metrics)).reverse()
})))
const fixCount = computed(() => tracks.value.reduce((total, track) => total + track.points.length, 0))
const currentRows = computed(() => rows.value.slice(page.value * pageSize, (page.value + 1) * pageSize))
const fields = [
  ['temperature', '板载温度 °C'], ['humidity', '板载湿度 %'], ['pressure', '气压 hPa'],
  ['battery', '电池 V'], ['gasResistance', '气体电阻 kΩ'],
  ['accelerationX', 'X 加速度 g'], ['accelerationY', 'Y 加速度 g'], ['accelerationZ', 'Z 加速度 g'],
  ['altitude', '海拔 m'], ['gpsCourse', '航迹角 °'], ['gpsSpeed', '地速 km/h'], ['gpsTime', '定位时间']
]
const externalFields = [['externalTemperature', '外接温度 °C'], ['externalHumidity', '外接湿度 %']]
const displayFields = computed(() => rows.value.some(row =>
  'externalTemperature' in row.metrics || 'externalHumidity' in row.metrics)
  ? [...fields.slice(0, 2), ...externalFields, ...fields.slice(2)] : fields)
let map, amap, features, tiles, timer, request, observer
let gcj02FactoryDevices = new Set()
const mapLifecycle = new AbortController()
let revision = 0

function preset(minutes) {
  const end = Math.ceil(Date.now() / minute) * minute
  baseStart.value = editorTime(end - minutes * minute)
  baseEnd.value = editorTime(end)
  low.value = 0
  high.value = 1000
}
preset(60)

function slide(event, start) {
  const value = Number(event.target.value)
  if (start) low.value = Math.min(value, high.value - 1)
  else high.value = Math.max(value, low.value + 1)
  event.target.value = start ? low.value : high.value
}

function queueLoad() {
  revision++
  request?.abort()
  clearTimeout(timer)
  loading.value = true
  timer = setTimeout(load, 240)
}

async function load() {
  const version = revision
  error.value = ''
  if (!interval.value || !selectedNodes.value.length) {
    histories.value = []
    loading.value = false
    if (!interval.value) error.value = '请选择一个有效时间范围，最长七天。'
    return
  }
  request = new AbortController()
  try {
    const [from, to] = interval.value.map(value => new Date(value).toISOString())
    const params = new URLSearchParams({ from, to })
    const nodesToLoad = selectedNodes.value
    const signal = request.signal
    const results = []
    for (let i = 0; i < nodesToLoad.length; i += 3) {
      if (signal.aborted) return
      const batch = await Promise.allSettled(nodesToLoad.slice(i, i + 3).map(async node => {
        const url = '/api/map/devices/' + encodeURIComponent(node.id) + '/history?' + params
        const { readings, truncated } = await fetchJson(url, signal, 30000)
        return { node, readings, truncated }
      }))
      results.push(...batch)
    }
    if (revision !== version) return
    histories.value = results.flatMap(result => result.status === 'fulfilled' ? [result.value] : [])
    const failed = nodesToLoad.filter((node, index) => results[index].status === 'rejected')
    if (failed.length) error.value = '无法加载以下节点的历史数据：' + failed.map(node => node.name).join('、')
    page.value = 0
  } finally {
    if (version === revision) loading.value = false
  }
}

function popup(title, detail) {
  const panel = document.createElement('div')
  panel.className = 'map-point-popover'
  const heading = document.createElement('strong')
  heading.textContent = title
  const list = document.createElement('dl')
  for (const [name, value] of detail) {
    if (value == null) continue
    const term = document.createElement('dt')
    const description = document.createElement('dd')
    term.textContent = name
    description.textContent = value
    list.append(term, description)
  }
  panel.append(heading, list)
  return panel
}

function draw(fit = true) {
  if (!features && !amap) return
  if (amap) amap.clear()
  else features.clearLayers()
  const sites = new Map()
  for (const gateway of showGateways.value ? gateways.value.filter(hasPosition) : []) {
    const key = gateway.latitude + ',' + gateway.longitude
    const site = sites.get(key) || []
    site.push(gateway)
    sites.set(key, site)
  }
  for (const site of sites.values()) {
    const gateway = site[0]
    const coordinate = L.latLng(gateway.latitude, gateway.longitude)
    const popupFor = item => popup(item.name, [
      ['纬度', item.latitude.toFixed(6) + '°'], ['经度', item.longitude.toFixed(6) + '°'],
      ['坐标系', 'WGS84'], ['Gateway EUI', item.id.toUpperCase()]
    ])
    if (amap) {
      amap.gateway(coordinate, select => gatewayMarker(site, item => select(popupFor(item))))
    } else {
      const html = gatewayMarker(site, item => L.popup()
        .setLatLng(coordinate).setContent(popupFor(item)).openOn(map))
      L.DomEvent.disableClickPropagation(html)
      const icon = L.divIcon({ className: 'gateway-overlay', html, iconSize: [26, 26], iconAnchor: [13, 13] })
      L.marker(coordinate, { icon, keyboard: false, zIndexOffset: 140 }).addTo(features)
    }
  }
  for (const { node, points } of tracks.value) {
    const first = points[0]
    const last = points.at(-1)
    let segment = []
    for (const point of points) {
      if (segment.length && Date.parse(point.time) - Date.parse(segment.at(-1).time) > 5 * minute) {
        drawSegment(node, segment, first, last)
        segment = []
      }
      segment.push(point)
    }
    drawSegment(node, segment, first, last)
  }
  if (fit) {
    if (amap) amap.fit()
    else if (features.getBounds().isValid()) map.fitBounds(features.getBounds(), { padding: [55, 26], maxZoom: 16 })
  }
}

function roundedPath(coordinates) {
  if (coordinates.length < 3) return coordinates
  const result = [coordinates[0]]
  const interpolate = (a, b, t) => L.latLng(
    a.lat + (b.lat - a.lat) * t, a.lng + (b.lng - a.lng) * t
  )
  for (let i = 1; i < coordinates.length - 1; i++) {
    const [before, corner, after] = coordinates.slice(i - 1, i + 2)
    if (Math.abs(before.lng - corner.lng) > 180 || Math.abs(after.lng - corner.lng) > 180) {
      result.push(corner)
      continue
    }
    const entry = interpolate(corner, before, .18)
    const exit = interpolate(corner, after, .18)
    for (let step = 0; step <= 6; step++) {
      const t = step / 6
      result.push(interpolate(interpolate(entry, corner, t), interpolate(corner, exit, t), t))
    }
  }
  result.push(coordinates.at(-1))
  return result
}

function drawSegment(node, points, first, last) {
  const calibrated = points.map(({ metrics, port }) => {
    const sourceIsGcj02 = port === 8 && gcj02FactoryDevices.has(node.id)
    return trackCoordinate(metrics, sourceIsGcj02, Boolean(amap))
  })
  const smooth = trackMode.value === 'smooth'
  const coordinates = (smooth ? medianTrack(calibrated) : calibrated)
    .map(({ lat, lng }) => L.latLng(lat, lng))
  if (coordinates.length > 1) {
    const path = smooth && coordinates.length < 1500 ? roundedPath(coordinates) : coordinates
    const options = { interactive: false, smoothFactor: .1, lineJoin: 'round' }
    if (amap) amap.line(path, node.color)
    else {
      L.polyline(path, { ...options, color: '#fff', weight: 6, opacity: .7 }).addTo(features)
      L.polyline(path, { ...options, color: node.color, weight: 3 }).addTo(features)
    }
  }
  const stride = Math.max(1, Math.ceil(points.length / 120))
  const projected = coordinates.map(coordinate => L.CRS.EPSG3857.latLngToPoint(coordinate, 0))
  let angle
  for (const [index, point] of points.entries()) {
    if (index % stride && point !== last) continue
    const current = projected[index]
    const next = projected[index + 1]
    if (next && !next.equals(current)) {
      let dx = next.x - current.x
      const worldWidth = L.CRS.EPSG3857.scale(0)
      if (Math.abs(dx) > worldWidth / 2) dx -= Math.sign(dx) * worldWidth
      angle = Math.atan2(dx, current.y - next.y) * 180 / Math.PI
    }
    const { latitude, longitude, temperature, humidity, gpsCourse, gpsSpeed, gpsTime } = point.metrics
    const bearing = gpsCourse ?? angle
    const direction = Number.isFinite(gpsCourse) ? '航迹角 ' + gpsCourse + '°'
      : angle === undefined ? '方向未知' : '方向根据轨迹推算'
    const endpoint = point === first && point === last ? '起点 / 终点'
      : point === first ? '起点' : point === last ? '终点' : ''
    const title = [node.name, endpoint, direction].filter(Boolean).join(' · ')
    const displayed = coordinates[index]
    const content = popup(node.name, [
      [gpsTime ? '定位时间' : '接收时间', displayTime(gpsTime ? gpsTime * 1000 : point.time)],
      ['方向', direction],
      ['原始坐标', latitude.toFixed(5) + ', ' + longitude.toFixed(5)],
      ['平滑坐标', smooth ? displayed.lat.toFixed(5) + ', ' + displayed.lng.toFixed(5) : null],
      ['地速', Number.isFinite(gpsSpeed) ? gpsSpeed + ' km/h' : null],
      ['温度', Number.isFinite(temperature) ? temperature + ' °C' : null],
      ['湿度', Number.isFinite(humidity) ? humidity + ' %RH' : null]
    ])
    const label = endpoint ? document.createElement('strong') : null
    if (label) {
      label.style.color = node.color
      label.textContent = endpoint
    }
    const className = bearing === undefined ? 'track-marker track-marker-unknown' : 'track-marker'
    const arrow = document.createElement('span')
    arrow.setAttribute('aria-hidden', 'true')
    arrow.style.color = node.color
    arrow.style.transform = 'rotate(' + (bearing ?? 0) + 'deg)'
    if (amap) {
      const icon = document.createElement('div')
      icon.className = className + ' amap-track-marker'
      icon.append(arrow)
      amap.marker(coordinates[index], icon, title, label, endpoint, content)
      continue
    }
    const icon = L.divIcon({ className, iconSize: [18, 18], iconAnchor: [9, 9], html: arrow })
    const marker = L.marker(coordinates[index], { icon, title, zIndexOffset: endpoint ? 100 : 0 })
      .bindPopup(content).addTo(features)
    if (label) {
      const left = endpoint === '起点'
      marker.bindTooltip(label, {
        permanent: true, direction: left ? 'left' : 'right', offset: [left ? -11 : 11, 0],
        className: 'track-endpoint'
      })
    }
  }
}

function setBasemap() {
  if (amap) {
    amap.basemap(basemap.value)
    return
  }
  if (!map) return
  tiles?.remove()
  basemapUnavailable.value = false
  const satellite = basemap.value === 'satellite'
  const layer = satellite ? 's2cloudless_3857' : 'osm_3857'
  const attribution = satellite
    ? '<a href="https://cloudless.eox.at/">EOxCloudless</a> by EOX IT Services GmbH (Contains modified Copernicus Sentinel data 2016)'
    : '© <a href="https://www.openstreetmap.org/copyright">OpenStreetMap contributors</a> · Rendered by <a href="https://maps.eox.at/">EOX Maps</a> and <a href="https://github.com/mapserver/basemaps">MapServer</a>'
  let loaded = false
  tiles = L.tileLayer('https://tiles.maps.eox.at/wmts/1.0.0/' + layer + '/default/g/{z}/{y}/{x}.jpg', {
    maxZoom: 19, maxNativeZoom: satellite ? 15 : 16, attribution
  })
  tiles.on('loading', () => { loaded = false })
  tiles.on('tileload', () => { loaded = true; basemapUnavailable.value = false })
  tiles.on('load', () => {
    basemapUnavailable.value = !loaded && !mapElement.value?.querySelector('.leaflet-tile-loaded')
  })
  tiles.addTo(map)
}

watch([selectedIds, interval], queueLoad)
watch(() => props.initialDeviceId, () => { selectedIds.value = initialSelection() })
watch(basemap, setBasemap)
watch(() => nodes.value.map(node => node.id).join(','), (ids, previous) => {
  const current = ids ? ids.split(',') : []
  const known = previous ? previous.split(',') : []
  selectedIds.value = known.length ? current.filter(id => selectedIds.value.includes(id)) : initialSelection()
})
watch([tracks, gatewayLocations], () => draw())
watch(gatewayNamesKey, () => draw(false))
watch([trackMode, showGateways], () => draw(false))
watch(() => props.refreshKey, queueLoad)
watch(expanded, async () => {
  await nextTick()
  map?.invalidateSize()
  amap?.resize()
})
onMounted(async () => {
  window.addEventListener('keydown', closeExpanded)
  queueLoad()
  const signal = mapLifecycle.signal
  const gatewayRequest = fetch('/api/map/gateways', { signal }).then(async response => {
    if (!response.ok) throw new Error()
    gatewayLocations.value = await response.json()
    await nextTick()
  }).catch(() => {
    if (!signal.aborted) error.value = '无法读取网关位置。'
  })
  try {
    const response = await fetch('/api/map/provider', { signal, cache: 'no-store' })
    if (!response.ok) throw new Error()
    const { amapKey, gcj02FactoryDevices: deviceIds } = await response.json()
    gcj02FactoryDevices = new Set(deviceIds)
    if (amapKey && !signal.aborted) amap = await createAmap(mapElement.value, amapKey, signal)
  } catch {
    if (!signal.aborted) mapNotice.value = '高德底图暂不可用，已切回备用底图。'
  }
  if (signal.aborted) {
    amap?.destroy()
    return
  }
  if (!amap) {
    map = L.map(mapElement.value, { preferCanvas: true }).setView([35, 105], 4)
    features = L.featureGroup().addTo(map)
  }
  observer = new ResizeObserver(() => {
    map?.invalidateSize()
    amap?.resize()
  })
  observer.observe(mapElement.value)
  mapReady.value = true
  setBasemap()
  draw()
  await gatewayRequest
})
onUnmounted(() => {
  window.removeEventListener('keydown', closeExpanded)
  mapLifecycle.abort()
  revision++
  clearTimeout(timer)
  request?.abort()
  observer?.disconnect()
  map?.remove()
  amap?.destroy()
  map = null
  features = null
})
</script>

<template>
  <section class="history map-panel" :class="{ 'filters-visible': showFilters }">
    <header class="section-head"><div><h2>空间分布</h2><p>北京时间</p></div>
      <button class="filter-switch" :aria-expanded="showFilters" @click="showFilters = !showFilters"><SlidersHorizontal/>{{ showFilters ? '收起筛选' : '节点与时间' }}</button>
      <span class="fix-label">{{ fixCount }} 个定位点 · {{ rows.length }} 条上报</span>
    </header>
    <div class="map-layout">
    <aside class="map-filters" aria-label="地图筛选">
    <fieldset class="track-nodes">
      <legend>轨迹节点 · 已选 {{ selectedIds.length }}/{{ nodes.length }}</legend>
      <button v-if="selectedIds.length" class="text-action clear-nodes" @click="selectedIds = []">清空</button>
      <input v-model="nodeSearch" class="track-search" type="search"
        placeholder="搜索名称、DevEUI 或端口" aria-label="搜索轨迹节点">
      <div v-if="matchingNodes.length" class="track-node-list" tabindex="0" aria-label="轨迹节点列表">
      <label v-for="node in matchingNodes" :key="node.id">
        <input v-model="selectedIds" type="checkbox" :value="node.id">
        <span class="track-color" :style="{ backgroundColor: node.color }" aria-hidden="true"></span>
        <span :title="node.name + ' · ' + node.id.toUpperCase()">{{ node.name }}<template v-if="node.port"> · {{ node.port }}</template></span>
      </label>
      </div>
      <p v-else class="empty">没有匹配的节点。</p>
    </fieldset>
    <div class="map-controls">
      <div class="map-dates">
        <label>窗口起始<input v-model="baseStart" type="datetime-local"></label>
        <label>窗口结束<input v-model="baseEnd" type="datetime-local"></label>
        <div class="map-presets">
          <button type="button" @click="preset(60)">最近 1 小时</button>
          <button type="button" @click="preset(1440)">最近 24 小时</button>
          <button type="button" :disabled="loading" @click="queueLoad">刷新</button>
        </div>
      </div>
      <div class="range-slider">
        <div class="range-track"><span :style="{ left: low / 10 + '%', right: (1000 - high) / 10 + '%' }"></span></div>
        <input :value="low" type="range" min="0" max="1000" aria-label="轨迹起点"
          :aria-valuetext="interval ? displayTime(interval[0]) : undefined" @input="slide($event, true)">
        <input :value="high" type="range" min="0" max="1000" aria-label="轨迹终点"
          :aria-valuetext="interval ? displayTime(interval[1]) : undefined" @input="slide($event, false)">
      </div>
      <div v-if="interval" class="range-labels"><span>{{ displayTime(interval[0]) }}</span><span>{{ displayTime(interval[1]) }}</span></div>
    </div>
    <label class="gateway-toggle"><input type="checkbox" v-model="showGateways"> 显示网关</label>
    <div class="map-summary" aria-label="网关位置状态">
      <span v-for="gateway in gateways" :key="gateway.id" class="gateway-label" :class="{ located: hasPosition(gateway) }">{{ gateway.name }} · {{ hasPosition(gateway) ? '已标记' : '未配置坐标' }}</span>
    </div>
    </aside>
    <div class="map-stage" :class="{ 'gis-expanded': expanded }">
    <div class="map-tools">
    <div class="map-basemap" role="group" aria-label="底图图层">
      <button type="button" :aria-pressed="basemap === 'street'" @click="basemap = 'street'"><MapIcon/>街道地图</button>
      <button type="button" :aria-pressed="basemap === 'satellite'" @click="basemap = 'satellite'"><Satellite/>卫星影像</button>
    </div>
    <div class="map-basemap" role="group" aria-label="轨迹显示方式">
      <button type="button" :aria-pressed="trackMode === 'smooth'" @click="trackMode = 'smooth'"><Route/>平滑轨迹</button>
      <button type="button" :aria-pressed="trackMode === 'raw'" @click="trackMode = 'raw'"><Waypoints/>原始轨迹</button>
    </div>
    <div class="map-basemap" role="group" aria-label="地图视野">
      <button type="button" @click="draw(true)" :disabled="!mapReady"><LocateFixed/>定位全图</button>
      <button type="button" :aria-pressed="expanded" @click="expanded = !expanded"><Minimize2 v-if="expanded"/><Maximize2 v-else/>{{ expanded ? '退出大图' : '展开大图' }}</button>
    </div>
    </div>
    <div v-if="!loading && !fixCount && latestFix" class="map-last">
      <span>所选时段无定位 · 最近定位 {{ displayTime(latestFix) }}</span>
      <button @click="showLatestFix">跳到最近定位</button>
    </div>
    <p v-if="basemapUnavailable || mapNotice" class="map-notice" role="status">{{ basemapUnavailable ? '底图暂时无法加载，轨迹仍可查看。' : mapNotice }}</p>
    <div class="map-viewport">
      <div ref="mapElement" class="track-map" aria-label="网关和节点位置地图"></div>
      <div v-if="loading || !mapReady" class="map-pending" role="status"><span class="loading-spinner"></span>{{ !mapReady ? '正在加载地图' : '正在读取轨迹' }}</div>
    </div>
    <div class="gis-legend" v-if="selectedNodes.length" aria-label="轨迹图例">
      <button v-for="node in selectedNodes" :key="node.id" @click="emit('history', node.id)"
        :title="'查询历史 · ' + node.name"><i :style="{ background: node.color }"></i>{{ node.name }} ↗</button>
    </div>
    </div>
    </div>
    <p v-if="error" class="empty" role="alert">{{ error }}</p>
    <template v-if="!loading">
      <p v-if="truncated" class="empty">每个节点最多展示最新 10,000 条，可缩小时间范围查看更早记录。</p>
      <p v-if="!selectedIds.length" class="empty">请选择要查看的节点。</p>
      <p v-else-if="!fixCount && (!error || rows.length)" class="empty">{{ rows.length ? '此时段的上报没有有效 GPS 坐标，仍可查看下方传感器数据。' : '所选时间段暂无节点上报。' }}</p>
      <div v-if="rows.length" class="table-wrap"><table>
        <thead><tr><th scope="col">时间</th><th scope="col">节点</th><th scope="col">GPS</th><th v-for="[key, label] in displayFields" :key="key" scope="col">{{ label }}</th></tr></thead>
        <tbody><tr v-for="row in currentRows" :key="row.node.id + row.time + row.frame">
          <td>{{ displayTime(row.time) }}</td>
          <td>{{ row.node.name }}</td>
          <td>{{ hasPosition(row.metrics) ? row.metrics.latitude.toFixed(5) + ', ' + row.metrics.longitude.toFixed(5) : '—' }}</td>
          <td v-for="[key] in displayFields" :key="key">{{ key === 'gpsTime' && row.metrics.gpsTime
            ? displayTime(row.metrics.gpsTime * 1000) : row.metrics[key] ?? '—' }}</td>
        </tr></tbody>
      </table></div>
      <div v-if="rows.length > pageSize" class="page-controls">
        <button type="button" :disabled="loading || page === 0" @click="page--">上一页</button>
        <span>{{ page + 1 }} / {{ Math.ceil(rows.length / pageSize) }}</span>
        <button type="button" :disabled="loading || (page + 1) * pageSize >= rows.length" @click="page++">下一页</button>
      </div>
    </template>
  </section>
</template>
