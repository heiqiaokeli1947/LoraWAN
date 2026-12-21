<script setup>
import { computed, defineAsyncComponent, ref, watch } from 'vue'
import {
  RadioTower, Cpu, BellRing, Database, ArrowUpRight, BarChart3, MapPin, ChevronLeft,
  ChevronRight, Search, Signal, Activity, ArrowDownUp, ChevronDown, CircleDot
} from 'lucide-vue-next'
import { shortName, timeOfDay } from './requests'
import TrafficChart from './TrafficChart.vue'

const SensorDetail = defineAsyncComponent(() => import('./SensorDetail.vue'))
const props = defineProps({
  fleet: Object, operations: Object, summary: Object, refreshKey: Number,
  limits: Object, nodeWarning: {type:Number, default:300}, nodeCritical: {type:Number, default:900}
})
const emit = defineEmits(['navigate'])
const selected = ref(null)
const search = ref('')
const filter = ref('all')
const order = ref('status')
const page = ref(1)
const pageSize = 12
const statuses = { all: '全部', recent: '近期上报', delayed: '上报延迟', stale: '上报中断', waiting: '等待上报', MAINTENANCE: '维护中', DISABLED: '监控停用' }
const fmt = new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', month: '2-digit', day: '2-digit' })
const now = computed(() => Date.parse(props.fleet.time))
function state(node) {
  const limit = props.limits?.[node.device.id]
  if (limit && limit.mode !== 'ACTIVE') return limit.mode
  if (!node.lastSeen) return 'waiting'
  const age = (now.value - Date.parse(node.lastSeen)) / 1000
  return age >= (limit?.critical ?? props.nodeCritical) ? 'stale' : age >= (limit?.warning ?? props.nodeWarning) ? 'delayed' : 'recent'
}
const counts = computed(() => {
  const result = { all: props.fleet.sensors.length, recent: 0, delayed: 0, stale: 0, waiting: 0, MAINTENANCE: 0, DISABLED: 0 }
  for (const node of props.fleet.sensors) result[state(node)]++
  return result
})
const filtered = computed(() => {
  const term = search.value.trim().toLowerCase()
  const rows = props.fleet.sensors.filter(node =>
    (filter.value === 'all' || filter.value === state(node)) &&
    [node.device.name, node.device.id, node.device.port].some(v => v?.toLowerCase().includes(term)))
  if (order.value === 'name') return rows
  if (order.value === 'status') {
    const rank = { recent: 0, delayed: 1, stale: 2, waiting: 3, MAINTENANCE: 4, DISABLED: 5 }
    return rows.sort((a, b) => rank[state(a)] - rank[state(b)])
  }
  return rows.sort((a, b) => (Date.parse(b.lastSeen) || 0) - (Date.parse(a.lastSeen) || 0))
})
const pages = computed(() => Math.max(1, Math.ceil(filtered.value.length / pageSize)))
const visible = computed(() => filtered.value.slice((page.value - 1) * pageSize, page.value * pageSize))
watch([filter, search, order], () => { page.value = 1 })
watch(pages, n => { page.value = Math.min(page.value, n) })
const hosts = computed(() => props.operations?.gateways || [])
const gatewaysOnline = computed(() => hosts.value.filter(g => g.online).length)
const count = value => value?.toLocaleString('zh-CN') ?? '—'
const value = (val, digits = 1) => Number.isFinite(val) ? val.toFixed(digits) : '—'
const lastTime = timestamp => timestamp ? fmt.format(new Date(timestamp)) + ' ' + timeOfDay(timestamp) : '—'
const fields = [
  ['temperature', '板载温度', '°C', 1], ['humidity', '板载湿度', '%', 1],
  ['externalTemperature', '外接温度', '°C', 2], ['externalHumidity', '外接湿度', '%', 2],
  ['battery', '电池', 'V', 2]
]
function drill(view, id) {
  selected.value = null
  emit('navigate', view, id)
}
</script>

