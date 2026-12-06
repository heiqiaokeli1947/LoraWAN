<script setup>
import { computed, defineAsyncComponent, onMounted, onUnmounted, ref } from 'vue'

const HistoryMap = defineAsyncComponent(() => import('./HistoryMap.vue'))
const DeviceManagement = defineAsyncComponent(() => import('./DeviceManagement.vue'))
const NodeData = defineAsyncComponent(() => import('./NodeData.vue'))
const Operations = defineAsyncComponent(() => import('./Operations.vue'))
const LightDaily = defineAsyncComponent(() => import('./LightDaily.vue'))
const view = ref('live')
const dashboard = ref(null)
const connection = ref(null)
const error = ref(false)
const selected = ref('')
const mapDevice = ref('')
const mode = ref(localStorage.getItem('monitor-layout') || 'auto')
const active = computed(() => dashboard.value?.sensors.find(({ device }) => device.id === selected.value))
const metrics = [
  ['temperature', '板载温度', '°C', 1], ['humidity', '板载湿度', '%', 1],
  ['pressure', '气压', 'hPa', 1], ['battery', '电池电压', 'V', 2],
  ['gasResistance', '气体电阻', 'kΩ', 2], ['accelerationX', 'X 轴加速度', 'g', 3],
  ['accelerationY', 'Y 轴加速度', 'g', 3], ['accelerationZ', 'Z 轴加速度', 'g', 3]
]
const externalMetrics = [
  ['externalTemperature', '外接温度', '°C', 2],
  ['externalHumidity', '外接湿度', '%', 2]
]
const deviceMetrics = sensor => sensor.firmware === 'custom'
  ? [...metrics.slice(0, 2), ...externalMetrics,
      ...(sensor.latestMetrics?.lightStatus ? [['lightLux', '光照', 'lx', 1]] : []), ...metrics.slice(2)] : metrics
const externalInvalid = sensor => externalMetrics.some(([key]) => sensor.latestMetrics?.[key]?.value === null)
const showExternalHistory = computed(() => active.value?.readings.some(reading =>
  'externalTemperature' in reading.metrics || 'externalHumidity' in reading.metrics))
const showLightHistory = computed(() => active.value?.readings.some(reading => 'lightStatus' in reading.metrics))
const lightState = value => value == null ? '' : value & 4 ? '饱和' : value & 2 ? '无有效读数' : value & 1 ? '高量程' : '高精度'
const formatter = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', month: '2-digit', day: '2-digit',
  hour: '2-digit', minute: '2-digit', second: '2-digit', hour12: false
})
const date = value => value ? formatter.format(new Date(value)) : '暂无上报'
const display = (value, precision) => Number.isFinite(value) ? value.toFixed(precision) : '—'
const recent = sensor => sensor.readings[0] && Date.now() - Date.parse(sensor.readings[0].time) < 25 * 60_000
const gatewayName = gateway => dashboard.value?.gateways[gateway.id.toLowerCase()] || gateway.id || '网关'

function setMode(value) {
  mode.value = value
  localStorage.setItem('monitor-layout', value)
}

function openMap(device = '') {
  mapDevice.value = device
  if (device) selected.value = device
  view.value = 'map'
}

let running = false
let timer
let controller
async function refresh() {
  controller = new AbortController()
  const timeout = setTimeout(() => controller.abort(), 5000)
  try {
    const historyOnly = view.value === 'nodeData' && dashboard.value
    const response = await fetch(historyOnly ? '/api/connection' : '/api/dashboard',
      { cache: 'no-store', signal: controller.signal })
    if (!response.ok) throw new Error('Dashboard API unavailable')
    const data = await response.json()
    connection.value = data.mqttConnected
    if (!historyOnly) {
      dashboard.value = data
      if (!active.value) selected.value = data.sensors[0]?.device.id || ''
    }
    error.value = false
  } catch {
    error.value = true
  } finally {
    clearTimeout(timeout)
    if (running) timer = setTimeout(refresh, 3000)
  }
}
onMounted(() => { running = true; refresh() })
onUnmounted(() => { running = false; clearTimeout(timer); controller?.abort() })
</script>

