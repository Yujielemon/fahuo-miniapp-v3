// B1-24: auth refresh fault tolerance. Loads the real miniapp modules with a
// mocked wx (storage + request/uploadFile) and controllable deferreds.
const test = require('node:test')
const assert = require('node:assert/strict')
const path = require('node:path')
const root = path.resolve(__dirname, '../miniprogram')

const ACCESS = 'fahuo_consumer_access_token'
const REFRESH = 'fahuo_consumer_refresh_token'
const storage = new Map()
let calls = []        // {kind,url,method,auth,data}
let handler = null    // (call) => {statusCode,data} | {fail} | Promise thereof
let modals = []       // queued showModal results; default confirm
let modalLog = []
let navigations = []
let toasts = []
let paymentCalls = 0

global.wx = {
  getStorageSync: k => storage.get(k),
  setStorageSync: (k, v) => storage.set(k, v),
  removeStorageSync: k => storage.delete(k),
  request(opts) { dispatch('request', opts) },
  uploadFile(opts) { dispatch('upload', opts) },
  showModal(opts) {
    modalLog.push(opts)
    const r = modals.length ? modals.shift() : { confirm: true }
    if (opts.success) opts.success(r)
  },
  showToast: o => toasts.push(o),
  navigateTo: o => navigations.push(o.url),
  reLaunch: o => navigations.push(o.url),
  redirectTo: o => navigations.push(o.url),
  stopPullDownRefresh() {},
  login: o => o.success({ code: 'wx-code' }),
  requestPayment: o => { paymentCalls++; o.fail({ errMsg: 'requestPayment:fail cancel' }) },
}
function dispatch(kind, opts) {
  const call = {
    kind,
    url: opts.url.replace(/^.*\/api\/v1/, ''),
    method: opts.method || 'POST',
    auth: (opts.header && opts.header.Authorization) || '',
    data: opts.data || opts.formData || {},
  }
  calls.push(call)
  Promise.resolve()
    .then(() => handler(call))
    .then(r => {
      if (r && r.fail) opts.fail({ errMsg: r.fail })
      else opts.success({ statusCode: r.statusCode, data: r.data })
    })
}
const ok = data => ({ statusCode: 200, data: { code: 'SUCCESS', data } })
const http = (statusCode, code, message) => ({ statusCode, data: { code, message } })
const unauthorized = () => http(401, 'UNAUTHORIZED', '请先登录或登录状态已过期')
const refreshOk = (a, r) => ok({ accessToken: a, refreshToken: r })
function deferred() {
  let resolve
  const promise = new Promise(r => { resolve = r })
  return { promise, resolve }
}
const tick = () => new Promise(r => setImmediate(r))

function freshModules() {
  for (const key of Object.keys(require.cache)) {
    if (key.startsWith(root)) delete require.cache[key]
  }
  return {
    request: require(root + '/utils/request'),
    shareApi: require(root + '/api/share-order'),
    sharePayment: require(root + '/utils/share-payment'),
  }
}
function setup(h) {
  storage.clear(); calls = []; modals = []; modalLog = []; navigations = []; toasts = []; paymentCalls = 0
  storage.set(ACCESS, 'access-1'); storage.set(REFRESH, 'refresh-1')
  handler = h
  return freshModules()
}
function page(file) {
  let config
  global.Page = x => { config = x }
  delete require.cache[require.resolve(root + file)]
  require(root + file)
  return { ...config, data: structuredClone(config.data), setData(v) { Object.assign(this.data, v) } }
}
const count = (url, method) => calls.filter(c => c.url === url && (!method || c.method === method)).length
const refreshCount = () => count('/auth/wechat/refresh')

// --- refresh failure classification ---------------------------------------

