<script setup>
import { computed, defineAsyncComponent, onMounted, onUnmounted, ref, shallowRef, watch } from 'vue'
import {
  Sprout, LayoutDashboard, Map, ChartSpline, Cpu, Server, Bell, RefreshCw, ChevronDown,
  Monitor, Smartphone, PanelsTopLeft, PanelLeftClose, PanelLeftOpen, Radio, Check, Clock3
} from 'lucide-vue-next'
import FleetOverview from './FleetOverview.vue'
import { fetchJson, timeOfDay } from './requests'

const HistoryMap = defineAsyncComponent(() => import('./HistoryMap.vue'))
const DeviceManagement = defineAsyncComponent(() => import('./DeviceManagement.vue'))
const NodeData = defineAsyncComponent(() => import('./NodeData.vue'))
const Operations = defineAsyncComponent(() => import('./Operations.vue'))
const pages = [
  { id: 'live', title: '实时监控', short: '概览', icon: LayoutDashboard },
  { id: 'map', title: '地图轨迹', short: '地图', icon: Map },
  { id: 'nodeData', title: '节点数据', short: '数据', icon: ChartSpline },
  { id: 'devices', title: '设备管理', short: '设备', icon: Cpu },
  { id: 'operations', title: '运维监控', short: '运维', icon: Server },
  { id: 'alerts', title: '告警中心', short: '告警', icon: Bell }
]
const modes = {
  auto: { label: '自动适配', icon: PanelsTopLeft },
  phone: { label: '手机模式', icon: Smartphone },
  desktop: { label: '电脑模式', icon: Monitor }
}
function preference(key) {
  try { return localStorage.getItem(key) } catch { return null }
}
function remember(key, value) {
  try { localStorage.setItem(key, value) } catch { /* Storage is optional in private browsers. */ }
}
function viewport() {
  const width = document.documentElement.clientWidth
  // The short screen edge stays stable in landscape and when the keyboard opens.
  const shortEdge = Math.min(screen.width, screen.height)
  const touch = navigator.maxTouchPoints > 0 || matchMedia('(pointer: coarse)').matches
  return { width, phone: width <= 760 || (touch && shortEdge > 0 && shortEdge <= 540) }
}
const display = ref(viewport())
const savedMode = preference('monitor-layout')
// A desktop preference from an earlier visit must not force a wide page on a phone.
const mode = ref(savedMode === 'phone' || (savedMode === 'desktop' && !display.value.phone) ? savedMode : 'auto')
const phone = computed(() => mode.value === 'phone' || (mode.value === 'auto' && display.value.phone))
const currentMode = computed(() => phone.value ? modes.phone : modes.desktop)
const compact = ref(preference('compact-nav') === 'true')
const layoutClasses = computed(() => ({
  compact: compact.value,
  'layout-phone': phone.value,
  'phone-preview': mode.value === 'phone' && !display.value.phone,
  'layout-desktop': mode.value === 'desktop',
  'narrow-nav': phone.value || display.value.width <= 1099,
  stacked: phone.value || (mode.value === 'auto' && display.value.width <= 940)
}))
function updateDisplay() { display.value = viewport() }
const menu = ref(null)
const route = ref(location.hash)
const view = computed(() => pages.find(p => p.id === route.value.slice(1).split('/')[0]) || pages[0])
const target = computed(() => {
  const id = route.value.split('/')[1] || ''
  return /^[a-f0-9]{16}$/i.test(id) ? id.toLowerCase() : ''
})
const fleet = shallowRef(null)
const connection = ref(null)
const failed = ref(false)
const refreshing = ref(false)
const updated = ref(null)
const manualRefresh = ref(0)
const alertInfo = shallowRef(null)
const summary = computed(() => alertInfo.value?.summary)
const hostData = shallowRef(null)
const alarms = computed(() => summary.value ? summary.value.critical + summary.value.warning : null)
const day = new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', year: 'numeric', month: 'long', day: 'numeric', weekday: 'short' })
function go(id, device = '') {
  location.hash = id + (device ? '/' + device : '')
}
function updateRoute() {
  route.value = location.hash
  if (menu.value) menu.value.open = false
  window.scrollTo(0, 0)
}
function setMode(id) {
  mode.value = id
  remember('monitor-layout', id)
  menu.value.open = false
}
function toggleNav() {
  compact.value = !compact.value
  remember('compact-nav', compact.value)
}
function closeMenu(event) {
  if (menu.value && !menu.value.contains(event.target)) menu.value.open = false
}
let timer, controller
let lastOverview = 0
async function refresh(manual = false) {
  clearTimeout(timer)
  controller?.abort()
  if (document.hidden) return
  const request = new AbortController()
  controller = request
  refreshing.value = manual
  const full = ['live', 'map'].includes(view.value.id) || !fleet.value
  if (manual) manualRefresh.value++
  const live = view.value.id === 'live'
  const overviewDue = manual || (live && !hostData.value) || Date.now() - lastOverview > 25000
  const overview = overviewDue ? Promise.allSettled([
    live ? fetchJson('/api/operations', request.signal) : null,
    fetchJson('/api/operations/alerts/summary', request.signal)
  ]) : null
  try {
    const data = await fetchJson(full ? '/api/fleet' : '/api/connection', request.signal)
    if (request.signal.aborted) return
    if (full) fleet.value = data
    connection.value = data.mqttConnected
    updated.value = Date.now()
    failed.value = false
  } catch {
    if (!request.signal.aborted) failed.value = true
  } finally {
    if (overview) {
      const [hosts, alerts] = await overview
      if (!request.signal.aborted) {
        lastOverview = Date.now()
        hostData.value = hosts.value || null
        alertInfo.value = alerts.value ?? null
      }
    }
    if (!request.signal.aborted) {
      refreshing.value = false
      timer = setTimeout(refresh, view.value.id === 'live' ? 5000 : 15000)
    }
  }
}
function resume() { refresh() }
watch(view, page => {
  if (page.id === 'live') lastOverview = 0
  document.title = page.title + ' · 果园监测'
  refresh()
})
onMounted(() => {
  document.title = view.value.title + ' · 果园监测'
  window.addEventListener('hashchange', updateRoute)
  window.addEventListener('resize', updateDisplay)
  window.addEventListener('pageshow', updateDisplay)
  document.addEventListener('visibilitychange', resume)
  document.addEventListener('click', closeMenu)
  refresh()
})
onUnmounted(() => {
  window.removeEventListener('hashchange', updateRoute)
  window.removeEventListener('resize', updateDisplay)
  window.removeEventListener('pageshow', updateDisplay)
  document.removeEventListener('visibilitychange', resume)
  document.removeEventListener('click', closeMenu)
  clearTimeout(timer)
  controller?.abort()
})
</script>

