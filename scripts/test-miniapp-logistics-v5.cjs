// V5-B (R21-R23): concurrent logistics reload coordination and refresh
// failure classification. Simulated clock + deferred responses only.
// Covers: two packages succeeding concurrently (both return orders),
// same-package double-tap, cross-package concurrency, removal/reorder,
// leaving the page, 401 session recovery without replaying the write,
// offline/timeout unknown outcomes resolved by re-reading server state,
// server rate limits, and reload failures. Counts of refresh POSTs,
// session renewals and order re-reads are asserted explicitly.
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
const clipboard = []
const wxRequests = []
let wxRequestHandler = null
global.wx = {
  getStorageSync: (k) => storage.get(k),
  setStorageSync: (k, v) => storage.set(k, v),
  removeStorageSync: (k) => storage.delete(k),
  showToast: (o) => toasts.push(o),
  stopPullDownRefresh: () => {},
  navigateBack: () => {}, redirectTo: () => {}, navigateTo: () => {},
  setClipboardData: (o) => clipboard.push(o.data),
  request(options) {
    wxRequests.push({ url: options.url, method: options.method })
    wxRequestHandler(options)
  }
}

// --- Transport layer: real api/order + utils/request over stubbed wx.request
const api = require(root + '/api/order')
const realRefreshShipment = api.refreshShipment
const realRefreshPackageShipment = api.refreshPackageShipment
const requestUtil = require(root + '/utils/request')
const ok = (data) => ({ code: 'SUCCESS', data })
function respond(options, statusCode, data) {
  queueMicrotask(() => options.success({ statusCode, data }))
}
function seedSession() {
  storage.clear()
  storage.set('fahuo_consumer_access_token', 'tok-old')
  storage.set('fahuo_consumer_refresh_token', 'ref-1')
  wxRequests.length = 0
}

test('transport: main refresh 401 recovers session once and never replays the write', async () => {
  seedSession()
  wxRequestHandler = (options) => {
    if (options.url.endsWith('/shipment/refresh')) {
      assert.equal(options.header.Authorization, 'Bearer tok-old')
      respond(options, 401, { code: 'CONSUMER_AUTH_REQUIRED', message: '登录已过期' })
    } else if (options.url.endsWith('/auth/wechat/refresh')) {
      respond(options, 200, ok({ accessToken: 'tok-new', refreshToken: 'ref-2' }))
    } else assert.fail('unexpected request ' + options.url)
  }
  await assert.rejects(realRefreshShipment('NO1'), (e) => e.sessionRecovered === true && e.statusCode === 401)
  assert.deepEqual(wxRequests.map((r) => r.method + ' ' + r.url.replace(/^.*\/consumer/, '/consumer').replace(/^.*\/auth/, '/auth')),
    ['POST /consumer/orders/NO1/shipment/refresh', 'POST /auth/wechat/refresh'],
    'one refresh POST, one session renewal, no replay')
  assert.equal(storage.get('fahuo_consumer_access_token'), 'tok-new', 'same-account session recovered')
})

test('transport: package refresh 401 with dead refresh token clears session, no replay', async () => {
  seedSession()
  wxRequestHandler = (options) => {
    if (options.url.includes('/packages/7/shipment/refresh')) {
      respond(options, 401, { code: 'CONSUMER_AUTH_REQUIRED', message: '登录已过期' })
    } else if (options.url.endsWith('/auth/wechat/refresh')) {
      respond(options, 401, { code: 'CONSUMER_REFRESH_INVALID', message: '刷新凭证无效' })
    } else assert.fail('unexpected request ' + options.url)
  }
  await assert.rejects(realRefreshPackageShipment('NO1', 7), (e) => e.authExpired === true)
  assert.equal(wxRequests.filter((r) => r.url.includes('/shipment/refresh')).length, 1, 'write sent exactly once')
  assert.equal(wxRequests.filter((r) => r.url.endsWith('/auth/wechat/refresh')).length, 1, 'one renewal attempt')
  assert.equal(storage.get('fahuo_consumer_access_token'), undefined, 'dead session cleared')
  // Restore a live session for the page-level tests (epoch moves on; page
  // instances below capture the epoch at load time).
  requestUtil.storeAuthSession({ accessToken: 'tok-1', refreshToken: 'ref-1' })
})

// --- Page layer: stubbed API delegators (page destructures at require time)
const handlers = {}
api.getOrder = (...a) => handlers.getOrder(...a)
api.refreshShipment = (...a) => handlers.refreshShipment(...a)
api.refreshPackageShipment = (...a) => handlers.refreshPackageShipment(...a)
let pageConfig
global.Page = (x) => { pageConfig = x }
require(root + '/pages/logistics/index.js')