for (const [name, refreshResult] of [
  ['network failure', { fail: 'request:fail network error' }],
  ['timeout', { fail: 'request:fail timeout' }],
  ['5xx', http(503, 'SERVICE_UNAVAILABLE', '服务暂时不可用')],
  ['429', http(429, 'TOO_MANY_REQUESTS', '请求过于频繁')],
]) {
  test(`refresh ${name}: session kept, retry prompt, no clear`, async () => {
    const { request } = setup(c => c.url === '/auth/wechat/refresh' ? refreshResult : unauthorized())
    await assert.rejects(request.request({ url: '/consumer/me', method: 'GET' }),
      e => e.authTransient === true && /重试/.test(e.message))
    assert.equal(storage.get(ACCESS), 'access-1')
    assert.equal(storage.get(REFRESH), 'refresh-1')
    assert.equal(count('/consumer/me'), 1)
    assert.equal(refreshCount(), 1)
  })
}

test('refresh 401 definitive: only current session cleared, authExpired', async () => {
  const { request } = setup(c => c.url === '/auth/wechat/refresh'
    ? http(401, 'CONSUMER_REFRESH_INVALID', '刷新令牌无效或已过期') : unauthorized())
  await assert.rejects(request.request({ url: '/consumer/me', method: 'GET' }),
    e => e.authExpired === true && /重新登录/.test(e.message))
  assert.equal(storage.get(ACCESS), undefined)
  assert.equal(storage.get(REFRESH), undefined)
})

test('upload refresh network failure keeps session; definitive clears', async () => {
  let m = setup(c => c.kind === 'upload' ? unauthorized() : { fail: 'request:fail network error' })
  await assert.rejects(m.request.uploadFile({ url: '/consumer/me/avatar', filePath: '/tmp/a.png' }),
    e => e.authTransient === true)
  assert.equal(storage.get(ACCESS), 'access-1')

  m = setup(c => c.kind === 'upload' ? unauthorized()
    : http(401, 'CONSUMER_REFRESH_INVALID', '刷新令牌无效或已过期'))
  await assert.rejects(m.request.uploadFile({ url: '/consumer/me/avatar', filePath: '/tmp/a.png' }),
    e => e.authExpired === true)
  assert.equal(storage.get(ACCESS), undefined)
})

test('403 permission denied is not token expiry: no refresh, no clear', async () => {
  const { request } = setup(() => http(403, 'FORBIDDEN', '没有执行此操作的权限'))
  await assert.rejects(request.request({ url: '/consumer/me', method: 'GET' }),
    e => e.statusCode === 403 && !e.authExpired)
  assert.equal(refreshCount(), 0)
  assert.equal(storage.get(ACCESS), 'access-1')
})

test('anonymous skipAuthHeader 401 never refreshes or clears session', async () => {
  const { request } = setup(() => unauthorized())
  await assert.rejects(request.request({
    url: '/consumer/share-analytics', method: 'POST', skipAuthHeader: true, data: {},
  }), e => e.statusCode === 401)
  assert.equal(refreshCount(), 0)
  assert.equal(storage.get(ACCESS), 'access-1')
})

// --- concurrency / rotation / single retry --------------------------------

test('concurrent 401s share one refresh, each retries once with new token', async () => {
  const gate = deferred()
  const { request } = setup(c => {
    if (c.url === '/auth/wechat/refresh') return gate.promise.then(() => refreshOk('access-2', 'refresh-2'))
    return c.auth === 'Bearer access-2' ? ok({ url: c.url }) : unauthorized()
  })
  const pending = ['/a', '/b', '/c'].map(url => request.request({ url, method: 'GET' }))
  await tick(); await tick()
  assert.equal(refreshCount(), 1)
  gate.resolve()
  const results = await Promise.all(pending)
  assert.equal(results.length, 3)
  assert.equal(refreshCount(), 1)
  for (const url of ['/a', '/b', '/c']) assert.equal(count(url), 2)
  assert.equal(storage.get(ACCESS), 'access-2')
})

