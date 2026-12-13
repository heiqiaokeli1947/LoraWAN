export async function fetchJson(path, signal, timeoutMs = 12000) {
  const controller = new AbortController()
  const abort = () => controller.abort()
  if (signal?.aborted) abort()
  signal?.addEventListener('abort', abort, { once: true })
  const timeout = setTimeout(abort, timeoutMs)
  try {
    const response = await fetch(path, { cache: 'no-store', signal: controller.signal })
    if (!response.ok) throw new Error('HTTP ' + response.status)
    return await response.json()
  } finally {
    clearTimeout(timeout)
    signal?.removeEventListener('abort', abort)
  }
}

const clock = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23'
})
export const timeOfDay = value => value ? clock.format(new Date(value)) : '—'

export function shortName(device) {
  return device.name === '未命名 · ' + device.id.toUpperCase() ? '未命名设备' : device.name
}
