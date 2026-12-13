<script setup>
import { computed, onMounted, onUnmounted, ref, shallowRef } from 'vue'
import { X, MapPinned, ChartNoAxesCombined } from 'lucide-vue-next'
import LightDaily from './LightDaily.vue'
import { fetchJson } from './requests'

const props = defineProps({ device: Object, gatewayNames: Object })
const emit = defineEmits(['close', 'map', 'history'])
const panel = ref(null)
const active = shallowRef(null)
const failed = ref(false)
const gatewayName = gateway => props.gatewayNames?.[gateway.id.toLowerCase()] || gateway.id || '网关'
const controller = new AbortController()
let timer
async function load() {
  try {
    const data = await fetchJson('/api/dashboard?deviceId=' + props.device.id, controller.signal)
    active.value = data.sensors.find(s => s.device.id === props.device.id)
    failed.value = !active.value
  } catch {
    failed.value = true
  } finally {
    if (!controller.signal.aborted) timer = setTimeout(load, 10000)
  }
}
onMounted(() => { panel.value.showModal(); load() })
onUnmounted(() => { clearTimeout(timer); controller.abort() })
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
</script>
<template>
  <dialog class="detail-drawer" ref="panel" aria-label="设备详情" @cancel.prevent="emit('close')"
    @click.self="emit('close')">
    <div class="drawer-content">
      <header class="drawer-head">
        <div><h2>{{ device.name }}</h2><small>{{ device.id.toUpperCase() }} · {{ device.port || '未填写备注' }}</small></div>
        <button class="icon-button" aria-label="关闭详情" @click="emit('close')"><X /></button>
      </header>
      <p v-if="failed" class="notice" role="alert">无法读取设备详情，正在重试。</p>
      <p v-else-if="!active" class="empty" role="status"><span class="loading-spinner"></span>正在获取读数…</p>
      <template v-if="active">
        <article class="node sensor-detail">
          <header class="section-head"><h3>传感器读数</h3><small>{{ {factory:'原厂报文', custom:'定制报文'}[active.firmware] || '等待上报' }}</small></header>
        <div class="metrics">
          <div v-for="[key, label, unit, precision] in deviceMetrics(active)" :key="key" class="metric">
            <span>{{ label }}</span><strong>{{ display(active.latestMetrics?.[key]?.value, precision) }} <small>{{ unit }}</small></strong>
            <span v-if="key === 'lightLux'">{{ lightState(active.latestMetrics.lightStatus.value) }}</span>
            <span v-if="active.firmware === 'custom' && active.latestMetrics?.[key]" class="metric-time">{{ date(active.latestMetrics[key].time) }}</span>
          </div>
        </div>
        <div class="gps-summary">
          <div>
            <strong>GPS 定位</strong>
            <p v-if="active.lastPosition">
              纬度 {{ display(active.lastPosition.metrics.latitude, 5) }}° ·
              经度 {{ display(active.lastPosition.metrics.longitude, 5) }}° ·
              海拔 {{ display(active.lastPosition.metrics.altitude, 1) }} m
            </p>
            <p v-if="active.lastPosition">
              {{ active.lastPosition.metrics.gpsTime
                ? '定位时间 ' + date(active.lastPosition.metrics.gpsTime * 1000)
                : '定位报文接收时间 ' + date(active.lastPosition.time) }}（北京时间）
              <template v-if="Number.isFinite(active.lastPosition.metrics.gpsCourse)">
                · 航迹角 {{ display(active.lastPosition.metrics.gpsCourse, 1) }}°
              </template>
              <template v-if="Number.isFinite(active.lastPosition.metrics.gpsSpeed)">
                · 地速 {{ display(active.lastPosition.metrics.gpsSpeed, 1) }} km/h
              </template>
            </p>
            <p v-else>暂无有效定位上报</p>
          </div>
          <button type="button" @click="emit('map', active.device.id)"><MapPinned />查看轨迹</button>
          <button type="button" @click="emit('history', active.device.id)"><ChartNoAxesCombined />查询历史</button>
        </div>
        <footer><span>最近采样 {{ date(active.readings[0]?.time) }}<template v-if="active.readings.length">（北京时间）</template></span>
          <span v-if="active.latestMetrics?.deviceType">
            类型 {{ active.latestMetrics.deviceType.value }} ·
            累计 {{ active.latestMetrics.runtimeSeconds?.value?.toLocaleString('zh-CN') ?? '—' }} 秒 ·
            上电 {{ active.latestMetrics.powerOnCount?.value ?? '—' }} 次
          </span>
          <span v-if="externalInvalid(active)" class="status">外接传感器无效</span>
          <span v-for="gateway in active.readings[0]?.gateways" :key="gateway.id">{{ gatewayName(gateway) }}<template v-if="gateway.rssi != null"> · {{ gateway.rssi }} dBm</template></span>
        </footer>
        </article>
    <LightDaily v-if="showLightHistory" :key="active.device.id"
      :device-id="active.device.id" :raw-lux="active.latestMetrics.lightLux?.value" />
    <section class="history">
      <header class="section-head"><div><h2>最近上报</h2><p>北京时间 · 最近 48 条</p></div>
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
      </template>
    </div>
  </dialog>
</template>
