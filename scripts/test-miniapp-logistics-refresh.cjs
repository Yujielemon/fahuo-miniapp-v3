// V4-B (F08/F13): multi-package logistics refresh state keyed by stable
// package identity. Simulated clock + deferred responses only; setData
// counts/bytes below are payload sizes in this harness, not device timing.
const test = require('node:test')
const assert = require('node:assert/strict')
const path = require('node:path')
const root = path.resolve(__dirname, '../miniprogram')

let now = 1700000000000
const realDateNow = Date.now
Date.now = () => now
let timers = []
let timerSeq = 0
const realSetInterval = global.setInterval
const realClearInterval = global.clearInterval
global.setInterval = (fn, ms) => { const id = ++timerSeq; timers.push({ id, fn, ms }); return id }
global.clearInterval = (id) => { timers = timers.filter((t) => t.id !== id) }

const storage = new Map()
const toasts = []
global.wx = {
  getStorageSync: (k) => storage.get(k),
  setStorageSync: (k, v) => storage.set(k, v),
  removeStorageSync: (k) => storage.delete(k),
  showToast: (o) => toasts.push(o),
  stopPullDownRefresh: () => {},
  navigateBack: () => {}, redirectTo: () => {}, navigateTo: () => {},
  setClipboardData: () => {}
}

// Page destructures API functions at require time: install delegators first.
const handlers = {}
const api = require(root + '/api/order')
api.getOrder = (...a) => handlers.getOrder(...a)
api.refreshShipment = (...a) => handlers.refreshShipment(...a)
api.refreshPackageShipment = (...a) => handlers.refreshPackageShipment(...a)
const requestUtil = require(root + '/utils/request')
let pageConfig
global.Page = (x) => { pageConfig = x }
require(root + '/pages/logistics/index.js')

const ok = (data) => ({ code: 'SUCCESS', data })
function deferred() { let resolve, reject; const promise = new Promise((res, rej) => { resolve = res; reject = rej }); return { promise, resolve, reject } }
function tracks(n, tag) {
  return Array.from({ length: n }, (_, i) => ({ time: 1700000000 - i * 60, type: 200001, description: '运输中-' + tag + '-' + i + '-'.repeat(20) }))
}
function parcel(id, opts = {}) {
  return {
    packageId: id, packageNo: 'PKG-' + id, warehouseName: '仓' + id, status: 'SHIPPED',
    carrierName: '顺丰', trackingNo: 'SF' + id, shippedAt: '2026-12-31T01:00:00', trackAt: '2026-12-31T02:00:00',
    tracks: opts.tracks || tracks(3, id), syncStatus: 'SUCCESS',
    refreshRemainingSeconds: opts.cooldown || 0, refreshSupported: opts.refreshSupported !== false
  }
}
function orderOf(parcels, shipment = null) { return { orderNo: 'NO1', shipment, packageShipments: parcels } }
function applyPatch(data, patch) {
  for (const [key, value] of Object.entries(patch)) {
    const parts = key.replace(/\[(\d+)\]/g, '.$1').split('.')
    let target = data
    for (let i = 0; i < parts.length - 1; i++) target = target[parts[i]]
    target[parts[parts.length - 1]] = value
  }
}
function makePage() {
  const p = {
    ...pageConfig,
    data: structuredClone(pageConfig.data),
    setDataLog: [],
    setData(patch) {
      this.setDataLog.push({ keys: Object.keys(patch), bytes: Buffer.byteLength(JSON.stringify(patch)), patch })
      applyPatch(this.data, patch)
    }
  }
  p.onLoad({ orderNo: 'NO1' })
  p._autoRefreshed = true // auto-refresh-once is covered by test-miniapp-catalog.cjs
  return p
}
let currentOrder
let refreshCalls
function setup(parcels, shipment = null) {
  now = 1700000000000
  timers = []
  toasts.length = 0
  storage.clear(); storage.set('fahuo_consumer_access_token', 'tok-1')
  currentOrder = orderOf(parcels, shipment)
  refreshCalls = []
  handlers.getOrder = () => Promise.resolve(ok(structuredClone(currentOrder)))
  handlers.refreshShipment = () => Promise.resolve(ok({ syncStatus: 'SUCCESS' }))
  handlers.refreshPackageShipment = (orderNo, packageId) => { refreshCalls.push(packageId); return Promise.resolve(ok({ syncStatus: 'SUCCESS' })) }
  return makePage()
}
const byId = (p, id) => p.data.packageShipments.find((x) => x.packageId === id)
const tap = (id) => ({ currentTarget: { dataset: { packageId: id } } })
function tick() { for (const t of timers.slice()) t.fn() }
function advance(seconds) { now += seconds * 1000; tick() }
function metric(p, label) {
  const count = p.setDataLog.length
  const bytes = p.setDataLog.reduce((s, x) => s + x.bytes, 0)
  console.log('SETDATA_METRIC ' + label + ' count=' + count + ' bytes=' + bytes + ' keys=' + JSON.stringify(p.setDataLog.flatMap((x) => x.keys)))
  return { count, bytes }
}

