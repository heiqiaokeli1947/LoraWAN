<script setup>
import { Plus, FileUp, FileDown, RefreshCw, Search, X } from 'lucide-vue-next'
import { shortName } from './requests'
import { computed, defineAsyncComponent, onMounted, onUnmounted, ref, watch } from 'vue'

const NodeRemoteConfig = defineAsyncComponent(() => import('./NodeRemoteConfig.vue'))
defineEmits(['history'])
const modal = ref(null)
const panel = ref('')
function open(kind, device) {
  error.value = notice.value = ''
  if (kind === 'edit') edit(device)
  if (kind === 'remote') remoteTarget.value = device
  panel.value = kind
  modal.value.showModal()
}
function close() {
  if (!busy.value) modal.value.close()
}
const devices = ref([])
const search = ref('')
const scope = ref('all')
const page = ref(1)
const matches = computed(() => devices.value.filter(d =>
  (scope.value !== 'remote' || remoteDevices.value.includes(d.id)) &&
  [d.id, d.name, d.port].some(v => v?.toLowerCase().includes(search.value.trim().toLowerCase()))))
const pages = computed(() => Math.max(1, Math.ceil(matches.value.length / 15)))
const visible = computed(() => matches.value.slice((page.value - 1) * 15, page.value * 15))
watch([search, scope], () => { page.value = 1 })
watch(pages, max => { page.value = Math.min(page.value, max) })
const remoteDevices = ref([])
const remoteTarget = ref(null)
const editing = ref(false)
const busy = ref('')
const error = ref('')
const notice = ref('')
const blank = () => ({ id: '', name: '', port: '' })
const form = ref(blank())
const format = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', dateStyle: 'short', timeStyle: 'medium'
})
const excel = 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet'

async function request(path = '', options) {
  const response = await fetch('/api/devices' + path, { signal: AbortSignal.timeout(30000), cache: 'no-store', ...options })
  if (!response.ok) {
    const body = await response.json().catch(() => ({}))
    throw new Error(body.message || '请求失败，请重试。')
  }
  return response
}

async function setMonitoring(device, event) {
  const mode = event.target.value
  event.target.value = device.monitoring
  await run(async () => {
    const result = await fetch('/api/operations/alerts/device/' + device.id, {
      method: 'PUT', headers: {'Content-Type':'application/json'}, body: JSON.stringify(mode),
      signal: AbortSignal.timeout(15000)
    })
    if (!result.ok) throw new Error('监控状态更新失败，请刷新重试。')
    device.monitoring = mode
    devices.value = [...devices.value]
    notice.value = '监控状态已更新，节点采集和历史数据不受影响。'
  }, '正在更新监控状态…')
}

async function refresh() {
  devices.value = await (await request()).json()
  try {
    remoteDevices.value = await (await request('/remote-config')).json()
  } catch {
    remoteDevices.value = []
    error.value = '暂时无法获取节点配置能力，请刷新重试。'
  }
}

async function run(action, message = '正在读取设备…') {
  if (busy.value) return
  busy.value = message
  error.value = ''
  notice.value = ''
  try {
    await action()
  } catch (problem) {
    error.value = problem.message
  } finally {
    busy.value = ''
  }
}

function edit(device) {
  editing.value = true
  form.value = { id: device.id.toUpperCase(), name: device.name, port: device.port }
}

function reset() {
  editing.value = false
  remoteTarget.value = null
  panel.value = ''
  error.value = ''
  form.value = blank()
}

function save() {
  return run(async () => {
    const known = devices.value.some(device => device.id === form.value.id.trim().toLowerCase())
    if (!editing.value && known) {
      error.value = '该 DevEUI 已登记，请在设备列表中编辑。'
      return
    }
    await request('', {
      method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(form.value)
    })
    modal.value.close()
    await refresh()
    notice.value = '设备已保存。'
  }, '正在保存设备…')
}

function importFile(event) {
  const file = event.target.files[0]
  event.target.value = ''
  if (!file) return
  return run(async () => {
    const response = await request('/import', {
      method: 'POST', headers: { 'Content-Type': excel }, body: file
    })
    const { count } = await response.json()
    modal.value.close()
    await refresh()
    notice.value = '已导入 ' + count + ' 台设备。'
  }, '正在导入 Excel…')
}

function exportDevices() {
  return run(async () => {
    const file = await (await request('/export')).blob()
    const url = URL.createObjectURL(file)
    const link = document.createElement('a')
    link.href = url
    link.download = 'devices.xlsx'
    link.click()
    setTimeout(() => URL.revokeObjectURL(url), 1000)
    notice.value = 'Excel 已生成。'
  }, '正在生成 Excel…')
}

let refreshTimer
let updating = false
onMounted(() => {
  run(refresh)
  refreshTimer = setInterval(async () => {
    if (document.hidden || busy.value || modal.value?.open || updating) return
    updating = true
    try {
      const [list, capable] = await Promise.all([request(), request('/remote-config')])
      const [rows, ids] = await Promise.all([list.json(), capable.json()])
      if (!busy.value && !modal.value?.open) {
        devices.value = rows
        remoteDevices.value = ids
      }
    } catch {
      // Keep the last confirmed list during transient outages.
    } finally { updating = false }
  }, 30000)
})
onUnmounted(() => clearInterval(refreshTimer))
</script>