<template>
  <header class="top">
    <div class="top-content">
      <h1 class="brand"><span class="brand-mark" aria-hidden="true">◉</span> LoRaWAN 监控</h1>
      <span class="broker" role="status"><i :class="{ healthy: !error && connection }"></i>
        {{ error ? '连接中断' : connection === null ? '正在连接' : connection ? '数据源已连接' : '等待 MQTT' }}
      </span>
    </div>
  </header>
  <main :class="'layout-' + mode">
    <div class="page-toolbar">
      <nav class="view-picker" aria-label="监控视图">
        <button :aria-pressed="view === 'live'" @click="view = 'live'">实时监控</button>
        <button :aria-pressed="view === 'map'" @click="openMap()">地图轨迹</button>
        <button :aria-pressed="view === 'devices'" @click="view = 'devices'">设备管理</button>
        <button :aria-pressed="view === 'nodeData'" @click="view = 'nodeData'">节点数据</button>
        <button :aria-pressed="view === 'operations'" @click="view = 'operations'">运维监控</button>
      </nav>
      <div class="layout-picker" aria-label="显示模式">
        <button v-for="[value, label] in [['auto', '自动'], ['phone', '手机'], ['desktop', '电脑']]"
          :key="value" :aria-pressed="mode === value" @click="setMode(value)">{{ label }}</button>
      </div>
    </div>
    <p v-if="error" class="notice">无法读取服务端数据，正在重试。已显示的读数来自上一次成功刷新。</p>
    <HistoryMap v-if="view === 'map' && dashboard" :sensors="dashboard.sensors"
      :gateway-names="dashboard.gateways" :initial-device-id="mapDevice" />
    <DeviceManagement v-if="view === 'devices'" />
    <NodeData v-if="view === 'nodeData'" :gateway-names="dashboard?.gateways" />
    <Operations v-if="view === 'operations'" />
    <section v-if="dashboard && view === 'live'" class="sensor-panel" aria-label="传感器实时数据">
      <label v-if="dashboard.sensors.length > 1" class="sensor-switcher">
        选择设备
        <select v-model="selected">
          <option v-for="{ device } in dashboard.sensors" :key="device.id" :value="device.id">{{ device.name }}</option>
        </select>
      </label>
      <div class="sensors">
      <article v-for="sensor in dashboard.sensors" :key="sensor.device.id" class="node"
        :class="{ 'sensor-selected': sensor.device.id === selected }">
        <header class="node-head">
          <div><h2>{{ sensor.device.name }}</h2><p>{{ sensor.device.port }} · {{ sensor.device.id.toUpperCase() }}<template
            v-if="sensor.firmware === 'factory' || sensor.firmware === 'custom'"> · {{ sensor.firmware === 'factory' ? '原厂报文' : '定制报文' }}</template></p></div>
          <span class="status" :class="{ present: recent(sensor) }">{{ recent(sensor) ? '近期上报' : sensor.readings.length ? '上报超时' : '等待上报' }}</span>
        </header>
        <div class="metrics">
          <div v-for="[key, label, unit, precision] in deviceMetrics(sensor)" :key="key" class="metric">
            <span>{{ label }}</span><strong>{{ display(sensor.latestMetrics?.[key]?.value, precision) }} <small>{{ unit }}</small></strong>
            <span v-if="key === 'lightLux'">{{ lightState(sensor.latestMetrics.lightStatus.value) }}</span>
            <span v-if="sensor.firmware === 'custom' && sensor.latestMetrics?.[key]" class="metric-time">{{ date(sensor.latestMetrics[key].time) }}</span>
          </div>
        </div>
        <div class="gps-summary">
          <div>
            <strong>GPS 定位</strong>
            <p v-if="sensor.lastPosition">
              纬度 {{ display(sensor.lastPosition.metrics.latitude, 5) }}° ·
              经度 {{ display(sensor.lastPosition.metrics.longitude, 5) }}° ·
              海拔 {{ display(sensor.lastPosition.metrics.altitude, 1) }} m
            </p>
            <p v-if="sensor.lastPosition">
              {{ sensor.lastPosition.metrics.gpsTime
                ? '定位时间 ' + date(sensor.lastPosition.metrics.gpsTime * 1000)
                : '定位报文接收时间 ' + date(sensor.lastPosition.time) }}（北京时间）
              <template v-if="Number.isFinite(sensor.lastPosition.metrics.gpsCourse)">
                · 航迹角 {{ display(sensor.lastPosition.metrics.gpsCourse, 1) }}°
              </template>
              <template v-if="Number.isFinite(sensor.lastPosition.metrics.gpsSpeed)">
                · 地速 {{ display(sensor.lastPosition.metrics.gpsSpeed, 1) }} km/h
              </template>
            </p>
            <p v-else>暂无有效定位上报</p>
          </div>
          <button type="button" @click="openMap(sensor.device.id)">查看轨迹</button>
        </div>
        <footer><span>最近上报 {{ date(sensor.readings[0]?.time) }}<template v-if="sensor.readings.length">（北京时间）</template></span>
          <span v-if="sensor.latestMetrics?.deviceType">
            类型 {{ sensor.latestMetrics.deviceType.value }} ·
            累计 {{ sensor.latestMetrics.runtimeSeconds.value.toLocaleString('zh-CN') }} 秒 ·
            上电 {{ sensor.latestMetrics.powerOnCount.value }} 次
          </span>
          <span v-if="externalInvalid(sensor)" class="status">外接传感器无效</span>
          <span v-for="gateway in sensor.readings[0]?.gateways" :key="gateway.id">{{ gatewayName(gateway) }}<template v-if="gateway.rssi != null"> · {{ gateway.rssi }} dBm</template></span>
        </footer>
      </article>
      </div>
    </section>
    <LightDaily v-if="view === 'live' && active && showLightHistory" :key="active.device.id"
      :device-id="active.device.id" :raw-lux="active.latestMetrics.lightLux?.value" />
    <section v-if="active && view === 'live'" class="history">
      <header class="section-head"><div><h2>最近上报</h2><p>北京时间 · 最近 48 条</p></div>
        <label><span class="visually-hidden">选择传感器</span><select v-model="selected"><option v-for="{ device } in dashboard.sensors" :key="device.id" :value="device.id">{{ device.name }}</option></select></label>
      </header>
      <p v-if="!active.readings.length" class="empty">收到传感器的首条数据后，记录会在这里出现。</p>
      <div v-else class="table-wrap"><table>
        <thead><tr><th scope="col">时间</th><th scope="col">板载温度 °C</th><th scope="col">板载湿度 %</th>
          <template v-if="showExternalHistory"><th scope="col">外接温度 °C</th><th scope="col">外接湿度 %</th></template>
          <th v-if="showLightHistory" scope="col">光照 lx</th>
          <th scope="col">气压 hPa</th><th scope="col">电池 V</th><th scope="col">气体电阻 kΩ</th>
          <th scope="col">X 加速度 g</th><th scope="col">Y 加速度 g</th><th scope="col">Z 加速度 g</th>
          <th scope="col">GPS 纬度</th><th scope="col">GPS 经度</th><th scope="col">海拔 m</th></tr></thead>
        <tbody><tr v-for="reading in active.readings" :key="reading.time + reading.frame">
          <td>{{ date(reading.time) }}</td><td>{{ display(reading.metrics.temperature, 1) }}</td><td>{{ display(reading.metrics.humidity, 1) }}</td>
          <template v-if="showExternalHistory"><td>{{ display(reading.metrics.externalTemperature, 2) }}</td>
            <td>{{ display(reading.metrics.externalHumidity, 2) }}</td></template>
          <td v-if="showLightHistory">{{ display(reading.metrics.lightLux, 1) }} {{ lightState(reading.metrics.lightStatus) }}</td>
          <td>{{ display(reading.metrics.pressure, 1) }}</td><td>{{ display(reading.metrics.battery, 2) }}</td>
          <td>{{ display(reading.metrics.gasResistance, 2) }}</td>
          <td>{{ display(reading.metrics.accelerationX, 3) }}</td><td>{{ display(reading.metrics.accelerationY, 3) }}</td>
          <td>{{ display(reading.metrics.accelerationZ, 3) }}</td>
          <td>{{ display(reading.metrics.latitude, 5) }}</td><td>{{ display(reading.metrics.longitude, 5) }}</td>
          <td>{{ display(reading.metrics.altitude, 1) }}</td>
        </tr></tbody>
      </table></div>
    </section>
  </main>
</template>