function deferred() { let resolve, reject; const promise = new Promise((res, rej) => { resolve = res; reject = rej }); return { promise, resolve, reject } }
function parcel(id, opts = {}) {
  return {
    packageId: id, packageNo: 'PKG-' + id, warehouseName: '仓' + id, status: 'SHIPPED',
    carrierName: '顺丰', trackingNo: 'SF' + id, shippedAt: '2026-12-31T01:00:00', trackAt: '2026-12-31T02:00:00',
    tracks: [{ time: 1700000000, type: 200001, description: '运输中' }], syncStatus: opts.syncStatus || 'SUCCESS',
    refreshRemainingSeconds: opts.cooldown || 0, refreshSupported: opts.refreshSupported !== false
  }
}
function shipment(opts = {}) {
  return {
    carrierName: '顺丰', trackingNo: 'SF0', shippedAt: '2026-12-31T01:00:00', trackAt: '2026-12-31T02:00:00',
    tracks: [{ time: 1700000000, type: 200001, description: '运输中' }], syncStatus: 'SUCCESS',
    refreshRemainingSeconds: opts.cooldown || 0, refreshSupported: true, provider: 'EXTERNAL'
  }
}
function orderOf(parcels, ship = null) { return { orderNo: 'NO1', shipment: ship, packageShipments: parcels } }
function applyPatch(data, patch) {
  for (const [key, value] of Object.entries(patch)) {
    const parts = key.replace(/\[(\d+)\]/g, '.$1').split('.')
    let target = data
    for (let i = 0; i < parts.length - 1; i++) target = target[parts[i]]
    target[parts[parts.length - 1]] = value
  }
}
function makePage(auto = false) {
  const p = {
    ...pageConfig,
    data: structuredClone(pageConfig.data),
    setDataLog: [],
    setData(patch) { this.setDataLog.push(patch); applyPatch(this.data, patch) }
  }
  p.onLoad({ orderNo: 'NO1' })
  if (!auto) p._autoRefreshed = true
  return p
}
let currentOrder
let calls
function setup(parcels, ship = null, auto = false) {
  now = 1700000000000
  timers = []
  toasts.length = 0
  clipboard.length = 0
  storage.set('fahuo_consumer_access_token', 'tok-1')
  currentOrder = orderOf(parcels, ship)
  calls = { getOrder: 0, refresh: 0, refreshPackage: [] }
  handlers.getOrder = () => { calls.getOrder++; return Promise.resolve(ok(structuredClone(currentOrder))) }
  handlers.refreshShipment = () => { calls.refresh++; return Promise.resolve(ok({ syncStatus: 'SUCCESS' })) }
  handlers.refreshPackageShipment = (orderNo, packageId) => { calls.refreshPackage.push(packageId); return Promise.resolve(ok({ syncStatus: 'SUCCESS' })) }
  return makePage(auto)
}
const byId = (p, id) => p.data.packageShipments.find((x) => x.packageId === id)
const tap = (id) => ({ currentTarget: { dataset: { packageId: id } } })
function tick() { for (const t of timers.slice()) t.fn() }
function advance(seconds) { now += seconds * 1000; tick() }
const flush = () => new Promise((r) => setImmediate(r))
function failure(props) { const e = new Error(props.message || '失败'); return Object.assign(e, props) }

for (const firstId of [1, 2]) {
  test(`two packages succeed concurrently (package ${firstId} reloads first): no false list-refresh failure`, async () => {
    const p = setup([parcel(1), parcel(2)])
    await p.onShow()
    assert.equal(calls.getOrder, 1)
    const gates = { 1: deferred(), 2: deferred() }
    handlers.refreshPackageShipment = (o, id) => { calls.refreshPackage.push(id); return gates[id].promise }
    const reloads = []
    handlers.getOrder = () => { calls.getOrder++; const d = deferred(); reloads.push(d); return d.promise }
    const r1 = p.refreshPackage(tap(1))
    const r2 = p.refreshPackage(tap(2))
    const secondId = firstId === 1 ? 2 : 1
    gates[firstId].resolve(ok({ syncStatus: 'SUCCESS' }))
    await flush()
    assert.equal(reloads.length, 1, 'first finisher starts its re-read')
    gates[secondId].resolve(ok({ syncStatus: 'SUCCESS' }))
    await flush()
    // Resolve every re-read the page asks for, in request order, with both
    // packages now cooling down on the server.
    currentOrder = orderOf([parcel(1, { cooldown: 60 }), parcel(2, { cooldown: 60 })])
    for (let i = 0; i < reloads.length; i++) { reloads[i].resolve(ok(structuredClone(currentOrder))); await flush() }
    await Promise.all([r1, r2])
    assert.equal(byId(p, 1).refreshError, '', 'package 1 must not report a list-refresh failure')
    assert.equal(byId(p, 2).refreshError, '', 'package 2 must not report a list-refresh failure')
    assert.equal(byId(p, 1).refreshing, false)
    assert.equal(byId(p, 2).refreshing, false)
    assert.equal(byId(p, 1).cooldown, 60)
    assert.equal(byId(p, 2).cooldown, 60)
    assert.deepEqual(calls.refreshPackage, [1, 2], 'exactly one query per package')
    assert.ok(calls.getOrder >= 2 && calls.getOrder <= 3, 'initial read plus coordinated re-read(s), got ' + calls.getOrder)
    p.onUnload()
  })
}

test('auto-refresh of two packages on entry: both succeed, no false failure', async () => {
  const p = setup([parcel(1), parcel(2)], null, true)
  currentOrder = orderOf([parcel(1), parcel(2)])
  handlers.refreshPackageShipment = (o, id) => {
    calls.refreshPackage.push(id)
    currentOrder = orderOf([parcel(1, { cooldown: id === 1 ? 60 : (calls.refreshPackage.includes(1) ? 60 : 0) }),
      parcel(2, { cooldown: id === 2 ? 60 : 0 })])
    return Promise.resolve(ok({ syncStatus: 'SUCCESS' }))
  }
  await p.onShow()
  await flush(); await flush()
  assert.deepEqual(calls.refreshPackage, [1, 2])
  assert.equal(byId(p, 1).refreshError, '')
  assert.equal(byId(p, 2).refreshError, '')
  p.onUnload()
})

test('same-package double-tap and cross-package concurrency keep exact query counts', async () => {
  const p = setup([parcel(1), parcel(2)])
  await p.onShow()
  const gates = { 1: deferred(), 2: deferred() }
  handlers.refreshPackageShipment = (o, id) => { calls.refreshPackage.push(id); return gates[id].promise }
  const a = p.refreshPackage(tap(1))
  const b = p.refreshPackage(tap(1))
  const c = p.refreshPackage(tap(2))
  assert.deepEqual(calls.refreshPackage, [1, 2], 'double-tap sends once; other package still concurrent')
  currentOrder = orderOf([parcel(2, { cooldown: 60 }), parcel(1, { cooldown: 60 })]) // reordered on re-read
  gates[1].resolve(ok({ syncStatus: 'SUCCESS' }))
  gates[2].resolve(ok({ syncStatus: 'SUCCESS' }))
  await Promise.all([a, b, c])
  assert.deepEqual(p.data.packageShipments.map((x) => x.packageId), [2, 1])
  assert.equal(byId(p, 1).refreshError, '')
  assert.equal(byId(p, 2).refreshError, '')
  assert.equal(byId(p, 1).cooldown, 60)
  assert.equal(byId(p, 2).cooldown, 60)
  p.onUnload()
})

