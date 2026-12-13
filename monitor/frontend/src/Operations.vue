<script setup>
import { onMounted, onUnmounted, ref, watch } from 'vue'
import OperationsInsights from './OperationsInsights.vue'

const props = defineProps({ alertsOnly: Boolean, refreshKey: Number })
const emit = defineEmits(['history'])
const overview = ref(null)
const failed = ref(false)
const count = new Intl.NumberFormat('zh-CN')
const clock = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', dateStyle: 'short', timeStyle: 'medium'
})
const timestamp = value => value ? clock.format(new Date(value)) : '—'
const bytes = value => {
  if (!Number.isFinite(value)) return '—'
  const units = ['B', 'KiB', 'MiB', 'GiB', 'TiB']
  let index = 0
  while (value >= 1024 && index < units.length - 1) {
    value /= 1024
    index++
  }
  return `${value.toLocaleString('zh-CN', { maximumFractionDigits: 2 })} ${units[index]}`
}
const unit = (value, suffix) => value == null ? '—' : `${value} ${suffix}`
const rate = value => value == null ? '—' : bytes(value) + '/s'
const usedMemory = host => host.memoryTotal - host.memoryAvailable

let timer
let request
let mounted = false
async function refresh() {
  if (props.alertsOnly) return
  clearTimeout(timer)
  request?.abort()
  request = new AbortController()
  const current = request
  const timeout = setTimeout(() => current.abort(), 5000)
  try {
    const response = await fetch('/api/operations', { cache: 'no-store', signal: request.signal })
    if (!response.ok) throw new Error('Operations API unavailable')
    overview.value = await response.json()
    failed.value = false
  } catch {
    if (current === request) failed.value = true
  } finally {
    clearTimeout(timeout)
    if (mounted && current === request) timer = setTimeout(refresh, 10_000)
  }
}
watch(() => props.refreshKey, refresh)
onMounted(() => { mounted = true; refresh() })
onUnmounted(() => { mounted = false; clearTimeout(timer); request?.abort() })
</script>