test('late 401 after rotation reuses new token, no second refresh', async () => {
  const late = deferred()
  const { request } = setup(c => {
    if (c.url === '/auth/wechat/refresh') return refreshOk('access-2', 'refresh-2')
    if (c.url === '/slow' && c.auth === 'Bearer access-1') return late.promise.then(unauthorized)
    return c.auth === 'Bearer access-2' ? ok({}) : unauthorized()
  })
  const slow = request.request({ url: '/slow', method: 'GET' })
  await request.request({ url: '/fast', method: 'GET' }) // triggers the one refresh
  assert.equal(refreshCount(), 1)
  late.resolve()
  await slow
  assert.equal(refreshCount(), 1, 'late 401 must not refresh again')
  const slowCalls = calls.filter(c => c.url === '/slow')
  assert.equal(slowCalls.length, 2)
  assert.equal(slowCalls[1].auth, 'Bearer access-2')
})

test('retry after refresh that 401s again clears session, retries at most once', async () => {
  const { request } = setup(c => c.url === '/auth/wechat/refresh'
    ? refreshOk('access-2', 'refresh-2') : unauthorized())
  await assert.rejects(request.request({ url: '/consumer/me', method: 'GET' }),
    e => e.authExpired === true)
  assert.equal(count('/consumer/me'), 2)
  assert.equal(refreshCount(), 1)
  assert.equal(storage.get(ACCESS), undefined)
})

test('logout + switch account: late 401 cannot clear or resend under new session', async () => {
  const late = deferred()
  const { request } = setup(c => c.url === '/slow' ? late.promise.then(unauthorized) : ok({}))
  const slow = request.request({ url: '/slow', method: 'GET' })
  await tick()
  request.clearAuthSession()
  request.storeAuthSession({ accessToken: 'access-B', refreshToken: 'refresh-B' })
  late.resolve()
  await assert.rejects(slow)
  assert.equal(count('/slow'), 1, 'old request must not be resent')
  assert.equal(refreshCount(), 0)
  assert.equal(storage.get(ACCESS), 'access-B')
  assert.equal(storage.get(REFRESH), 'refresh-B')
})

test('switch account during refresh: late refresh cannot overwrite new session', async () => {
  const gate = deferred()
  const { request } = setup(c => {
    if (c.url === '/auth/wechat/refresh') return gate.promise.then(() => refreshOk('access-2', 'refresh-2'))
    return unauthorized()
  })
  const pending = request.request({ url: '/consumer/me', method: 'GET' })
  await tick(); await tick()
  assert.equal(refreshCount(), 1)
  request.clearAuthSession()
  request.storeAuthSession({ accessToken: 'access-B', refreshToken: 'refresh-B' })
  gate.resolve()
  await assert.rejects(pending)
  assert.equal(count('/consumer/me'), 1, 'old request must not be resent under new account')
  assert.equal(storage.get(ACCESS), 'access-B')
  assert.equal(storage.get(REFRESH), 'refresh-B')
})

// --- share-order writes: never replayed, explicit recovery ----------------

const shareWrites = [
  ['create', api => api.createShareOrder({ shareCode: 'X' }), '/consumer/share-orders'],
  ['confirm-price', api => api.confirmSharePrice(7), '/consumer/share-orders/7/confirm-price'],
  ['cancel', api => api.cancelShareOrder(7), '/consumer/share-orders/7/cancel'],
  ['start-payment', api => api.startSharePayment(7), '/consumer/share-orders/7/payments/wechat'],
  ['mock-pay', api => api.mockSharePaySuccess(7), '/consumer/share-orders/7/payments/mock-success'],
]
for (const [name, invoke, url] of shareWrites) {
  test(`share write ${name} 401: not replayed, session recovered, user re-decides`, async () => {
    const { shareApi } = setup(c => c.url === '/auth/wechat/refresh'
      ? refreshOk('access-2', 'refresh-2') : unauthorized())
    await assert.rejects(invoke(shareApi),
      e => e.sessionRecovered === true && /核对/.test(e.message))
    assert.equal(count(url, 'POST'), 1, 'write must be sent exactly once')
    assert.equal(refreshCount(), 1)
    assert.equal(storage.get(ACCESS), 'access-2')
  })
}