test('removal during concurrent re-read does not resurrect or misreport', async () => {
  const p = setup([parcel(1), parcel(2)])
  await p.onShow()
  const gates = { 1: deferred(), 2: deferred() }
  handlers.refreshPackageShipment = (o, id) => { calls.refreshPackage.push(id); return gates[id].promise }
  const r1 = p.refreshPackage(tap(1))
  const r2 = p.refreshPackage(tap(2))
  currentOrder = orderOf([parcel(1, { cooldown: 60 })]) // package 2 removed server-side
  gates[2].resolve(ok({ syncStatus: 'SUCCESS' }))
  gates[1].resolve(ok({ syncStatus: 'SUCCESS' }))
  await Promise.all([r1, r2])
  assert.deepEqual(p.data.packageShipments.map((x) => x.packageId), [1])
  assert.equal(byId(p, 1).refreshError, '')
  p.onUnload()
})

test('leaving the page during a queued re-read: no error written, return re-reads', async () => {
  const p = setup([parcel(1), parcel(2)])
  await p.onShow()
  const gates = { 1: deferred(), 2: deferred() }
  handlers.refreshPackageShipment = (o, id) => { calls.refreshPackage.push(id); return gates[id].promise }
  const reloads = []
  handlers.getOrder = () => { calls.getOrder++; const d = deferred(); reloads.push(d); return d.promise }
  const r1 = p.refreshPackage(tap(1))
  const r2 = p.refreshPackage(tap(2))
  gates[1].resolve(ok({ syncStatus: 'SUCCESS' }))
  await flush()
  gates[2].resolve(ok({ syncStatus: 'SUCCESS' }))
  await flush()
  p.onHide()
  const readsBefore = calls.getOrder
  currentOrder = orderOf([parcel(1, { cooldown: 60 }), parcel(2, { cooldown: 60 })])
  for (const d of reloads.splice(0)) d.resolve(ok(structuredClone(currentOrder)))
  await Promise.all([r1, r2]); await flush()
  assert.equal(byId(p, 1).refreshError, '', 'no failure reported after leaving')
  assert.equal(byId(p, 2).refreshError, '')
  handlers.getOrder = () => { calls.getOrder++; return Promise.resolve(ok(structuredClone(currentOrder))) }
  await p.onShow()
  assert.ok(calls.getOrder > readsBefore, 'returning re-reads state')
  assert.equal(byId(p, 1).cooldown, 60)
  p.onUnload()
})

test('package 401 session-recovered: not accepted, no 60s cooldown, state re-read, retry allowed', async () => {
  const p = setup([parcel(1)])
  await p.onShow()
  handlers.refreshPackageShipment = (o, id) => {
    calls.refreshPackage.push(id)
    return Promise.reject(failure({ statusCode: 401, sessionRecovered: true, message: '登录状态已恢复，请核对订单状态后重新操作' }))
  }
  await p.refreshPackage(tap(1))
  assert.deepEqual(calls.refreshPackage, [1], 'write not auto-resent after recovery')
  assert.equal(calls.getOrder, 2, 'state re-read once after recovery')
  assert.equal(byId(p, 1).cooldown, 0, 'definitely not accepted: no fabricated cooldown')
  assert.match(byId(p, 1).refreshError, /登录状态已恢复/)
  handlers.refreshPackageShipment = (o, id) => { calls.refreshPackage.push(id); currentOrder = orderOf([parcel(1, { cooldown: 60 })]); return Promise.resolve(ok({ syncStatus: 'SUCCESS' })) }
  await p.refreshPackage(tap(1))
  assert.deepEqual(calls.refreshPackage, [1, 1], 'user retry goes through immediately')
  assert.equal(byId(p, 1).refreshError, '')
  assert.equal(byId(p, 1).cooldown, 60)
  p.onUnload()
})

test('main shipment 401 session-recovered: no cooldown, retry allowed', async () => {
  const p = setup([], shipment())
  await p.onShow()
  handlers.refreshShipment = () => { calls.refresh++; return Promise.reject(failure({ statusCode: 401, sessionRecovered: true, message: '登录状态已恢复，请核对订单状态后重新操作' })) }
  await p.refresh()
  assert.equal(calls.refresh, 1)
  assert.equal(calls.getOrder, 2)
  assert.equal(p.data.cooldown, 0)
  assert.match(p.data.refreshError, /登录状态已恢复/)
  handlers.refreshShipment = () => { calls.refresh++; currentOrder = orderOf([], shipment({ cooldown: 60 })); return Promise.resolve(ok({ syncStatus: 'SUCCESS' })) }
  await p.refresh()
  assert.equal(calls.refresh, 2)
  assert.equal(p.data.refreshError, '')
  assert.equal(p.data.cooldown, 60)
  p.onUnload()
})

test('package 401 auth-expired: no cooldown, no re-read without a session, login hint shown', async () => {
  const p = setup([parcel(1)])
  await p.onShow()
  const epoch = requestUtil.getSessionEpoch()
  handlers.refreshPackageShipment = (o, id) => {
    calls.refreshPackage.push(id)
    return Promise.reject(failure({ statusCode: 401, authExpired: true, sessionEpoch: epoch, message: '登录状态已失效，请重新登录后核对订单状态，再决定是否操作' }))
  }
  await p.refreshPackage(tap(1))
  assert.equal(calls.getOrder, 1, 'no state re-read with a dead session')
  assert.equal(byId(p, 1).cooldown, 0)
  assert.match(byId(p, 1).refreshError, /登录状态已失效/)
  assert.equal(byId(p, 1).refreshing, false)
  p.onUnload()
})

test('package offline (unknown) + re-read shows not accepted: cooldown released', async () => {
  const p = setup([parcel(1)])
  await p.onShow()
  handlers.refreshPackageShipment = (o, id) => { calls.refreshPackage.push(id); return Promise.reject(failure({ networkFailure: true, message: 'request:fail timeout' })) }
  currentOrder = orderOf([parcel(1, { cooldown: 0 })])
  await p.refreshPackage(tap(1))
  assert.equal(calls.getOrder, 2, 'unknown outcome: state re-read before deciding cooldown')
  assert.equal(byId(p, 1).cooldown, 0, 'server shows no claim: no 60s penalty')
  assert.match(byId(p, 1).refreshError, /网络|timeout/)
  handlers.refreshPackageShipment = (o, id) => { calls.refreshPackage.push(id); currentOrder = orderOf([parcel(1, { cooldown: 60 })]); return Promise.resolve(ok({ syncStatus: 'SUCCESS' })) }
  await p.refreshPackage(tap(1))
  assert.deepEqual(calls.refreshPackage, [1, 1], 'retry allowed once known not accepted')
  p.onUnload()
})

