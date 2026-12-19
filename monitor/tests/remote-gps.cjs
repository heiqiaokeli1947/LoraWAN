// Integration test with the packaged application, an isolated MQTT broker and Chromium.
// Requires Node 22, aedes@0.51, playwright-core, Java 17+ and a local Chrome installation.
const assert = require('node:assert/strict')
const net = require('node:net')
const { spawn } = require('node:child_process')
const { resolve } = require('node:path')
const { setTimeout: wait } = require('node:timers/promises')
const { chromium } = require('playwright-core')
const broker = require('aedes')()
const device = '02bec15be25a262e'
const topic = 'application/2/device/' + device
const commands = []
broker.on('publish', packet => {
  if (packet.topic === topic + '/command/down') {
    const data = JSON.parse(packet.payload)
    if (data.fPort === 20) commands.push(Buffer.from(data.data, 'base64'))
  }
})
function up(fPort, bytes) {
  const event = { fPort, fCnt: 123, data: bytes.toString('base64') }
  broker.publish({ topic: topic + '/event/up', payload: Buffer.from(JSON.stringify(event)), qos: 1 })
}
async function until(check) {
  for (let i = 0; i < 200; i++) {
    if (await check()) return
    await wait(100)
  }
  throw Error('Timed out: ' + check)
}
async function listen(server) {
  await new Promise(done => server.listen(0, '127.0.0.1', done))
  return server.address().port
}
async function run() {
  const mqtt = net.createServer(broker.handle)
  const mqttPort = await listen(mqtt)
  const probe = net.createServer()
  const port = await listen(probe)
  probe.close()
  const base = 'http://127.0.0.1:' + port
  const url = base + '/api/devices/' + device + '/remote-config'
  const get = async () => (await fetch(url)).json()
  const post = body => fetch(url, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) })
  const app = spawn('java', ['-jar', resolve(__dirname, '../backend/target/sensor-monitor-1.0.0.jar'),
    '--server.address=127.0.0.1', '--server.port=' + port, '--spring.datasource.url=jdbc:h2:mem:gps',
    '--monitor.broker=tcp://127.0.0.1:' + mqttPort, '--monitor.application=2',
    '--monitor.config-retry-ms=3000', '--spring.profiles.active=local'],
    { windowsHide: true, stdio: ['ignore', 'inherit', 'inherit'] })
  let browser
  try {
    await until(async () => (await fetch(base + '/api/connection').then(r => r.json()).catch(() => ({}))).mqttConnected)
    const capable = async () => (await fetch(base + '/api/devices/remote-config')).json()
    assert.deepEqual(await capable(), [])
    assert.equal((await post({})).status, 412)
    up(5, Buffer.from('026700e6f006020000', 'hex'))
    await until(async () => (await fetch(base + '/api/devices').then(r => r.json())).some(d => d.id === device && d.lastSeen))
    await until(async () => (await capable()).includes(device))
    async function down(opcode, tail = '') {
      await until(() => commands.length)
      const cmd = commands.shift()
      assert.equal(cmd.subarray(0, 2).toString('hex'), '01' + opcode)
      assert.equal(cmd.subarray(6).toString('hex'), tail)
      return cmd.subarray(2, 6).toString('hex')
    }
    async function reply(id, fields, code = '00') {
      up(20, Buffer.from('01' + code + id + fields, 'hex'))
      await until(async () => (await get()).state !== 'pending')
    }
    // A legacy reply permits timing changes but must not unlock a GPS command.
    assert.equal((await post({})).status, 200)
    await reply(await down('00'), '003c0032')
    assert.equal((await post({ gpsEnabled: false })).status, 412)
    assert.equal((await post({ intervalSeconds: 90, gpsSeconds: 50 })).status, 200)
    await reply(await down('01', '005a0032'), '005a0032')
    assert.equal((await get()).gpsEnabled, null)
    browser = await chromium.launch({ channel: 'chrome', headless: true })
    const page = await browser.newPage({ viewport: { width: 375, height: 720 } })
    page.setDefaultTimeout(10000)
    const errors = []
    page.on('pageerror', err => errors.push(err.message))
    await page.goto(base + '/#devices')
    const button = name => page.getByRole('button', { name, exact: true })
    await button('远程配置').click()
    await button('查询节点配置').click()
    const id = await down('00')
    up(20, Buffer.from('0100' + id + '005a003202', 'hex'))
    const stale = id === '00000000' ? 'ffffffff' : '00000000'
    up(20, Buffer.from('0100' + stale + '005a003201', 'hex'))
    await wait(300)
    assert.equal((await get()).state, 'pending')
    await reply(id, '005a003201')
    await button('关闭 GPS').click()
    const off = await down('02', '00')
    assert.equal((await post({ gpsEnabled: true })).status, 409)
    assert.equal(await button('下发设置').isDisabled(), true)
    assert.equal((await get()).gpsEnabled, true)
    await reply(off, '005a003200')
    await button('开启 GPS').waitFor()
    assert.equal((await get()).gpsEnabled, false)
    assert.equal(await page.locator('dialog').evaluate(e => e.scrollWidth <= e.clientWidth), true)
    await page.setViewportSize({ width: 1366, height: 768 })
    await button('开启 GPS').click()
    await reply(await down('02', '01'), '005a003201')
    await button('关闭 GPS').waitFor()
    assert.equal((await get()).gpsEnabled, true)
    assert.equal((await post({ gpsEnabled: false, intervalSeconds: 90, gpsSeconds: 40 })).status, 400)
    assert.equal((await post({ gpsEnabled: 2 })).status, 400)
    // Simulate a flushed command on join, including duplicate delivery.
    await browser.close()
    browser = null
    assert.equal((await post({ gpsEnabled: false })).status, 200)
    const writeId = await down('02', '00')
    const joinedAt = Date.now()
    for (let i = 0; i < 2; i++) broker.publish({ topic: topic + '/event/join', payload: Buffer.from('{}'), qos: 1 })
    assert.equal(await down('00'), writeId)
    assert.ok(Date.now() - joinedAt < 2800, 'join must precede timeout')
    assert.equal((await get()).retryCount, 1)
    await reply(writeId, '005a003201')
    assert.equal((await get()).state, 'mismatch')
    assert.equal((await post({ intervalSeconds: 120, gpsSeconds: 55 })).status, 200)
    const timingId = await down('01', '00780037')
    assert.equal(await down('00'), timingId)
    await reply(timingId, '005a003201')
    assert.equal((await get()).state, 'mismatch')
    assert.equal((await post({})).status, 200)
    const lost = await down('00')
    for (let i = 1; i <= 3; i++) assert.equal(await down('00'), lost)
    await until(async () => (await get()).state === 'timeout')
    assert.equal((await get()).retryCount, 3)
    assert.equal((await post({})).status, 200)
    const fresh = await down('00')
    up(20, Buffer.from('0100' + lost + '005a003200', 'hex'))
    await wait(150)
    assert.equal((await get()).state, 'pending')
    await reply(fresh, '005a003201')
    assert.equal((await get()).retryCount, 0)
    assert.deepEqual(errors, [])
    console.log('PASS: legacy and extended FPort 20, stale/invalid replies, mobile and desktop toggle, join, read-only retries, mismatch and timeout')
  } finally {
    if (browser) await browser.close()
    app.kill()
    mqtt.close()
    broker.close()
  }
}
run().catch(error => { console.error(error); process.exitCode = 1 })