test('share write 401 + refresh definitive: cleared, authExpired, sent once', async () => {
  const { shareApi } = setup(c => c.url === '/auth/wechat/refresh'
    ? http(401, 'CONSUMER_REFRESH_INVALID', '刷新令牌无效或已过期') : unauthorized())
  await assert.rejects(shareApi.createShareOrder({ shareCode: 'X' }),
    e => e.authExpired === true && /重新登录/.test(e.message) && /核对/.test(e.message))
  assert.equal(count('/consumer/share-orders', 'POST'), 1)
  assert.equal(storage.get(ACCESS), undefined)
})

test('share write 401 + refresh transient: session kept, sent once', async () => {
  const { shareApi } = setup(c => c.url === '/auth/wechat/refresh'
    ? { fail: 'request:fail timeout' } : unauthorized())
  await assert.rejects(shareApi.cancelShareOrder(7), e => e.authTransient === true)
  assert.equal(count('/consumer/share-orders/7/cancel', 'POST'), 1)
  assert.equal(storage.get(ACCESS), 'access-1')
})

test('share payment 401: launch sent once, cashier never opened', async () => {
  const { sharePayment } = setup(c => c.url === '/auth/wechat/refresh'
    ? refreshOk('access-2', 'refresh-2') : unauthorized())
  await assert.rejects(sharePayment.payShareOrder(7, '10.00', 'PENDING_PAYMENT'),
    e => e.sessionRecovered === true)
  assert.equal(count('/consumer/share-orders/7/payments/wechat', 'POST'), 1)
  assert.equal(paymentCalls, 0)
})

test('share payment result unknown: status queried, launch not repeated', async () => {
  const { sharePayment } = setup(c => {
    if (c.url.endsWith('/payments/wechat')) return ok({
      shareOrderId: 7, status: 'PENDING_PAYMENT', purpose: 'INITIAL', amountDue: '10.00',
      paymentReady: true, timeStamp: '1700000000', nonceStr: 'n', package: 'prepay_id=x',
      signType: 'RSA', paySign: 's',
    })
    if (c.url.endsWith('/payment-status')) return ok({ shareOrderId: 7, status: 'PENDING_REVIEW', canPay: false })
    return unauthorized()
  })
  const status = await sharePayment.payShareOrder(7, '10.00', 'PENDING_PAYMENT')
  assert.equal(status.status, 'PENDING_REVIEW')
  assert.equal(count('/consumer/share-orders/7/payments/wechat', 'POST'), 1)
  assert.equal(count('/consumer/share-orders/7/payment-status', 'GET'), 1)
  assert.equal(paymentCalls, 1)
})

// --- page-level recovery entry + order-detail tracks ----------------------

test('share-detail cancel authExpired offers re-login entry, cancel sent once', async () => {
  setup(c => {
    if (c.url === '/consumer/share-orders/7' && c.method === 'GET') return ok({
      id: 7, status: 'PENDING_PAYMENT', productName: '鞋', canCancel: true,
      amountInput: '10.00', shareOrderNo: 'S7', createdAt: '2026-12-30T10:00:00',
    })
    if (c.url === '/auth/wechat/refresh') return http(401, 'CONSUMER_REFRESH_INVALID', '刷新令牌无效或已过期')
    return unauthorized()
  })
  const p = page('/pages/share-detail/index.js')
  p.id = '7'
  await p.refresh()
  assert.ok(p.data.order, 'order loaded')
  p.data.order = { ...p.data.order, canCancel: true }
  modals = [{ confirm: true }, { confirm: true }] // cancel confirm, then re-login modal
  await p.cancelShare()
  assert.equal(count('/consumer/share-orders/7/cancel', 'POST'), 1)
  assert.ok(modalLog.some(m => /登录/.test(m.title + m.content)), 'explicit re-login prompt')
  assert.ok(navigations.includes('/pages/account/index'), 're-login entry navigates to account')
})