test('package timeout (unknown) + re-read shows server accepted: cooldown is server remaining', async () => {
  const p = setup([parcel(1)])
  await p.onShow()
  handlers.refreshPackageShipment = (o, id) => { calls.refreshPackage.push(id); return Promise.reject(failure({ networkFailure: true, message: 'request:fail timeout' })) }
  currentOrder = orderOf([parcel(1, { cooldown: 42, syncStatus: 'PENDING' })])
  await p.refreshPackage(tap(1))
  assert.equal(byId(p, 1).cooldown, 42, 'server remaining wins over a fabricated 60')
  await p.refreshPackage(tap(1))
  assert.deepEqual(calls.refreshPackage, [1], 'retry blocked during server cooldown')
  advance(41)
  assert.equal(byId(p, 1).cooldown, 1)
  advance(1)
  assert.equal(byId(p, 1).cooldown, 0, 'countdown reaches zero by deadline')
  p.onUnload()
})

test('main offline (unknown) + re-read shows accepted: cooldown is server remaining', async () => {
  const p = setup([], shipment())
  await p.onShow()
  handlers.refreshShipment = () => { calls.refresh++; return Promise.reject(failure({ networkFailure: true, message: 'request:fail' })) }
  currentOrder = orderOf([], shipment({ cooldown: 42 }))
  await p.refresh()
  assert.equal(p.data.cooldown, 42)
  await p.refresh()
  assert.equal(calls.refresh, 1, 'no retry during server cooldown')
  advance(42)
  assert.equal(p.data.cooldown, 0)
  p.onUnload()
})

test('unknown outcome + re-read also fails: conservative 60s cooldown retained', async () => {
  const p = setup([parcel(1)])
  await p.onShow()
  handlers.refreshPackageShipment = (o, id) => { calls.refreshPackage.push(id); return Promise.reject(failure({ networkFailure: true, message: 'request:fail timeout' })) }
  handlers.getOrder = () => { calls.getOrder++; return Promise.reject(failure({ networkFailure: true, message: 'request:fail' })) }
  await p.refreshPackage(tap(1))
  assert.equal(calls.getOrder, 2, 're-read attempted once')
  assert.equal(byId(p, 1).cooldown, 60, 'cannot prove not-accepted: server limit protection retained')
  assert.match(byId(p, 1).refreshError, /timeout|网络/)
  await p.refreshPackage(tap(1))
  assert.deepEqual(calls.refreshPackage, [1])
  p.onUnload()
})

test('package rate limit: cooldown follows server remaining, not a fresh 60', async () => {
  const p = setup([parcel(1)])
  await p.onShow()
  handlers.refreshPackageShipment = (o, id) => { calls.refreshPackage.push(id); return Promise.reject(failure({ statusCode: 409, code: 'PACKAGE_TRACK_QUERY_LIMIT', message: '物流轨迹查询间隔至少为60秒，请稍后重试' })) }
  currentOrder = orderOf([parcel(1, { cooldown: 37 })])
  await p.refreshPackage(tap(1))
  assert.equal(calls.getOrder, 2)
  assert.equal(byId(p, 1).cooldown, 37)
  assert.match(byId(p, 1).refreshError, /60秒/)
  advance(37)
  assert.equal(byId(p, 1).cooldown, 0)
  p.onUnload()
})

test('main rate limit: cooldown follows server remaining', async () => {
  const p = setup([], shipment())
  await p.onShow()
  handlers.refreshShipment = () => { calls.refresh++; return Promise.reject(failure({ statusCode: 409, code: 'LOGISTICS_SYNC_LIMIT', message: '物流查询间隔至少60秒，请稍后再试' })) }
  currentOrder = orderOf([], shipment({ cooldown: 37 }))
  await p.refresh()
  assert.equal(p.data.cooldown, 37)
  assert.match(p.data.refreshError, /60秒/)
  p.onUnload()
})

test('rate limit + re-read fails: conservative cooldown retained', async () => {
  const p = setup([parcel(1)])
  await p.onShow()
  handlers.refreshPackageShipment = (o, id) => { calls.refreshPackage.push(id); return Promise.reject(failure({ statusCode: 409, code: 'PACKAGE_TRACK_QUERY_LIMIT', message: '物流轨迹查询间隔至少为60秒，请稍后重试' })) }
  handlers.getOrder = () => { calls.getOrder++; return Promise.reject(new Error('读取失败')) }
  await p.refreshPackage(tap(1))
  assert.equal(byId(p, 1).cooldown, 60)
  p.onUnload()
})

test('definite business rejection (not found): no cooldown imposed', async () => {
  const p = setup([parcel(1)], shipment())
  await p.onShow()
  handlers.refreshPackageShipment = (o, id) => { calls.refreshPackage.push(id); return Promise.reject(failure({ statusCode: 404, code: 'LOGISTICS_NOT_FOUND', message: '该包裹暂无已发货物流信息' })) }
  await p.refreshPackage(tap(1))
  assert.equal(byId(p, 1).cooldown, 0)
  assert.match(byId(p, 1).refreshError, /暂无已发货物流/)
  handlers.refreshShipment = () => { calls.refresh++; return Promise.reject(failure({ statusCode: 404, code: 'LOGISTICS_NOT_FOUND', message: '该订单暂无已发货物流信息' })) }
  await p.refresh()
  assert.equal(p.data.cooldown, 0)
  assert.match(p.data.refreshError, /暂无已发货物流/)
  p.onUnload()
})