test('double-tap on same package sends one request; cooldown from reload blocks repeat', async () => {
  const p = setup([parcel(1), parcel(2)])
  await p.onShow()
  const gate = deferred()
  handlers.refreshPackageShipment = (o, id) => { refreshCalls.push(id); return gate.promise }
  const first = p.refreshPackage(tap(1))
  const second = p.refreshPackage(tap(1))
  assert.deepEqual(refreshCalls, [1], 'second tap while in flight must not request')
  assert.equal(byId(p, 1).refreshing, true)
  currentOrder = orderOf([parcel(1, { cooldown: 60 }), parcel(2)])
  gate.resolve(ok({ syncStatus: 'SUCCESS' }))
  await Promise.all([first, second])
  assert.equal(byId(p, 1).refreshing, false)
  assert.equal(byId(p, 1).cooldown, 60)
  await p.refreshPackage(tap(1))
  assert.deepEqual(refreshCalls, [1], 'tap during cooldown must not request')
  p.onUnload()
})

test('two packages refresh independently; one reload does not unlock the other or clear a third error', async () => {
  const p = setup([parcel(1), parcel(2), parcel(3)])
  await p.onShow()
  // Parcel 3 fails first so it carries a refreshError.
  handlers.refreshPackageShipment = (o, id) => { refreshCalls.push(id); return Promise.reject(new Error('三号包裹查询失败')) }
  await p.refreshPackage(tap(3))
  assert.match(byId(p, 3).refreshError, /三号包裹查询失败/)
  advance(61) // let any failure cooldown expire
  const gates = { 1: deferred(), 2: deferred() }
  handlers.refreshPackageShipment = (o, id) => { refreshCalls.push(id); return gates[id].promise }
  const r1 = p.refreshPackage(tap(1))
  const r2 = p.refreshPackage(tap(2))
  assert.deepEqual(refreshCalls, [3, 1, 2], 'different packages may refresh concurrently')
  // Parcel 1 finishes first; its silent reload must not touch 2 or 3.
  currentOrder = orderOf([parcel(1, { cooldown: 60 }), parcel(2), parcel(3)])
  gates[1].resolve(ok({ syncStatus: 'SUCCESS' }))
  await r1
  assert.equal(byId(p, 1).refreshing, false)
  assert.equal(byId(p, 2).refreshing, true, 'reload after parcel 1 must not clear parcel 2 in-flight lock')
  assert.match(byId(p, 3).refreshError, /三号包裹查询失败/, 'reload must not clear parcel 3 error')
  await p.refreshPackage(tap(2))
  assert.deepEqual(refreshCalls, [3, 1, 2], 'parcel 2 still in flight: no duplicate request')
  currentOrder = orderOf([parcel(1, { cooldown: 60 }), parcel(2, { cooldown: 60 }), parcel(3)])
  gates[2].resolve(ok({ syncStatus: 'SUCCESS' }))
  await r2
  assert.equal(byId(p, 2).refreshing, false)
  assert.match(byId(p, 3).refreshError, /三号包裹查询失败/)
  p.onUnload()
})