test('share-order submit authExpired offers re-login entry, create sent once', async () => {
  setup(c => c.url === '/auth/wechat/refresh'
    ? http(401, 'CONSUMER_REFRESH_INVALID', '刷新令牌无效或已过期') : unauthorized())
  const p = page('/pages/share-order/index.js')
  p._entrySeq = 1
  p.setData({
    code: 'X', amount: '10.00', selectedSkuId: 5, manualVisible: false, selectedAddressId: 3,
    addresses: [{ id: 3, recipientName: '张三', phone: '13800000000', province: '山东', city: '济南', district: '历下', detailAddress: '路1号' }],
    link: { productName: '鞋', variants: [{ skuId: 5, label: '黑 M', available: true }] },
  })
  modals = [{ confirm: true }, { confirm: true }] // submit confirm, then re-login modal
  await p.submit()
  assert.equal(count('/consumer/share-orders', 'POST'), 1)
  assert.ok(modalLog.some(m => /登录/.test(m.title + m.content)), 'explicit re-login prompt')
  assert.ok(navigations.includes('/pages/account/index'))
})

test('order-detail tracks: illegal/empty/out-of-range times degrade, legal kept', async () => {
  const legal = 1700000000
  setup(c => {
    if (c.url.startsWith('/consumer/orders/')) return ok({
      orderNo: 'NO1', orderStatus: 'SHIPPED', paymentStatus: 'PAID',
      shipment: { trackingNo: 'T1', tracks: [
        { time: legal, description: '运输中' },
        { time: null, description: 'a' },
        { time: undefined, description: 'b' },
        { time: 'not-a-time', description: 'c' },
        { time: '', description: 'd' },
        { time: 0, description: 'e' },
        { time: -5, description: 'f' },
        { time: 1e20, description: 'g' },
        { time: NaN, description: 'h' },
        null,
      ] },
    })
    return ok(null)
  })
  const p = page('/pages/order-detail/index.js')
  p.orderNo = 'NO1'
  await p.loadOrder()
  assert.equal(p.data.error, '')
  const tracks = p.data.order.shipment.tracks
  assert.equal(tracks[0].displayTime,
    new Date(legal * 1000 + 8 * 3600000).toISOString().slice(0, 19).replace('T', ' '))
  for (const t of tracks.slice(1)) assert.equal(t.displayTime, '时间待同步')
})

test('order-detail REFUNDED label stays 已全额退款 (partial refund does not set REFUNDED)', async () => {
  setup(c => c.url.startsWith('/consumer/orders/')
    ? ok({ orderNo: 'NO1', orderStatus: 'REFUNDED', paymentStatus: 'PAID', shipment: null })
    : ok(null))
  const p = page('/pages/order-detail/index.js')
  p.orderNo = 'NO1'
  await p.loadOrder()
  assert.equal(p.data.statusLabel, '已全额退款')
})

// --- Issue #91: share-detail token rotation vs account switch -------------

const shareOrder7 = extra => ({
  id: 7, status: 'PENDING_PAYMENT', productName: '鞋', canCancel: true,
  amountInput: '10.00', shareOrderNo: 'S7', createdAt: '2026-12-30T10:00:00', ...extra,
})

test('#91 repro: first GET 401, one refresh, second GET success shows order', async () => {
  setup(c => {
    if (c.url === '/auth/wechat/refresh') return refreshOk('access-2', 'refresh-2')
    if (c.url === '/consumer/share-orders/7' && c.method === 'GET') {
      return c.auth === 'Bearer access-2' ? ok(shareOrder7()) : unauthorized()
    }
    return unauthorized()
  })
  const p = page('/pages/share-detail/index.js')
  p.id = '7'
  await p.refresh()
  assert.equal(refreshCount(), 1)
  assert.equal(count('/consumer/share-orders/7', 'GET'), 2)
  assert.equal(p.data.error, '')
  assert.ok(p.data.order, 'order must be shown after same-session rotation')
  assert.equal(p.data.order.id, 7)
  assert.equal(p.data.order.shareOrderNo, 'S7')
  assert.equal(storage.get(ACCESS), 'access-2')
  assert.equal(p.token, 'access-2', 'page-held token updated to rotated token')
})