test('server accepted but provider failed (FAILED): cooldown retained from server remaining', async () => {
  const p = setup([parcel(1)], shipment())
  await p.onShow()
  handlers.refreshPackageShipment = (o, id) => { calls.refreshPackage.push(id); currentOrder = orderOf([parcel(1, { cooldown: 58, syncStatus: 'FAILED' })], shipment()); return Promise.resolve(ok({ syncStatus: 'FAILED' })) }
  await p.refreshPackage(tap(1))
  assert.equal(byId(p, 1).cooldown, 58)
  assert.match(byId(p, 1).refreshError, /暂未返回有效轨迹/)
  handlers.refreshShipment = () => { calls.refresh++; currentOrder = orderOf([parcel(1, { cooldown: 58 })], shipment({ cooldown: 58 })); return Promise.resolve(ok({ syncStatus: 'FAILED' })) }
  await p.refresh()
  assert.equal(p.data.cooldown, 58)
  assert.match(p.data.refreshError, /暂未返回有效轨迹/)
  p.onUnload()
})

test('query succeeded but re-read fails: real failure reported, cooldown retained', async () => {
  const p = setup([parcel(1)], shipment())
  await p.onShow()
  handlers.refreshPackageShipment = (o, id) => { calls.refreshPackage.push(id); return Promise.resolve(ok({ syncStatus: 'SUCCESS' })) }
  handlers.getOrder = () => { calls.getOrder++; return Promise.reject(new Error('读取失败')) }
  await p.refreshPackage(tap(1))
  assert.match(byId(p, 1).refreshError, /列表刷新失败/)
  assert.equal(byId(p, 1).cooldown, 60)
  handlers.refreshShipment = () => { calls.refresh++; return Promise.resolve(ok({ syncStatus: 'SUCCESS' })) }
  await p.refresh()
  assert.match(p.data.refreshError, /列表刷新失败/)
  assert.equal(p.data.cooldown, 60)
  p.onUnload()
})

test('session-recovered but re-read fails: still no fabricated cooldown', async () => {
  const p = setup([parcel(1)])
  await p.onShow()
  handlers.refreshPackageShipment = (o, id) => { calls.refreshPackage.push(id); return Promise.reject(failure({ statusCode: 401, sessionRecovered: true, message: '登录状态已恢复，请核对订单状态后重新操作' })) }
  handlers.getOrder = () => { calls.getOrder++; return Promise.reject(new Error('读取失败')) }
  await p.refreshPackage(tap(1))
  assert.equal(byId(p, 1).cooldown, 0, 'known not-accepted stays unpenalised even if re-read fails')
  assert.match(byId(p, 1).refreshError, /登录状态已恢复/)
  p.onUnload()
})

test('401 with transient session-renewal failure: not accepted, no cooldown, no extra re-read', async () => {
  const p = setup([parcel(1)])
  await p.onShow()
  handlers.refreshPackageShipment = (o, id) => { calls.refreshPackage.push(id); return Promise.reject(failure({ authTransient: true, message: '网络异常，登录状态暂时无法确认，请检查网络后重试' })) }
  await p.refreshPackage(tap(1))
  assert.equal(calls.getOrder, 1)
  assert.equal(byId(p, 1).cooldown, 0)
  assert.match(byId(p, 1).refreshError, /登录状态暂时无法确认/)
  p.onUnload()
})

test('5xx (unknown) + re-read shows accepted: server remaining decides cooldown', async () => {
  const p = setup([], shipment())
  await p.onShow()
  handlers.refreshShipment = () => { calls.refresh++; return Promise.reject(failure({ statusCode: 502, message: '网关异常' })) }
  currentOrder = orderOf([], shipment({ cooldown: 51 }))
  await p.refresh()
  assert.equal(calls.getOrder, 2)
  assert.equal(p.data.cooldown, 51)
  assert.match(p.data.refreshError, /网关异常/)
  p.onUnload()
})

test('main shipment and package refresh concurrently: neither misreports list failure', async () => {
  const p = setup([parcel(1)], shipment())
  await p.onShow()
  const gateMain = deferred(), gatePkg = deferred()
  handlers.refreshShipment = () => { calls.refresh++; return gateMain.promise }
  handlers.refreshPackageShipment = (o, id) => { calls.refreshPackage.push(id); return gatePkg.promise }
  const reloads = []
  handlers.getOrder = () => { calls.getOrder++; const d = deferred(); reloads.push(d); return d.promise }
  const rMain = p.refresh()
  const rPkg = p.refreshPackage(tap(1))
  gatePkg.resolve(ok({ syncStatus: 'SUCCESS' }))
  await flush()
  gateMain.resolve(ok({ syncStatus: 'SUCCESS' }))
  await flush()
  currentOrder = orderOf([parcel(1, { cooldown: 60 })], shipment({ cooldown: 60 }))
  for (let i = 0; i < reloads.length; i++) { reloads[i].resolve(ok(structuredClone(currentOrder))); await flush() }
  await Promise.all([rMain, rPkg])
  assert.equal(p.data.refreshError, '')
  assert.equal(byId(p, 1).refreshError, '')
  assert.equal(p.data.cooldown, 60)
  assert.equal(byId(p, 1).cooldown, 60)
  assert.equal(calls.refresh, 1)
  assert.deepEqual(calls.refreshPackage, [1])
  p.onUnload()
})

// --- V5-B v2: account switch / logout session sync -----------------------
// Switching or logging out must be detected before any guard that reads
// the previous account's rows (in-flight locks, cooldowns), the previous
// account's packages / waybill / tracks / cooldown / in-flight state must
// be cleared synchronously, and a delayed old-account result (success,
// unknown failure, or a definitive 401) must never write into the new
// account's state or unlock its in-flight refresh.
function switchAccount(token = 'tok-2') {
  requestUtil.clearAuthSession()
  requestUtil.storeAuthSession({ accessToken: token, refreshToken: 'ref-' + token })
}
function newParcel(id, opts = {}) {
  const parcelRow = parcel(id, opts)
  parcelRow.packageNo = 'NEW-PKG-' + id
  parcelRow.trackingNo = 'NEW-SF' + id
  parcelRow.tracks = [{ time: 1700000100, type: 200001, description: '新账号轨迹' }]
  return parcelRow
}
function newShipment(opts = {}) {
  const ship = shipment(opts)
  ship.trackingNo = 'NEW-SF0'
  ship.tracks = [{ time: 1700000100, type: 200001, description: '新账号主单轨迹' }]
  return ship
}