<template>
  <section class="panel device-management">
    <header class="section-head">
      <div><h2>设备档案 <small>共 {{ devices.length }} 台</small></h2>
        <p>已在 ChirpStack 注册的节点按 DevEUI 自动关联上报数据。</p></div>
      <div class="directory-bar">
        <button :disabled="!!busy" @click="open('import')"><FileUp/>导入</button>
        <button :disabled="!!busy" @click="exportDevices"><FileDown/>导出</button>
        <button class="primary" :disabled="!!busy" @click="open('create')"><Plus/>添加设备</button>
      </div>
    </header>
    <div class="directory-bar directory-search">
      <label class="search-box"><Search/><input v-model="search" aria-label="搜索设备档案" type="search" placeholder="名称、DevEUI 或备注"></label>
      <select v-model="scope" aria-label="管理范围"><option value="all">全部设备</option><option value="remote">支持远程配置</option></select>
      <small>{{ matches.length }} 台</small>
      <button class="icon-button" aria-label="刷新设备" title="刷新设备" :disabled="!!busy" @click="run(refresh)"><RefreshCw :class="{ spin: !!busy }"/></button>
    </div>
    <dialog ref="modal" class="modal" aria-label="设备操作" @cancel="busy && $event.preventDefault()" @close="reset">
      <NodeRemoteConfig v-if="remoteTarget" :device="remoteTarget" @close="close" />
      <template v-else>
        <header class="dialog-header">
          <h2>{{ panel === 'import' ? '从 Excel 导入' : editing ? '编辑设备' : '添加设备' }}</h2>
          <button class="icon-button" :disabled="!!busy" aria-label="关闭" @click="close"><X/></button>
        </header>
        <div v-if="panel === 'import'" class="import-fields">
          <p>请使用导出的 .xlsx 表头。选择文件后将直接导入，相同 DevEUI 会更新名称和备注。</p>
          <input type="file" aria-label="导入 Excel" accept=".xlsx" :disabled="!!busy" @change="importFile">
        </div>
        <form v-else class="device-form" @submit.prevent="save">
          <label>DevEUI<input v-model.trim="form.id" required maxlength="16" pattern="[0-9A-Fa-f]{16}" placeholder="16 位十六进制标识"
            :readonly="editing" :disabled="!!busy" autocomplete="off" spellcheck="false"></label>
          <label>设备名称<input v-model.trim="form.name" required maxlength="100" :disabled="!!busy"></label>
          <label>备注<input v-model.trim="form.port" maxlength="100" :disabled="!!busy"></label>
          <button type="submit" :disabled="!!busy">{{ editing ? '保存修改' : '添加设备' }}</button>
        </form>
      </template>
      <p v-if="error" class="notice" role="alert">{{ error }}</p>
      <p v-if="busy" role="status"><span class="loading-spinner"></span>{{ busy }}</p>
    </dialog>
    <p v-if="!panel && error" class="notice" role="alert">{{ error }}</p>
    <p v-if="!panel && (busy || notice)" class="empty" role="status"><span v-if="busy" class="loading-spinner"></span>{{ busy || notice }}</p>
    <div class="table-wrap"><table class="directory-table">
      <thead><tr><th>设备名称 / DevEUI</th><th>中断告警</th><th>类型码</th><th>备注</th><th>最后上报（北京时间）</th><th>操作</th></tr></thead>
      <tbody><tr v-for="device in visible" :key="device.id">
        <td><strong>{{ shortName(device) }}</strong><small>{{ device.id.toUpperCase() }}</small></td>
        <td><select :aria-label="shortName(device) + ' 中断告警'" :value="device.monitoring" :disabled="!!busy" @change="setMonitoring(device,$event)">
          <option value="ACTIVE">启用</option><option value="MAINTENANCE">维护中</option><option value="DISABLED">停用</option>
        </select></td>
        <td>{{ device.deviceType != null ? '0x' + device.deviceType.toString(16).toUpperCase().padStart(4, '0') : '未设置' }}</td>
        <td>{{ device.port || '—' }}</td>
        <td>{{ device.lastSeen ? format.format(new Date(device.lastSeen)) : '等待上报' }}</td>
        <td>
          <button class="text-action" :disabled="!!busy" @click="$emit('history',device.id)">数据</button>
          <button class="text-action" :disabled="!!busy" @click="open('edit',device)">编辑</button>
          <button v-if="remoteDevices.includes(device.id)" class="text-action" :disabled="!!busy" @click="open('remote',device)">远程配置</button>
        </td>
      </tr></tbody>
    </table></div>
    <p v-if="!visible.length && !busy" class="empty">没有符合条件的设备。</p>
    <div v-if="pages > 1" class="fleet-pages"><button :disabled="page === 1" @click="page--">上一页</button>
      <span>{{ page }} / {{ pages }}</span><button :disabled="page === pages" @click="page++">下一页</button></div>
  </section>
</template>