test('#91 session epoch: rotation keeps epoch, store/clear bump it', async () => {
  const { request } = setup(c => {
    if (c.url === '/auth/wechat/refresh') return refreshOk('access-2', 'refresh-2')
    return c.auth === 'Bearer access-2' ? ok({}) : unauthorized()
  })
  const before = request.getSessionEpoch()
  await request.request({ url: '/consumer/me', method: 'GET' })
  assert.equal(request.getSessionEpoch(), before, 'same-session rotation must not bump epoch')
  request.storeAuthSession({ accessToken: 'access-B', refreshToken: 'refresh-B' })
  assert.equal(request.getSessionEpoch(), before + 1)
  request.clearAuthSession()
  assert.equal(request.getSessionEpoch(), before + 2)
})

test('#91 old account success arriving late is discarded, re-read under new account', async () => {
  const gate = deferred()
  const { request } = setup(c => {
    if (c.url === '/consumer/share-orders/7' && c.method === 'GET') {
      if (c.auth === 'Bearer access-1') return gate.promise.then(() => ok(shareOrder7({ shareOrderNo: 'S7-OLD' })))
      return http(404, 'SHARE_ORDER_NOT_FOUND', '未找到该分享单')
    }
    return unauthorized()
  })
  const p = page('/pages/share-detail/index.js')
  p.id = '7'
  const pending = p.refresh()
  await tick()
  request.clearAuthSession()
  request.storeAuthSession({ accessToken: 'access-B', refreshToken: 'refresh-B' })
  gate.resolve()
  await pending
  assert.equal(p.data.order, null, 'old account order must not be echoed')
  assert.equal(p.data.error, '未找到该分享单')
  assert.equal(count('/consumer/share-orders/7', 'GET'), 2, 're-read once under new account')
  assert.equal(modalLog.length, 0)
  assert.equal(toasts.length, 0)
})

test('#91 hidden page: late success discarded, onShow re-reads', async () => {
  const gate = deferred()
  let first = true
  setup(c => {
    if (c.url === '/consumer/share-orders/7' && c.method === 'GET') {
      if (first) { first = false; return gate.promise.then(() => ok(shareOrder7())) }
      return ok(shareOrder7())
    }
    return unauthorized()
  })
  const p = page('/pages/share-detail/index.js')
  p.id = '7'
  const pending = p.refresh()
  await tick()
  p.onHide()
  gate.resolve()
  await pending
  assert.equal(p.data.order, null)
  assert.equal(toasts.length, 0)
  assert.equal(modalLog.length, 0)
  await p.onShow()
  assert.ok(p.data.order)
  assert.equal(p.data.error, '')
})

test('#91 unloaded page: late success discarded without prompts', async () => {
  const gate = deferred()
  setup(c => c.url === '/consumer/share-orders/7'
    ? gate.promise.then(() => ok(shareOrder7())) : unauthorized())
  const p = page('/pages/share-detail/index.js')
  p.id = '7'
  const pending = p.refresh()
  await tick()
  p.onUnload()
  gate.resolve()
  await pending
  assert.equal(p.data.order, null)
  assert.equal(toasts.length, 0)
  assert.equal(modalLog.length, 0)
})