<template>
  <section class="ops" aria-label="运维监控">
    <OperationsInsights v-if="alertsOnly" :gateways="[]" alerts-only :refresh-key="refreshKey" @history="emit('history', $event)" />
    <template v-else>
    <p v-if="failed" class="notice" role="status">运维数据暂时无法刷新。已显示的数据来自上次成功读取。</p>
    <p v-else-if="!overview" class="notice" role="status"><span class="loading-spinner" aria-hidden="true"></span>正在读取运维数据…</p>
    <template v-if="overview">
      <OperationsInsights :gateways="overview.gateways" :refresh-key="refreshKey" />
      <article class="node ops-panel">
        <header class="ops-head">
          <h2>数据存储</h2>
          <span v-if="overview.storage">采样于 {{ timestamp(overview.storage.time) }}（北京时间）</span>
        </header>
        <template v-if="overview.storage">
          <dl class="ops-stats">
            <div><dt>历史总记录</dt><dd>{{ count.format(overview.storage.total) }} 条</dd></div>
            <div><dt>最近 24 小时</dt><dd>{{ count.format(overview.storage.day) }} 条</dd></div>
            <div><dt>最近 1 小时</dt><dd>{{ count.format(overview.storage.hour) }} 条</dd></div>
            <div><dt>监控数据库</dt><dd>{{ bytes(overview.storage.databaseBytes) }}</dd></div>
            <div><dt>传感器表（含索引）</dt><dd>{{ bytes(overview.storage.readingsBytes) }}</dd></div>
            <div><dt>数据库磁盘已用 / 总量</dt><dd>{{ bytes(overview.storage.diskUsed) }} / {{ bytes(overview.storage.diskTotal) }}</dd></div>
            <div><dt>数据库磁盘可用</dt><dd>{{ bytes(overview.storage.diskFree) }}</dd></div>
          </dl>
        </template>
        <p v-else>等待数据库统计。</p>
      </article>
      <h2 class="ops-title">网关状态</h2>
      <div class="ops-gateways">
        <article v-for="gateway in overview.gateways" :key="gateway.id" class="node ops-panel">
          <header class="ops-head">
            <div><h3>{{ gateway.name }}</h3><small>{{ gateway.id.toUpperCase() }}</small></div>
            <span class="status" :class="{ present: !failed && gateway.online }">
              {{ failed ? '状态未知' : gateway.online ? '在线' : gateway.host ? '采集超时' : '等待采集' }}
            </span>
          </header>
          <template v-if="gateway.host">
            <p class="ops-time">主机采样 {{ timestamp(gateway.host.time) }}</p>
            <dl class="ops-stats">
              <div><dt>CPU 使用率</dt><dd>{{ unit(gateway.host.cpu, '%') }}</dd></div>
              <div><dt>内存已用 / 总量</dt><dd>{{ bytes(usedMemory(gateway.host)) }} / {{ bytes(gateway.host.memoryTotal) }}</dd></div>
              <div><dt>根分区已用 / 总量</dt><dd>{{ bytes(gateway.host.diskUsed) }} / {{ bytes(gateway.host.diskTotal) }}</dd></div>
              <div><dt>根分区可用</dt><dd>{{ bytes(gateway.host.diskFree) }}</dd></div>
              <div><dt>接收 / 发送速率</dt><dd>{{ rate(gateway.host.network?.rxBytesPerSecond) }} / {{ rate(gateway.host.network?.txBytesPerSecond) }}</dd></div>
              <div><dt>接口 / IPv4</dt><dd>{{ gateway.host.network?.interface || '—' }} · {{ gateway.host.network?.addresses?.join('、') || '—' }}</dd></div>
              <div><dt>默认路由</dt><dd>{{ gateway.host.network?.router || '—' }}</dd></div>
              <template v-if="gateway.host.network?.wifi">
                <div><dt>Wi-Fi 接入点</dt><dd>{{ gateway.host.network.wifi.ssid || '—' }}</dd><small>{{ gateway.host.network.wifi.bssid }}</small></div>
                <div><dt>Wi-Fi 信号 / 频率</dt><dd>{{ unit(gateway.host.network.wifi.rssi, 'dBm') }} · {{ unit(gateway.host.network.wifi.mhz, 'MHz') }}</dd></div>
                <div><dt>Wi-Fi 链路速率</dt><dd>{{ unit(gateway.host.network.wifi.linkMbps, 'Mb/s') }}</dd></div>
              </template>
            </dl>
          </template>
          <div class="ops-radio">
            <strong>最近 LoRa 上行</strong>
            <template v-if="gateway.radio">
              <p>RSSI {{ unit(gateway.radio.rssi, 'dBm') }} · SNR {{ unit(gateway.radio.snr, 'dB') }}</p>
              <small>{{ timestamp(gateway.radio.time) }} · {{ gateway.radio.device.toUpperCase() }}</small>
            </template>
            <p v-else>等待传感器上行。</p>
          </div>
        </article>
      </div>
    </template>
    <details class="panel flow-panel">
      <summary>系统数据流</summary>
      <ol><li>节点采样</li><li>网关接收</li><li>ChirpStack 合并上行</li><li>MQTT 转发</li><li>监控服务解码</li><li>PostgreSQL 入库</li></ol>
      <p>网关健康指标由采集器直接上报 MQTT。远程配置经 ChirpStack 排队，在节点上行后的接收窗口下发。</p>
    </details>
    </template>
  </section>
</template>

<style scoped>
.ops { display: grid; gap: 18px; }
.ops-panel { min-width: 0; padding: clamp(14px, 2vw, 24px); }
.ops-head { display: flex; justify-content: space-between; align-items: center; gap: 10px; flex-wrap: wrap; }
.ops-head h2, .ops-head h3, .ops-title { margin: 0; }
.ops-head small, .ops-head > span:not(.status), .ops-time, .ops-radio small { opacity: .75; }
.ops-time { margin: 8px 0; font-size: .85rem; }
.ops-stats { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 145px), 1fr)); gap: 8px; margin: 14px 0 0; }
.ops-stats div, .ops-radio { padding: 10px 12px; border: 1px solid #d9e8e5; border-radius: 9px; background: #f3f8f7; overflow-wrap: anywhere; }
.ops-stats dt { color: #425b68; font-size: .83rem; }
.ops-stats dd { margin: 5px 0 0; font-weight: 700; font-variant-numeric: tabular-nums; }
.ops-gateways { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 340px), 1fr)); gap: 14px; }
.ops-radio { margin-top: 14px; }
.ops-radio p { margin: 5px 0; }
:global(.layout-phone) .ops-gateways { grid-template-columns: 1fr; }
</style>