test('v2 switch while visible: tap during old cooldown syncs first, clears old rows, sends no write', async () => {
  const p = setup([parcel(1, { cooldown: 60 })], shipment({ cooldown: 60 }))
  await p.onShow()
  assert.equal(byId(p, 1).cooldown, 60)
  switchAccount()
  currentOrder = orderOf([newParcel(1, { refreshSupported: false })], newShipment({ refreshSupported: false }))
  currentOrder.shipment.refreshSupported = false
  const tapPromise = p.refreshPackage(tap(1))
  assert.deepEqual(p.data.packageShipments, [], 'old packages cleared synchronously on session sync')
  assert.equal(p.data.shipment, null, 'old waybill cleared synchronously')
  assert.deepEqual(p.data.tracks, [], 'old tracks cleared synchronously')
  assert.equal(p.data.cooldown, 0, 'old cooldown cleared synchronously')
  await tapPromise
  assert.deepEqual(calls.refreshPackage, [], 'tap on the old row must not write under either account')
  assert.equal(calls.refresh, 0)
  assert.equal(byId(p, 1).trackingNo, 'NEW-SF1')
  assert.equal(byId(p, 1).cooldown, 0)
  assert.equal(p.data.shipment.trackingNo, 'NEW-SF0')
  p.onUnload()
})

test('v2 switch while visible: main refresh tap during old in-flight syncs and loads new account only', async () => {
  const p = setup([], shipment())
  await p.onShow()
  const gate = deferred()
  handlers.refreshShipment = () => { calls.refresh++; return gate.promise }
  const oldRefresh = p.refresh()
  assert.equal(p.data.refreshing, true)
  switchAccount()
  currentOrder = orderOf([], newShipment())
  currentOrder.shipment.refreshSupported = false
  await p.refresh()
  assert.equal(calls.refresh, 1, 'second tap must not send a write for the new account')
  assert.equal(p.data.shipment.trackingNo, 'NEW-SF0')
  assert.equal(p.data.refreshing, false)
  gate.resolve(ok({ syncStatus: 'SUCCESS', eta: { arrivalTime: 'OLD', deliveryExpendTimeDays: 9, mode: 'IN_TRANSIT' } }))
  await oldRefresh
  assert.equal(p.data.shipment.trackingNo, 'NEW-SF0', 'delayed old success must not overwrite new waybill')
  assert.equal(p.data.eta, null, 'delayed old ETA must not land on the new account')
  assert.equal(p.data.cooldown, 0, 'delayed old success must not impose its cooldown on the new account')
  assert.equal(p.topCooldownSeconds(), 0)
  p.onUnload()
})

test('v2 delayed package success after switch does not unlock or overwrite new in-flight refresh', async () => {
  const p = setup([parcel(1)])
  await p.onShow()
  const gates = []
  handlers.refreshPackageShipment = (o, id) => { calls.refreshPackage.push(id); const d = deferred(); gates.push(d); return d.promise }
  const oldRefresh = p.refreshPackage(tap(1))
  switchAccount()
  currentOrder = orderOf([newParcel(1)])
  await p.load(false) // sync clears old state; auto-refresh starts the new account query
  await flush()
  assert.equal(gates.length, 2, 'new account auto-refresh is in flight')
  assert.equal(byId(p, 1).refreshing, true)
  gates[0].resolve(ok({ syncStatus: 'SUCCESS', eta: { arrivalTime: 'OLD', deliveryExpendTimeDays: 9, mode: 'IN_TRANSIT' } }))
  await oldRefresh
  assert.equal(byId(p, 1).refreshing, true, 'old result must not unlock the new in-flight refresh')
  assert.equal(byId(p, 1).eta, null)
  assert.equal(byId(p, 1).cooldown, 0)
  assert.equal(byId(p, 1).refreshError, '')
  assert.equal(byId(p, 1).trackingNo, 'NEW-SF1')
  currentOrder = orderOf([newParcel(1, { cooldown: 60 })])
  gates[1].resolve(ok({ syncStatus: 'SUCCESS', eta: { arrivalTime: 'NEW', deliveryExpendTimeDays: 1, mode: 'IN_TRANSIT' } }))
  await flush(); await flush()
  assert.equal(byId(p, 1).refreshing, false)
  assert.equal(byId(p, 1).eta.arrivalTime, 'NEW')
  assert.equal(byId(p, 1).cooldown, 60)
  assert.deepEqual(calls.refreshPackage, [1, 1], 'one write per account, no replay')
  p.onUnload()
})

test('v2 delayed package auth-expired 401 after switch does not write error/cooldown onto new account', async () => {
  const p = setup([parcel(1)])
  await p.onShow()
  const oldEpoch = requestUtil.getSessionEpoch()
  const gates = []
  handlers.refreshPackageShipment = (o, id) => { calls.refreshPackage.push(id); const d = deferred(); gates.push(d); return d.promise }
  const oldRefresh = p.refreshPackage(tap(1))
  switchAccount()
  currentOrder = orderOf([newParcel(1)])
  await p.load(false)
  await flush()
  assert.equal(gates.length, 2)
  gates[0].reject(failure({ statusCode: 401, authExpired: true, sessionEpoch: oldEpoch, message: '登录状态已失效，请重新登录后核对订单状态，再决定是否操作' }))
  await oldRefresh
  assert.equal(byId(p, 1).refreshing, true, 'old 401 must not unlock the new in-flight refresh')
  assert.equal(byId(p, 1).refreshError, '', 'old 401 must not error the new account row')
  assert.equal(byId(p, 1).cooldown, 0)
  assert.equal(p.data.error, '')
  currentOrder = orderOf([newParcel(1, { cooldown: 60 })])
  gates[1].resolve(ok({ syncStatus: 'SUCCESS' }))
  await flush(); await flush()
  assert.equal(byId(p, 1).refreshError, '')
  assert.equal(byId(p, 1).cooldown, 60)
  p.onUnload()
})

