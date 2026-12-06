<script setup>
import { defineAsyncComponent, onMounted, ref } from 'vue'

const NodeRemoteConfig = defineAsyncComponent(() => import('./NodeRemoteConfig.vue'))
const devices = ref([])
const remoteDevices = ref([])
const remoteTarget = ref(null)
const editing = ref(false)
const busy = ref(false)
const error = ref('')
const notice = ref('')
const blank = () => ({ id: '', name: '', port: '' })
const form = ref(blank())
const format = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', dateStyle: 'short', timeStyle: 'medium'
})
const excel = 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet'

async function request(path = '', options) {
  const response = await fetch('/api/devices' + path, { cache: 'no-store', ...options })
  if (!response.ok) {
    const body = await response.json().catch(() => ({}))
    throw new Error(body.message || '请求失败，请重试。')
  }
  return response
}

async function refresh() {
  devices.value = await (await request()).json()
}

async function run(action) {
  busy.value = true
  error.value = ''
  notice.value = ''
  try {
    await action()
  } catch (problem) {
    error.value = problem.message
  } finally {
    busy.value = false
  }
}

function edit(device) {
  editing.value = true
  form.value = { id: device.id.toUpperCase(), name: device.name, port: device.port }
}

function reset() {
  editing.value = false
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
    reset()
    await refresh()
    notice.value = '设备已保存。'
  })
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
    reset()
    await refresh()
    notice.value = '已导入 ' + count + ' 台设备。'
  })
}

onMounted(() => {
  run(refresh)
  request('/remote-config').then(response => response.json()).then(ids => { remoteDevices.value = ids }).catch(() => {})
})
</script>

<template>
  <section class="history device-management">
    <header class="section-head">
      <div><h2>设备管理</h2><p>在 ChirpStack 完成入网配置后，监控按 DevEUI 关联数据。</p></div>
      <button type="button" :disabled="busy" @click="run(refresh)">刷新</button>
    </header>
    <form class="device-form" @submit.prevent="save">
      <label>DevEUI<input v-model.trim="form.id" required maxlength="16" pattern="[0-9A-Fa-f]{16}"
        :readonly="editing" autocomplete="off" spellcheck="false"></label>
      <label>设备名称<input v-model.trim="form.name" required maxlength="100"></label>
      <label>备注<input v-model.trim="form.port" maxlength="100"></label>
      <button type="submit" :disabled="busy">{{ editing ? '保存修改' : '添加设备' }}</button>
      <button v-if="editing" type="button" :disabled="busy" @click="reset">取消</button>
    </form>
    <div class="device-import">
      <a href="/api/devices/export" download="devices.xlsx">导出 Excel</a>
      <label>导入 Excel <input type="file" accept=".xlsx" :disabled="busy" @change="importFile"></label>
      <p>使用导出的 .xlsx 表头。相同 DevEUI 会更新名称和备注。</p>
    </div>
    <p v-if="error" class="notice" role="alert">{{ error }}</p>
    <p v-if="notice" class="empty" role="status">{{ notice }}</p>
    <NodeRemoteConfig v-if="remoteTarget" :key="remoteTarget.id" :device="remoteTarget" @close="remoteTarget = null" />
    <div class="table-wrap"><table>
      <thead><tr><th>DevEUI</th><th>设备名称</th><th>类型码</th><th>备注</th><th>最后上报（北京时间）</th><th>操作</th></tr></thead>
      <tbody><tr v-for="device in devices" :key="device.id">
        <td>{{ device.id.toUpperCase() }}</td><td>{{ device.name }}</td>
        <td>{{ device.deviceType ? '0x' + device.deviceType.toString(16).toUpperCase().padStart(4, '0') : '未设置' }}</td>
        <td>{{ device.port || '—' }}</td>
        <td>{{ device.lastSeen ? format.format(new Date(device.lastSeen)) : '等待上报' }}</td>
        <td><button type="button" :disabled="busy" @click="edit(device)">编辑</button>
          <button v-if="remoteDevices.includes(device.id)" type="button" @click="remoteTarget = device">远程配置</button></td>
      </tr></tbody>
    </table></div>
  </section>
</template>