test('reorder, removal and re-add keep state on the same packageId', async () => {
  const p = setup([parcel(1), parcel(2)])
  await p.onShow()
  const gate = deferred()
  handlers.refreshPackageShipment = (o, id) => { refreshCalls.push(id); return gate.promise }
  const r = p.refreshPackage(tap(2))
  currentOrder = orderOf([parcel(2), parcel(1)]) // server reorders while 2 in flight
  await p.load(true)
  assert.deepEqual(p.data.packageShipments.map((x) => x.packageId), [2, 1])
  assert.equal(byId(p, 2).refreshing, true, 'reorder must not unlock in-flight parcel')
  await p.refreshPackage(tap(2))
  assert.deepEqual(refreshCalls, [2])
  currentOrder = orderOf([parcel(2, { cooldown: 60 }), parcel(1)])
  gate.resolve(ok({ syncStatus: 'SUCCESS', eta: { arrivalTime: '2027-01-02', deliveryExpendTimeDays: 2, mode: 'IN_TRANSIT' }, mapNodes: [{ description: '到达分拨中心', location: '济南', time: 1700000000 }] }))
  await r
  assert.equal(byId(p, 2).eta.arrivalTime, '2027-01-02')
  assert.equal(byId(p, 1).eta, null, 'eta must not leak to the other package')
  // Removal while in flight, then re-add: no resurrection, state retained.
  advance(61)
  const gate2 = deferred()
  handlers.refreshPackageShipment = (o, id) => { refreshCalls.push(id); return gate2.promise }
  const r2 = p.refreshPackage(tap(2))
  currentOrder = orderOf([parcel(1)])
  await p.load(true)
  assert.deepEqual(p.data.packageShipments.map((x) => x.packageId), [1])
  gate2.resolve(ok({ syncStatus: 'SUCCESS', eta: { arrivalTime: '2027-01-03', deliveryExpendTimeDays: 3, mode: 'IN_TRANSIT' } }))
  await r2
  assert.deepEqual(p.data.packageShipments.map((x) => x.packageId), [1], 'late response must not resurrect removed parcel')
  currentOrder = orderOf([parcel(1), parcel(2)]) // server says no cooldown; local deadline still stands
  await p.load(true)
  assert.equal(byId(p, 2).eta.arrivalTime, '2027-01-03', 'eta retained across removal/re-add')
  assert.ok(byId(p, 2).cooldown > 0, 'cooldown deadline retained across removal/re-add')
  await p.refreshPackage(tap(2))
  assert.deepEqual(refreshCalls, [2, 2], 're-added parcel still cooling down: no request')
  p.onUnload()
})

test('failure keeps error, blocks retry during cooldown, retry succeeds after expiry', async () => {
  const p = setup([parcel(1)])
  await p.onShow()
  // Unknown outcome (network failure) where the re-read proves the server
  // claimed the query: the 60s cooldown stands. The not-accepted and
  // re-read-failure variants live in test-miniapp-logistics-v5.cjs.
  const networkError = new Error('网络失败'); networkError.networkFailure = true
  handlers.refreshPackageShipment = (o, id) => { refreshCalls.push(id); return Promise.reject(networkError) }
  currentOrder = orderOf([parcel(1, { cooldown: 60 })])
  await p.refreshPackage(tap(1))
  assert.equal(byId(p, 1).refreshing, false)
  assert.match(byId(p, 1).refreshError, /网络失败/)
  assert.equal(byId(p, 1).cooldown, 60, 'server-claimed failed query keeps the 60s cooldown')
  await p.refreshPackage(tap(1))
  assert.deepEqual(refreshCalls, [1], 'no retry during cooldown')
  advance(59)
  assert.equal(byId(p, 1).cooldown, 1)
  await p.refreshPackage(tap(1))
  assert.deepEqual(refreshCalls, [1])
  advance(1)
  assert.equal(byId(p, 1).cooldown, 0, 'cooldown expires by deadline')
  assert.equal(timers.length, 0, 'timer stops when nothing is cooling down')
  handlers.refreshPackageShipment = (o, id) => { refreshCalls.push(id); return Promise.resolve(ok({ syncStatus: 'SUCCESS' })) }
  currentOrder = orderOf([parcel(1, { cooldown: 60 })])
  await p.refreshPackage(tap(1))
  assert.deepEqual(refreshCalls, [1, 1], 'retry allowed after cooldown expiry')
  assert.equal(byId(p, 1).refreshError, '')
  p.onUnload()
})