test('#91 two reads returning out of order: newer result wins', async () => {
  const gate = deferred()
  let first = true
  setup(c => {
    if (c.url === '/consumer/share-orders/7' && c.method === 'GET') {
      if (first) { first = false; return gate.promise.then(() => ok(shareOrder7({ shareOrderNo: 'S7-OLD' }))) }
      return ok(shareOrder7({ shareOrderNo: 'S7-NEW' }))
    }
    return unauthorized()
  })
  const p = page('/pages/share-detail/index.js')
  p.id = '7'
  const stale = p.refresh()
  await tick()
  await p.refresh()
  assert.equal(p.data.order.shareOrderNo, 'S7-NEW')
  gate.resolve()
  await stale
  assert.equal(p.data.order.shareOrderNo, 'S7-NEW', 'stale read must not overwrite newer order')
  assert.equal(p.data.error, '')
})

test('#91 refresh verifies actual order id, wrong id not displayed', async () => {
  setup(c => c.url === '/consumer/share-orders/7'
    ? ok(shareOrder7({ id: 999, shareOrderNo: 'S999' })) : unauthorized())
  const p = page('/pages/share-detail/index.js')
  p.id = '7'
  await p.refresh()
  assert.equal(p.data.order, null)
  assert.equal(p.data.error, '未找到该分享单')
})

test('#91 GET definitive auth failure: re-login error, session cleared', async () => {
  setup(c => c.url === '/auth/wechat/refresh'
    ? http(401, 'CONSUMER_REFRESH_INVALID', '刷新令牌无效或已过期') : unauthorized())
  const p = page('/pages/share-detail/index.js')
  p.id = '7'
  await p.refresh()
  assert.equal(p.data.order, null)
  assert.match(p.data.error, /重新登录/)
  assert.equal(refreshCount(), 1)
  assert.equal(count('/consumer/share-orders/7', 'GET'), 1)
  assert.equal(storage.get(ACCESS), undefined)
})

test('#91 GET transient refresh failure: session kept, retry error', async () => {
  setup(c => c.url === '/auth/wechat/refresh' ? { fail: 'request:fail timeout' } : unauthorized())
  const p = page('/pages/share-detail/index.js')
  p.id = '7'
  await p.refresh()
  assert.equal(p.data.order, null)
  assert.match(p.data.error, /重试/)
  assert.equal(storage.get(ACCESS), 'access-1')
})

test('#91 double-tap cancel during confirm modal submits exactly once', async () => {
  setup(c => {
    if (c.url === '/consumer/share-orders/7' && c.method === 'GET') return ok(shareOrder7())
    if (c.url === '/consumer/share-orders/7/cancel') return ok(shareOrder7({ status: 'CANCELLED' }))
    return unauthorized()
  })
  const p = page('/pages/share-detail/index.js')
  p.id = '7'
  await p.refresh()
  const originalModal = global.wx.showModal
  const gate = deferred()
  global.wx.showModal = opts => { modalLog.push(opts); gate.promise.then(() => opts.success({ confirm: true })) }
  try {
    const firstTap = p.cancelShare()
    const secondTap = p.cancelShare()
    gate.resolve()
    await Promise.all([firstTap, secondTap])
  } finally {
    global.wx.showModal = originalModal
  }
  assert.equal(count('/consumer/share-orders/7/cancel', 'POST'), 1)
})

test('#91 page write 401: sent once, session recovered, order re-read and shown', async () => {
  setup(c => {
    if (c.url === '/auth/wechat/refresh') return refreshOk('access-2', 'refresh-2')
    if (c.url === '/consumer/share-orders/7/cancel') return unauthorized()
    if (c.url === '/consumer/share-orders/7' && c.method === 'GET') {
      return c.auth === 'Bearer access-2' || c.auth === 'Bearer access-1'
        ? ok(shareOrder7()) : unauthorized()
    }
    return unauthorized()
  })
  const p = page('/pages/share-detail/index.js')
  p.id = '7'
  await p.refresh()
  modals = [{ confirm: true }]
  await p.cancelShare()
  assert.equal(count('/consumer/share-orders/7/cancel', 'POST'), 1, 'write must not be replayed')
  assert.equal(refreshCount(), 1)
  assert.ok(toasts.some(t => /核对/.test(t.title)), 'user told to verify before re-acting')
  assert.ok(p.data.order, 'order re-read after recovery')
  assert.equal(p.data.error, '')
  assert.equal(p.token, 'access-2')
})