<template>
  <div class="overview">
    <section class="kpis" aria-label="网络概况">
      <button class="kpi primary-kpi" @click="filter = 'recent'; search = ''; $refs.directory.scrollIntoView()">
        <span><Cpu/>近期上报节点</span>
        <strong>{{ counts.recent }} <small>/ {{ counts.all }}</small></strong>
        <small>按各节点上报周期判断</small>
      </button>
      <button class="kpi" @click="emit('navigate','operations')">
        <span><RadioTower/>在线网关</span>
        <strong>{{ operations ? gatewaysOnline : '—' }} <small v-if="operations">/ {{ hosts.length }}</small></strong>
        <small>{{ operations ? '采集超时或待采集 ' + (hosts.length - gatewaysOnline) + ' 台' : '等待网关状态' }}</small>
      </button>
      <button class="kpi" @click="emit('navigate','nodeData')">
        <span><Database/>24 小时上报</span>
        <strong>{{ count(operations?.storage?.day) }} <small>条</small></strong>
        <small>近 1 小时 {{ count(operations?.storage?.hour) }} 条</small>
      </button>
      <button class="kpi" @click="emit('navigate','alerts')">
        <span><BellRing/>当前告警</span>
        <strong>{{ summary ? count(summary.critical + summary.warning) : '—' }} <small>条</small></strong>
        <small><b :class="{ danger: summary?.critical }">严重 {{ count(summary?.critical) }}</b> · 警告 {{ count(summary?.warning) }}</small>
      </button>
    </section>
    <div class="overview-grid">
      <TrafficChart :refresh-key="refreshKey"/>
      <section class="panel gateway-summary">
        <header class="panel-title"><h2>网关状态</h2>
          <button class="text-action" @click="emit('navigate','operations')">查看运维<ArrowUpRight/></button>
        </header>
        <div class="gateway-list">
          <button v-for="host in hosts" :key="host.id" class="gateway-item" @click="emit('navigate','operations')">
            <span class="glyph" :class="{ muted: !host.online }"><RadioTower/></span>
            <span class="host-name"><strong>{{ host.name }}</strong><small>{{ host.host?.network?.addresses?.[0] || host.id.toUpperCase() }}</small></span>
            <span class="radio-value" v-if="host.online && host.host?.network?.wifi?.rssi != null"><Signal/>{{ host.host.network.wifi.rssi }} dBm</span>
            <span class="pill" :class="host.online ? 'recent' : 'stale'">{{ host.online ? '在线' : host.host ? '超时' : '待采集' }}</span>
          </button>
          <p v-if="!hosts.length" class="empty">暂无网关状态</p>
        </div>
      </section>
    </div>
    <section ref="directory" class="panel fleet" aria-label="设备总览">
      <header class="panel-title">
        <h2>节点列表 <small>{{ filtered.length }}</small></h2>
        <div class="table-tools">
          <label class="search-box"><Search/><input v-model="search" type="search" placeholder="名称、DevEUI 或备注" aria-label="搜索设备"></label>
          <label class="select-box"><CircleDot/><select v-model="filter" aria-label="上报状态">
            <option v-for="(label, key) in statuses" :key="key" :value="key">{{ key === 'all' ? '全部状态' : label }} ({{ counts[key] }})</option>
          </select><ChevronDown/></label>
          <label class="select-box"><ArrowDownUp/><select v-model="order" aria-label="节点排序">
            <option value="status">活跃优先</option><option value="latest">最近上报</option><option value="name">设备名称</option>
          </select><ChevronDown/></label>
        </div>
      </header>
      <div v-if="visible.length" class="table-wrap">
        <table class="node-table">
          <thead><tr><th>节点名称 / DevEUI</th><th>状态</th>
            <th v-for="[key, label, unit] in fields" :key="key">{{ label }} <small>{{ unit }}</small></th>
            <th>最近上报</th><th>操作</th>
          </tr></thead>
          <tbody><tr v-for="node in visible" :key="node.device.id">
            <td class="node-id"><button @click="selected = node.device">
              <span class="glyph"><Cpu/></span>
              <span>{{ shortName(node.device) }}<small>{{ node.device.id.toUpperCase() }}</small></span>
            </button></td>
            <td class="state-cell"><span class="pill" :class="state(node)">{{ statuses[state(node)] }}</span></td>
            <td v-for="[key, label, unit, digits] in fields" :key="key" class="value-cell" :title="'采样时间 ' + lastTime(node.sampledAt)">
              <small>{{ label }} <span>{{ unit }}</span></small>{{ value(node.metrics?.[key], digits) }}
            </td>
            <td class="last-seen">{{ lastTime(node.lastSeen) }}</td>
            <td class="row-actions"><div>
              <button @click="selected = node.device" title="查看详情" aria-label="查看详情"><Activity/></button>
              <button @click="drill('nodeData', node.device.id)" title="查询历史" aria-label="查询历史"><BarChart3/></button>
              <button @click="drill('map', node.device.id)" title="查看轨迹" aria-label="查看轨迹"><MapPin/></button>
            </div></td>
          </tr></tbody>
        </table>
      </div>
      <p v-else class="empty">没有符合条件的节点。<button class="text-action" @click="filter = 'all'; search = ''">清空筛选</button></p>
      <div v-if="pages > 1" class="fleet-pages">
        <button :disabled="page === 1" @click="page--; $refs.directory.scrollIntoView()"><ChevronLeft/>上一页</button>
        <span>{{ page }} / {{ pages }}</span>
        <button :disabled="page >= pages" @click="page++; $refs.directory.scrollIntoView()">下一页<ChevronRight/></button>
      </div>
    </section>
    <SensorDetail v-if="selected" :device="selected" :gateway-names="fleet.gateways"
      @close="selected = null" @map="drill('map', $event)" @history="drill('nodeData', $event)"/>
  </div>
</template>