test('list reload with server cooldown 0 does not clear local cooldown or error', async () => {
  const p = setup([parcel(1, { cooldown: 45 }), parcel(2)])
  await p.onShow()
  assert.equal(byId(p, 1).cooldown, 45)
  handlers.refreshPackageShipment = () => Promise.reject(new Error('二号失败'))
  await p.refreshPackage(tap(2))
  currentOrder = orderOf([parcel(2), parcel(1, { cooldown: 0 })]) // reversed, stale zero cooldown
  await p.load(true)
  assert.deepEqual(p.data.packageShipments.map((x) => x.packageId), [2, 1])
  assert.equal(byId(p, 1).cooldown, 45, 'reload must not clear cooldown deadline')
  assert.match(byId(p, 2).refreshError, /二号失败/, 'reload must not clear error')
  p.onUnload()
})

test('countdown timer only setData changed cooldown fields (10 packages x 100 tracks)', async () => {
  const parcels = Array.from({ length: 10 }, (_, i) => parcel(i + 1, { cooldown: 30, tracks: tracks(100, i + 1) }))
  const shipment = { carrierName: '顺丰', trackingNo: 'SF0', shippedAt: '2026-12-31T01:00:00', trackAt: '2026-12-31T02:00:00', tracks: tracks(100, 0), syncStatus: 'SUCCESS', refreshRemainingSeconds: 30, refreshSupported: true, provider: 'EXTERNAL' }
  const p = setup(parcels, shipment)
  await p.onShow()
  assert.equal(timers.length, 1)
  p.setDataLog.length = 0
  advance(1)
  const m = metric(p, 'countdown-tick-10x100')
  assert.equal(m.count, 1, 'one batched setData per tick')
  assert.ok(m.bytes < 1000, 'tick payload must be field-level, got ' + m.bytes + ' bytes')
  const keys = p.setDataLog[0].keys
  assert.ok(keys.includes('cooldown'))
  assert.equal(keys.filter((k) => /^packageShipments\[\d+\]\.cooldown$/.test(k)).length, 10)
  assert.ok(!keys.includes('packageShipments'), 'whole array must not be resent')
  assert.equal(p.data.cooldown, 29)
  assert.equal(byId(p, 10).cooldown, 29)
  // A tick with no elapsed time changes nothing: no setData at all.
  p.setDataLog.length = 0
  tick()
  assert.equal(p.setDataLog.length, 0, 'unchanged fields are not resent')
  advance(29)
  assert.equal(byId(p, 1).cooldown, 0)
  assert.equal(timers.length, 0, 'timer cleaned up at expiry')
  p.onUnload()
})

test('refresh state updates are field-level setData, not whole-array', async () => {
  const parcels = Array.from({ length: 10 }, (_, i) => parcel(i + 1, { tracks: tracks(100, i + 1) }))
  const p = setup(parcels)
  await p.onShow()
  const gate = deferred()
  handlers.refreshPackageShipment = (o, id) => { refreshCalls.push(id); return gate.promise }
  p.setDataLog.length = 0
  const r = p.refreshPackage(tap(5))
  const m = metric(p, 'refresh-start-10x100')
  assert.ok(m.bytes < 1000, 'refresh-start payload must be field-level, got ' + m.bytes)
  assert.ok(p.setDataLog.every((x) => !x.keys.includes('packageShipments')))
  assert.equal(byId(p, 5).refreshing, true)
  currentOrder = orderOf(parcels.map((x) => x.packageId === 5 ? parcel(5, { cooldown: 60, tracks: tracks(100, 5) }) : x))
  gate.resolve(ok({ syncStatus: 'SUCCESS' }))
  await r
  assert.equal(byId(p, 5).refreshing, false)
  p.onUnload()
})