test('v2 delayed main unknown failure after hide/switch/re-enter imposes no cooldown on new account', async () => {
  const p = setup([], shipment())
  await p.onShow()
  const gate = deferred()
  handlers.refreshShipment = () => { calls.refresh++; return gate.promise }
  const oldRefresh = p.refresh()
  p.onHide()
  switchAccount()
  currentOrder = orderOf([], newShipment())
  currentOrder.shipment.refreshSupported = false
  const showPromise = p.onShow()
  assert.equal(p.data.shipment, null, 're-enter clears the old waybill synchronously')
  assert.deepEqual(p.data.tracks, [])
  await showPromise
  assert.equal(p.data.shipment.trackingNo, 'NEW-SF0')
  gate.reject(failure({ networkFailure: true, message: 'request:fail timeout' }))
  await oldRefresh
  assert.equal(p.data.cooldown, 0)
  assert.equal(p.topCooldownSeconds(), 0, 'old unknown failure must not block the new account for 60s')
  assert.equal(p.data.refreshError, '')
  assert.equal(p.data.shipment.trackingNo, 'NEW-SF0')
  p.onUnload()
})

test('v2 delayed package failure while visible after switch syncs, clears and loads new account', async () => {
  const p = setup([parcel(1)], shipment())
  await p.onShow()
  const gate = deferred()
  handlers.refreshPackageShipment = (o, id) => { calls.refreshPackage.push(id); return gate.promise }
  const oldRefresh = p.refreshPackage(tap(1))
  switchAccount()
  currentOrder = orderOf([newParcel(1, { refreshSupported: false })], newShipment())
  currentOrder.shipment.refreshSupported = false
  gate.reject(failure({ networkFailure: true, message: 'request:fail timeout' }))
  await oldRefresh; await flush()
  assert.equal(byId(p, 1).trackingNo, 'NEW-SF1', 'page must not keep showing the old account after its result lands')
  assert.equal(byId(p, 1).refreshError, '')
  assert.equal(byId(p, 1).cooldown, 0)
  assert.equal(p.data.shipment.trackingNo, 'NEW-SF0')
  p.onUnload()
})

test('v2 logout while visible: re-enter clears synchronously, login error, then new login loads', async () => {
  const p = setup([parcel(1, { cooldown: 60 })], shipment({ cooldown: 60 }))
  await p.onShow()
  const reads = calls.getOrder
  requestUtil.clearAuthSession()
  const showPromise = p.onShow()
  assert.deepEqual(p.data.packageShipments, [], 'logout clears old packages synchronously')
  assert.equal(p.data.shipment, null)
  assert.deepEqual(p.data.tracks, [])
  assert.equal(p.data.cooldown, 0)
  await showPromise
  assert.match(p.data.error, /请先微信登录/)
  assert.equal(calls.getOrder, reads, 'no order read without a session')
  requestUtil.storeAuthSession({ accessToken: 'tok-3', refreshToken: 'ref-3' })
  currentOrder = orderOf([newParcel(1, { refreshSupported: false })])
  await p.onShow()
  assert.equal(p.data.error, '')
  assert.equal(byId(p, 1).trackingNo, 'NEW-SF1')
  assert.equal(byId(p, 1).cooldown, 0, 'old cooldown must not resurrect after re-login')
  p.onUnload()
})

test('v2 switch during a hung load: re-enter load supersedes it, late old order is inert', async () => {
  const p = setup([parcel(1)])
  const oldGate = deferred()
  let first = true
  handlers.getOrder = () => {
    calls.getOrder++
    if (first) { first = false; return oldGate.promise }
    return Promise.resolve(ok(structuredClone(currentOrder)))
  }
  const firstShow = p.onShow()
  await flush()
  switchAccount()
  currentOrder = orderOf([newParcel(1, { refreshSupported: false })])
  const secondShow = p.onShow()
  assert.deepEqual(p.data.packageShipments, [])
  await Promise.race([secondShow, new Promise((r) => setTimeout(r, 500))])
  assert.equal(byId(p, 1).trackingNo, 'NEW-SF1', 'new load must not queue behind the hung old-account load')
  oldGate.resolve(ok(orderOf([parcel(1)])))
  await firstShow; await flush()
  assert.equal(byId(p, 1).trackingNo, 'NEW-SF1', 'late old order must not overwrite the new account')
  assert.equal(calls.getOrder, 2)
  p.onUnload()
})

test('v2 two packages in flight across a switch: neither delayed result writes, no replay', async () => {
  const p = setup([parcel(1), parcel(2)])
  await p.onShow()
  const gates = { 1: deferred(), 2: deferred() }
  handlers.refreshPackageShipment = (o, id) => { calls.refreshPackage.push(id); return gates[id].promise }
  const r1 = p.refreshPackage(tap(1))
  const r2 = p.refreshPackage(tap(2))
  p.onHide()
  switchAccount()
  currentOrder = orderOf([newParcel(1, { refreshSupported: false }), newParcel(2, { refreshSupported: false })])
  await p.onShow()
  gates[1].resolve(ok({ syncStatus: 'SUCCESS', eta: { arrivalTime: 'OLD', deliveryExpendTimeDays: 9, mode: 'IN_TRANSIT' } }))
  gates[2].reject(failure({ statusCode: 409, code: 'PACKAGE_TRACK_QUERY_LIMIT', message: '物流轨迹查询间隔至少为60秒，请稍后重试' }))
  await Promise.all([r1, r2]); await flush()
  assert.deepEqual(calls.refreshPackage, [1, 2], 'exactly the two old writes, never replayed under the new account')
  assert.equal(byId(p, 1).eta, null)
  assert.equal(byId(p, 1).cooldown, 0)
  assert.equal(byId(p, 2).refreshError, '', 'old rate-limit failure must not error the new account row')
  assert.equal(byId(p, 2).cooldown, 0)
  assert.equal(byId(p, 2).trackingNo, 'NEW-SF2')
  p.onUnload()
})