test('#91 old session write 401 arriving after switch: no old prompt, no replay', async () => {
  const gate = deferred()
  const { request } = setup(c => {
    if (c.url === '/consumer/share-orders/7/cancel') return gate.promise.then(unauthorized)
    if (c.url === '/consumer/share-orders/7' && c.method === 'GET') {
      return c.auth === 'Bearer access-1' ? ok(shareOrder7())
        : http(404, 'SHARE_ORDER_NOT_FOUND', '未找到该分享单')
    }
    return unauthorized()
  })
  const p = page('/pages/share-detail/index.js')
  p.id = '7'
  await p.refresh()
  modals = [{ confirm: true }]
  const pending = p.cancelShare()
  await tick(); await tick()
  request.clearAuthSession()
  request.storeAuthSession({ accessToken: 'access-B', refreshToken: 'refresh-B' })
  gate.resolve()
  await pending
  assert.equal(count('/consumer/share-orders/7/cancel', 'POST'), 1)
  assert.equal(refreshCount(), 0)
  assert.equal(modalLog.length, 1, 'only the cancel confirm modal, no old-session re-login prompt')
  assert.equal(toasts.length, 0)
  assert.equal(p.data.order, null)
  assert.equal(p.data.error, '未找到该分享单')
})

test('#91 action after same-session rotation proceeds once; after switch it does not submit', async () => {
  const { request } = setup(c => {
    if (c.url === '/consumer/share-orders/7/cancel') return ok(shareOrder7({ status: 'CANCELLED' }))
    if (c.url === '/consumer/share-orders/7' && c.method === 'GET') {
      return c.auth === 'Bearer access-B'
        ? http(404, 'SHARE_ORDER_NOT_FOUND', '未找到该分享单') : ok(shareOrder7())
    }
    return unauthorized()
  })
  const p = page('/pages/share-detail/index.js')
  p.id = '7'
  await p.refresh()
  // Same-session rotation performed elsewhere: storage rotated, epoch unchanged.
  storage.set(ACCESS, 'access-2'); storage.set(REFRESH, 'refresh-2')
  modals = [{ confirm: true }]
  await p.cancelShare()
  assert.equal(count('/consumer/share-orders/7/cancel', 'POST'), 1)
  assert.equal(calls.find(c => c.url.endsWith('/cancel')).auth, 'Bearer access-2')

  // Account switch: tapping the old order must not submit under the new account.
  await p.refresh()
  assert.ok(p.data.order)
  request.clearAuthSession()
  request.storeAuthSession({ accessToken: 'access-B', refreshToken: 'refresh-B' })
  modals = [{ confirm: true }]
  await p.cancelShare()
  assert.equal(count('/consumer/share-orders/7/cancel', 'POST'), 1, 'no submit under new account')
  assert.equal(p.data.order, null)
  assert.equal(p.data.error, '未找到该分享单')
})

test('#91 hidden page: late write success shows no toast and does not re-read', async () => {
  const gate = deferred()
  setup(c => {
    if (c.url === '/consumer/share-orders/7/cancel') return gate.promise.then(() => ok(shareOrder7({ status: 'CANCELLED' })))
    if (c.url === '/consumer/share-orders/7' && c.method === 'GET') return ok(shareOrder7())
    return unauthorized()
  })
  const p = page('/pages/share-detail/index.js')
  p.id = '7'
  await p.refresh()
  modals = [{ confirm: true }]
  const pending = p.cancelShare()
  await tick(); await tick()
  p.onHide()
  gate.resolve()
  await pending
  assert.equal(count('/consumer/share-orders/7/cancel', 'POST'), 1)
  assert.equal(count('/consumer/share-orders/7', 'GET'), 1, 'no re-read while hidden')
  assert.equal(toasts.length, 0)
  assert.equal(p.data.order, null)
})