test('hide cleans timer and lock; late response after return cannot unlock the new request', async () => {
  const p = setup([parcel(1, { cooldown: 30 }), parcel(2)])
  await p.onShow()
  assert.equal(timers.length, 1)
  const staleTick = timers[0].fn
  p.onHide()
  assert.equal(timers.length, 0, 'timer cleared on hide')
  p.setDataLog.length = 0
  now += 10000; staleTick()
  assert.equal(p.setDataLog.length, 0, 'stale tick after hide does nothing')
  currentOrder = orderOf([parcel(1, { cooldown: 20 }), parcel(2)])
  await p.onShow()
  assert.equal(byId(p, 1).cooldown, 20, 'cooldown resumes from deadline after return')
  assert.equal(timers.length, 1, 'timer restarted on return')
  advance(20)
  const gateA = deferred(), gateB = deferred()
  const gates = [gateA, gateB]
  handlers.refreshPackageShipment = (o, id) => { refreshCalls.push(id); return gates[refreshCalls.length - 1].promise }
  const rA = p.refreshPackage(tap(1))
  p.onHide()
  assert.equal(byId(p, 1).refreshing, false, 'hide releases the visible lock')
  currentOrder = orderOf([parcel(1), parcel(2)])
  await p.onShow()
  const rB = p.refreshPackage(tap(1))
  assert.deepEqual(refreshCalls, [1, 1])
  gateA.resolve(ok({ syncStatus: 'SUCCESS', eta: { arrivalTime: 'OLD', deliveryExpendTimeDays: 9, mode: 'IN_TRANSIT' } }))
  await rA
  assert.equal(byId(p, 1).refreshing, true, 'late pre-hide response must not unlock new request')
  assert.notEqual(byId(p, 1).eta && byId(p, 1).eta.arrivalTime, 'OLD')
  currentOrder = orderOf([parcel(1, { cooldown: 60 }), parcel(2)])
  gateB.resolve(ok({ syncStatus: 'SUCCESS', eta: { arrivalTime: 'NEW', deliveryExpendTimeDays: 1, mode: 'IN_TRANSIT' } }))
  await rB
  assert.equal(byId(p, 1).refreshing, false)
  assert.equal(byId(p, 1).eta.arrivalTime, 'NEW')
  p.onUnload()
  assert.equal(timers.length, 0, 'timer cleared on unload')
})

test('same-account token rotation keeps result; account switch clears package state', async () => {
  const p = setup([parcel(1)])
  await p.onShow()
  const gate = deferred()
  handlers.refreshPackageShipment = (o, id) => { refreshCalls.push(id); return gate.promise }
  const r = p.refreshPackage(tap(1))
  storage.set('fahuo_consumer_access_token', 'tok-1-rotated') // same session epoch
  currentOrder = orderOf([parcel(1, { cooldown: 60 })])
  gate.resolve(ok({ syncStatus: 'SUCCESS', eta: { arrivalTime: 'ROTATED-OK', deliveryExpendTimeDays: 1, mode: 'IN_TRANSIT' } }))
  await r
  assert.equal(byId(p, 1).eta.arrivalTime, 'ROTATED-OK', 'same-account rotation must not discard result')
  assert.equal(byId(p, 1).refreshing, false)
  // Switch account: package eta/cooldown/error from previous account must go.
  requestUtil.clearAuthSession()
  requestUtil.storeAuthSession({ accessToken: 'tok-2', refreshToken: 'ref-2' })
  currentOrder = orderOf([parcel(1, { refreshSupported: false })]) // no auto-refresh masking the cleared state
  const goodGetOrder = handlers.getOrder
  handlers.getOrder = () => Promise.reject(new Error('新账号读取失败'))
  await p.load(false)
  handlers.getOrder = goodGetOrder
  await p.load(false) // retry must not resurrect previous account state from stale rows
  assert.equal(byId(p, 1).eta, null)
  assert.equal(byId(p, 1).cooldown, 0)
  assert.equal(byId(p, 1).refreshError, '')
  p.onUnload()
})

test.after(() => {
  Date.now = realDateNow
  global.setInterval = realSetInterval
  global.clearInterval = realClearInterval
})