test('v2 definitive 401 clearing the session clears the page and asks for login, no re-read', async () => {
  const p = setup([parcel(1)], shipment())
  await p.onShow()
  const epoch = requestUtil.getSessionEpoch()
  handlers.refreshPackageShipment = (o, id) => {
    calls.refreshPackage.push(id)
    requestUtil.clearAuthSession() // transport clears a definitively dead session
    return Promise.reject(failure({ statusCode: 401, authExpired: true, sessionEpoch: epoch, message: '登录状态已失效，请重新登录后核对订单状态，再决定是否操作' }))
  }
  await p.refreshPackage(tap(1))
  assert.deepEqual(p.data.packageShipments, [], 'dead session must not keep showing the old packages')
  assert.equal(p.data.shipment, null)
  assert.deepEqual(p.data.tracks, [])
  assert.equal(p.data.cooldown, 0)
  assert.match(p.data.error, /登录状态已失效/)
  assert.equal(calls.getOrder, 1, 'no state re-read without a session')
  assert.deepEqual(calls.refreshPackage, [1], 'write sent once, never replayed')
  p.onUnload()
})

test('v2 copy tracking after a switch never copies the old waybill', async () => {
  const p = setup([], shipment())
  await p.onShow()
  switchAccount()
  currentOrder = orderOf([], newShipment())
  currentOrder.shipment.refreshSupported = false
  p.copyTracking()
  assert.deepEqual(clipboard, [], 'old tracking number must not be copied after a switch')
  await flush(); await flush()
  assert.equal(p.data.shipment.trackingNo, 'NEW-SF0')
  p.copyTracking()
  assert.deepEqual(clipboard, ['NEW-SF0'])
  p.onUnload()
})

test('v2 switch during an in-flight order read: old order discarded, new account read automatically', async () => {
  const p = setup([parcel(1)])
  await p.onShow()
  const gate = deferred()
  handlers.getOrder = () => { calls.getOrder++; return gate.promise }
  const reloading = p.load(false)
  switchAccount()
  currentOrder = orderOf([newParcel(1, { refreshSupported: false })])
  handlers.getOrder = () => { calls.getOrder++; return Promise.resolve(ok(structuredClone(currentOrder))) }
  gate.resolve(ok(orderOf([parcel(1)]))) // response to the old account's read
  await reloading; await flush(); await flush()
  assert.equal(byId(p, 1).trackingNo, 'NEW-SF1')
  assert.equal(p.data.error, '')
  p.onUnload()
})

test('v2 logout during package refresh: delayed success clears page and asks for login', async () => {
  const p = setup([parcel(1)], shipment())
  await p.onShow()
  const gate = deferred()
  handlers.refreshPackageShipment = (o, id) => { calls.refreshPackage.push(id); return gate.promise }
  const oldRefresh = p.refreshPackage(tap(1))
  requestUtil.clearAuthSession()
  gate.resolve(ok({ syncStatus: 'SUCCESS', eta: { arrivalTime: 'OLD', deliveryExpendTimeDays: 9, mode: 'IN_TRANSIT' } }))
  await oldRefresh; await flush()
  assert.deepEqual(p.data.packageShipments, [])
  assert.equal(p.data.shipment, null)
  assert.match(p.data.error, /请先微信登录/)
  assert.deepEqual(calls.refreshPackage, [1], 'no replay after logout')
  p.onUnload()
})

test('v2 main definitive 401 clearing the session clears the page and asks for login', async () => {
  const p = setup([parcel(1)], shipment())
  await p.onShow()
  const epoch = requestUtil.getSessionEpoch()
  handlers.refreshShipment = () => {
    calls.refresh++
    requestUtil.clearAuthSession()
    return Promise.reject(failure({ statusCode: 401, authExpired: true, sessionEpoch: epoch, message: '登录状态已失效，请重新登录后核对订单状态，再决定是否操作' }))
  }
  await p.refresh()
  assert.equal(p.data.shipment, null)
  assert.deepEqual(p.data.packageShipments, [])
  assert.equal(p.data.cooldown, 0)
  assert.match(p.data.error, /登录状态已失效/)
  assert.equal(calls.getOrder, 1, 'no re-read without a session')
  assert.equal(calls.refresh, 1, 'write sent once, never replayed')
  p.onUnload()
})

test('v2 countdown tick after a switch syncs and loads the new account', async () => {
  const p = setup([parcel(1, { cooldown: 60 })], shipment({ cooldown: 60 }))
  await p.onShow()
  assert.ok(timers.length > 0, 'countdown running under the old account')
  switchAccount()
  currentOrder = orderOf([newParcel(1, { refreshSupported: false })])
  tick()
  assert.deepEqual(p.data.packageShipments, [], 'tick must not keep counting the old account cooldown')
  await flush(); await flush()
  assert.equal(byId(p, 1).trackingNo, 'NEW-SF1')
  assert.equal(byId(p, 1).cooldown, 0)
  p.onUnload()
})

test('v2 review repro: silent re-read paused, hide, switch, re-enter clears old packages synchronously', async () => {
  const p = setup([parcel(1), parcel(2)])
  await p.onShow()
  const gate = deferred()
  handlers.getOrder = () => { calls.getOrder++; return gate.promise }
  const silentReload = p.load(true) // old account re-read paused in flight
  await flush()
  p.onHide()
  switchAccount()
  currentOrder = orderOf([newParcel(1, { refreshSupported: false }), newParcel(2, { refreshSupported: false })])
  handlers.getOrder = () => { calls.getOrder++; return Promise.resolve(ok(structuredClone(currentOrder))) }
  const showPromise = p.onShow()
  assert.deepEqual(p.data.packageShipments, [], 'old PKG-1/2 must not stay on screen after re-enter')
  assert.equal(p.data.loading, true)
  await Promise.race([showPromise, new Promise((r) => setTimeout(r, 500))])
  assert.equal(byId(p, 1).trackingNo, 'NEW-SF1', 'new load must not queue behind the paused old re-read')
  assert.equal(byId(p, 2).trackingNo, 'NEW-SF2')
  gate.resolve(ok(orderOf([parcel(1), parcel(2)])))
  await silentReload; await flush()
  assert.equal(byId(p, 1).trackingNo, 'NEW-SF1', 'late old re-read must not overwrite the new account')
  assert.equal(byId(p, 2).trackingNo, 'NEW-SF2')
  p.onUnload()
})

test.after(() => {
  Date.now = realDateNow
  global.setInterval = realSetInterval
  global.clearInterval = realClearInterval
})