<template>
  <div class="workspace" :class="layoutClasses">
    <aside class="rail">
      <a class="identity" href="#live" aria-label="果园监测首页">
        <span class="logo"><Sprout :size="26" :stroke-width="2.3"/></span>
        <span class="brand-text">果园监测<small>LoRaWAN</small></span>
      </a>
      <nav aria-label="监控视图">
        <template v-for="(item, index) in pages" :key="item.id">
          <small v-if="index === 0 || index === 3" class="nav-group">{{ index ? '管理与运维' : '监测分析' }}</small>
          <a :href="'#' + item.id" :aria-current="view.id === item.id ? 'page' : undefined"
            :title="item.title" :aria-label="item.title">
            <component :is="item.icon" />
            <span class="wide-label">{{ item.title }}</span><span class="short-label">{{ item.short }}</span>
            <b v-if="item.id === 'alerts' && alarms" class="nav-badge">{{ alarms }}</b>
          </a>
        </template>
      </nav>
      <div class="rail-bottom">
        <div class="radio-info"><Radio/><div>LoRaWAN 网络<small>CN470 · Class A</small></div></div>
        <button @click="toggleNav" :aria-label="compact ? '展开导航' : '收起导航'">
          <component :is="compact ? PanelLeftOpen : PanelLeftClose"/><span>收起导航</span>
        </button>
      </div>
    </aside>
    <main>
      <header class="workspace-head">
        <h1>{{ view.title }}</h1>
        <div class="head-actions">
          <span class="connection" role="status" :class="{ online: !failed && connection }">
            <i></i>{{ failed ? '连接中断' : connection === null ? '正在连接' : connection ? '数据源已连接' : '等待 MQTT' }}
          </span>
          <span class="updated" v-if="updated"><Clock3/>{{ day.format(updated) }} {{ timeOfDay(updated) }}</span>
          <button v-if="['live','map','operations','alerts'].includes(view.id)" class="icon-button" title="刷新当前数据"
            aria-label="刷新当前数据" :disabled="refreshing" @click="refresh(true)"><RefreshCw :class="{ spin: refreshing }"/></button>
          <details class="mode-menu" ref="menu" @keydown.esc="menu.open = false">
            <summary aria-label="显示模式" :title="currentMode.label"><component :is="currentMode.icon"/><ChevronDown :size="14"/></summary>
            <div>
              <small>当前为{{ currentMode.label }}</small>
              <button v-for="(item, id) in modes" :key="id" @click="setMode(id)" :aria-pressed="mode === id">
                <component :is="item.icon"/>{{ item.label }}<Check v-if="mode === id"/>
              </button>
            </div>
          </details>
        </div>
      </header>
      <p v-if="failed" class="notice" role="alert">无法读取服务端数据，正在重试。当前显示上次获取的数据。</p>
      <div class="page-body">
        <FleetOverview v-if="view.id === 'live' && fleet" :fleet="fleet" :operations="hostData"
          :summary="summary" :limits="alertInfo?.limits" :node-warning="alertInfo?.nodeWarning" :node-critical="alertInfo?.nodeCritical"
          :refresh-key="manualRefresh" @navigate="go" />
        <HistoryMap v-else-if="view.id === 'map' && fleet" :sensors="fleet.sensors" :refresh-key="manualRefresh"
          :gateway-names="fleet.gateways" :initial-device-id="target" @history="go('nodeData', $event)" />
        <DeviceManagement v-else-if="view.id === 'devices'" @history="go('nodeData', $event)" />
        <NodeData v-else-if="view.id === 'nodeData'" :key="target" :gateway-names="fleet?.gateways" :initial-device-id="target" />
        <Operations v-else-if="view.id === 'operations' || view.id === 'alerts'" :key="view.id"
          :alerts-only="view.id === 'alerts'" :refresh-key="manualRefresh" @history="go('nodeData', $event)" />
        <p v-else-if="!failed" class="empty" role="status"><span class="loading-spinner"></span>正在读取监测数据…</p>
      </div>
    </main>
  </div>
</template>
