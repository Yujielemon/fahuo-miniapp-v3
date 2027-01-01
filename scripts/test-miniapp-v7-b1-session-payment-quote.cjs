// V7 batch 1 regression: session isolation, share payment binding and
// pricing-quote identity (C01, C02, C03, C04, C05, V7-001, V7-002,
// V7-004, V7-005, V7-008, V7-027). Loads the real miniapp modules with a
// mocked wx (storage + request) and controllable deferred responses.
// Behaviour assertions only; no source-string checks.
const test = require('node:test')
const assert = require('node:assert/strict')
const path = require('node:path')
const root = path.resolve(__dirname, '../miniprogram')

let db = {}
let route = null
let def = null
let toasts = []
let launches = 0
let setStorageHook = null
let removeStorageHook = null

global.wx = {
  getStorageSync: k => db[k],
  setStorageSync: (k, v) => { if (setStorageHook) setStorageHook(k, v); db[k] = v },
  removeStorageSync: k => { if (removeStorageHook) removeStorageHook(k); delete db[k] },
  request: o => route(o),
  uploadFile: o => route(o),
  showToast: o => toasts.push(o.title),
  showModal: o => o.success && o.success({ confirm: true }),
  login: o => o.success({ code: 'mock-code' }),
  navigateTo() {}, reLaunch() {}, redirectTo() {}, navigateBack() {},
  pageScrollTo() {}, stopPullDownRefresh() {},
  getPrivacySetting: o => o.success({ needAuthorization: false }),
  requestPayment: o => { launches++; o.fail({ errMsg: 'requestPayment:fail cancel' }) },
}
global.Page = o => { def = o }
global.Component = o => { def = o }

const ok = (o, data) => o.success({ statusCode: 200, data: { code: 'SUCCESS', data } })
const http = (o, statusCode, code, message) => o.success({ statusCode, data: { code, message } })
const tick = () => new Promise(setImmediate)
const token = x => ({ accessToken: x, refreshToken: x + 'r' })

function freshAuth() {
  for (const key of Object.keys(require.cache)) if (key.startsWith(root)) delete require.cache[key]
  db = {}; toasts = []; launches = 0; setStorageHook = null; removeStorageHook = null
  wx.requestPayment = o => { launches++; o.fail({ errMsg: 'requestPayment:fail cancel' }) }
  wx.pageScrollTo = () => {}
  return require(root + '/utils/request')
}
function page(name) {
  delete require.cache[root + '/pages/' + name + '/index.js']
  require(root + '/pages/' + name + '/index')
  return {
    ...def,
    data: structuredClone(def.data),
    setData(x) {
      // Combo: B3 field-level setData uses WeChat path syntax
      // (products[0].priceLabel, confirmation.items[0].imageFailed);
      // resolve paths like the real runtime instead of splitting on '.'.
      for (const [k, v] of Object.entries(x)) {
        const parts = k.replace(/\[(\d+)\]/g, '.$1').split('.')
        let target = this.data
        for (const part of parts.slice(0, -1)) target = target[part]
        target[parts[parts.length - 1]] = v
      }
    },
  }
}
function component(name) {
  delete require.cache[root + '/components/' + name + '/index.js']
  require(root + '/components/' + name + '/index')
  const d = def
  return { ...d, data: structuredClone(d.data), setData(x) { Object.assign(this.data, x) }, ...d.methods }
}

// ---- V7-004 / C04: same-account rotation is not an account change ----

test('V7-004 account profile survives same-account token rotation', async () => {
  const auth = freshAuth()
  auth.storeAuthSession(token('a'))
  let n = 0
  route = o => o.url.endsWith('/refresh') ? ok(o, token('a2'))
    : (++n === 1 ? http(o, 401, 'UNAUTHORIZED') : ok(o, { customerNo: 'A', displayName: '甲' }))
  const p = page('account')
  await p.loadProfile()
  assert.equal(p.data.error, '')
  assert.equal(p.data.profile.customerNo, 'A')
  assert.equal(auth.getAccessToken(), 'a2')
})

test('V7-004 account profile result is discarded after a real switch', async () => {
  const auth = freshAuth()
  auth.storeAuthSession(token('a'))
  let pending
  route = o => { pending = o }
  const p = page('account')
  const task = p.loadProfile()
  await tick()
  auth.storeAuthSession(token('b'))
  ok(pending, { customerNo: 'A', displayName: '甲' })
  await task
  assert.equal(p.data.profile, null)
})

test('C04 order detail and aftersale survive rotation, discard on switch', async () => {
  const auth = freshAuth()
  auth.storeAuthSession(token('a'))
  let n = 0
  route = o => {
    if (o.url.endsWith('/refresh')) return ok(o, token('a2'))
    if (o.url.includes('/aftersale')) return ok(o, { id: 9, status: 'PENDING' })
    return ++n === 1 ? http(o, 401, 'UNAUTHORIZED')
      : ok(o, { orderNo: 'O1', orderStatus: 'SHIPPED', paymentStatus: 'PAID' })
  }
  const p = page('order-detail'); p.orderNo = 'O1'
  await p.loadOrder()
  assert.equal(p.data.error, '')
  assert.equal(p.data.order.orderNo, 'O1')
  assert.equal(p.data.aftersaleLoaded, true)

  let pending
  route = o => { pending = o }
  const p2 = page('order-detail'); p2.orderNo = 'O1'
  const task = p2.loadOrder()
  await tick()
  auth.storeAuthSession(token('b'))
  ok(pending, { orderNo: 'O1', orderStatus: 'SHIPPED', paymentStatus: 'PAID' })
  await task
  assert.equal(p2.data.order, null)
  assert.match(p2.data.error, /已变化/)
})

test('V7-004 bottom-nav badge survives rotation and transient failure', async () => {
  const auth = freshAuth()
  auth.storeAuthSession(token('a'))
  const c = component('bottom-nav')
  c.data.cartCount = 3
  let n = 0
  route = o => o.url.endsWith('/refresh') ? ok(o, token('a2'))
    : (++n === 1 ? http(o, 401, 'UNAUTHORIZED') : ok(o, { totalQuantity: 5 }))
  await c.refreshCartCount()
  assert.equal(c.data.cartCount, 5)
  route = o => o.fail({ errMsg: 'network down' })
  await c.refreshCartCount()
  assert.equal(c.data.cartCount, 5, 'transient failure must not fake zero')
  auth.clearAuthSession()
  await c.refreshCartCount()
  assert.equal(c.data.cartCount, 0)
})

// ---- V7-005: account write callbacks stay inert for the next account ----

test('V7-005 late save failure does not pollute the next account', async () => {
  const auth = freshAuth()
  auth.storeAuthSession(token('a'))
  const p = page('account')
  p.data.loggedIn = true
  p.data.profile = { customerNo: 'A', displayName: '甲', avatarUrl: 'x', phoneBound: true }
  p.data.nicknameDraft = '甲改名'
  let pending
  route = o => { pending = o }
  const task = p.saveProfile()
  await tick()
  auth.clearAuthSession()
  auth.storeAuthSession(token('b'))
  // B starts its own save: new op owns the flag.
  p._saveOp = (p._saveOp || 0) + 1
  p.data.profileSaving = true
  http(pending, 500, 'X', 'A-save-failed')
  await task
  assert.notEqual(p.data.error, 'A-save-failed')
  assert.equal(p.data.profileSaving, true, "old finally must not clear B's flag")
})

test('V7-005 logout resets write flags and inerts late callbacks', async () => {
  const auth = freshAuth()
  auth.storeAuthSession(token('a'))
  const p = page('account')
  p.data.loggedIn = true
  p.data.profile = { customerNo: 'A', displayName: '甲', avatarUrl: 'x', phoneBound: true }
  p.data.nicknameDraft = '甲改名'
  let pending
  route = o => { if (o.url.includes('/logout')) return ok(o, {}); pending = o }
  const task = p.saveProfile()
  await tick()
  await p.doLogout()
  assert.equal(p.data.profileSaving, false)
  assert.equal(p.data.nicknameDraft, '')
  http(pending, 500, 'X', 'A-save-failed')
  await task
  assert.equal(p.data.error, '')
})

// ---- V7-008: token pair never mixes accounts on storage failure ----

test('V7-008 failed second write rolls back to the old pair', () => {
  const auth = freshAuth()
  auth.storeAuthSession(token('old'))
  let failOnce = true
  setStorageHook = k => {
    if (k.includes('refresh') && failOnce) { failOnce = false; throw Error('quota') }
  }
  assert.throws(() => auth.storeAuthSession(token('new')), /quota/)
  assert.equal(auth.getAccessToken(), 'old')
  assert.equal(auth.getRefreshToken(), 'oldr')
})

test('V7-008 unrecoverable write failure leaves no usable mixed pair', () => {
  const auth = freshAuth()
  auth.storeAuthSession(token('old'))
  const epoch = auth.getSessionEpoch()
  setStorageHook = k => { if (k.includes('refresh')) throw Error('quota') }
  assert.throws(() => auth.storeAuthSession(token('new')), /quota/)
  const pair = auth.getAccessToken() + '/' + auth.getRefreshToken()
  assert.ok(pair === 'old/oldr' || pair === '/', 'pair must be consistent, got ' + pair)
  assert.equal(auth.getSessionEpoch(), epoch, 'failed store must not bump epoch')
})

test('V7-008 clear with failing removal still makes the session unusable', () => {
  const auth = freshAuth()
  auth.storeAuthSession(token('a'))
  removeStorageHook = () => { throw Error('storage broken') }
  auth.clearAuthSession()
  assert.equal(auth.getAccessToken(), '')
  assert.equal(auth.getRefreshToken(), '')
  removeStorageHook = null
  auth.storeAuthSession(token('b'))
  assert.equal(auth.getAccessToken(), 'b')
})

// ---- C01: checkout draft isolation ----

function checkoutRoute(auth) {
  return o => {
    if (o.url.includes('/orders') && o.method === 'POST') { checkoutRoute.lastBody = o.data; return ok(o, { orderNo: 'N1' }) }
    return ok(o, {
      items: [], addresses: [{ id: 5 }], selectedAddress: { id: 5 },
      checkoutOwner: auth.getAccessToken().startsWith('b') ? '1:1' : '1:2',
      canCreateOrder: true, confirmationFingerprint: 'a'.repeat(64),
    })
  }
}

test('C01 remark does not survive logout then another login', async () => {
  const auth = freshAuth()
  auth.storeAuthSession(token('b'))
  route = checkoutRoute(auth)
  const p = page('checkout')
  await p.loadConfirmation()
  p.inputRemark({ detail: { value: 'B-only' } })
  auth.clearAuthSession()
  await p.loadConfirmation()
  assert.equal(p.data.remark, '')
  assert.equal(p.data.selectedAddressId, null)
  auth.storeAuthSession(token('c'))
  await p.loadConfirmation()
  assert.equal(p.data.remark, '')
  assert.equal(p._owner, '1:2')
})

test('C01 remark survives same-account rotation but not a switch', async () => {
  const auth = freshAuth()
  auth.storeAuthSession(token('b'))
  route = checkoutRoute(auth)
  const p = page('checkout')
  await p.loadConfirmation()
  p.inputRemark({ detail: { value: 'keep-me' } })
  // rotation: refresh replaces tokens, epoch unchanged
  route = o => o.url.endsWith('/refresh') ? ok(o, token('b2')) : checkoutRoute(auth)(o)
  db.fahuo_consumer_access_token = 'b2'; db.fahuo_consumer_refresh_token = 'b2r'
  await p.loadConfirmation()
  assert.equal(p.data.remark, 'keep-me')
  auth.storeAuthSession(token('c'))
  route = checkoutRoute(auth)
  await p.loadConfirmation()
  assert.equal(p.data.remark, '')
})

// ---- C03: delayed share-entry auto-login ----

test('C03 late auto-login does not overwrite a newer session', async () => {
  const auth = freshAuth()
  const p = page('share-order')
  let pending
  route = o => { pending = o }
  const task = p.ensureLogin()
  await tick()
  auth.storeAuthSession(token('new'))
  ok(pending, token('old'))
  await task
  assert.equal(auth.getAccessToken(), 'new')
})

test('C03 late auto-login does not resurrect a logged-out session', async () => {
  const auth = freshAuth()
  auth.storeAuthSession(token('a'))
  auth.clearAuthSession()
  const p = page('share-order')
  let pending
  route = o => { pending = o }
  const task = p.ensureLogin()
  await tick()
  auth.clearAuthSession()
  ok(pending, token('old'))
  await assert.rejects(task, /登录状态已变化/)
  assert.equal(auth.getAccessToken(), '')
})

test('C03 share form draft is cleared when returning under another account', async () => {
  const auth = freshAuth()
  auth.storeAuthSession(token('a'))
  route = o => o.url.includes('/share-links/')
    ? ok(o, { valid: true, productName: '鞋', variants: [{ skuId: 1, label: '黑 42', available: true }] })
    : ok(o, [])
  const p = page('share-order')
  await p.load('CODE1')
  p.inputAmount({ detail: { value: '88' } })
  p.inputRemark({ detail: { value: 'A-remark' } })
  p.onHide()
  auth.storeAuthSession(token('b'))
  await p.onShow()
  await tick(); await tick()
  assert.equal(p.data.amount, '')
  assert.equal(p.data.remark, '')
})

// ---- C02 / V7-027: share payment binding and re-entry ----

const launchBody = {
  shareOrderId: 7, status: 'PENDING_PAYMENT', purpose: 'INITIAL', amountDue: 10,
  paymentReady: true, timeStamp: '1', nonceStr: 'x', package: 'prepay_id=mock',
  signType: 'RSA', paySign: 'mock',
}

test('C02 logout during prepay launches cashier zero times', async () => {
  const auth = freshAuth()
  auth.storeAuthSession(token('a'))
  let pending
  route = o => o.url.endsWith('/wechat') ? pending = o : ok(o, { shareOrderId: 7, canPay: false })
  const { payShareOrder } = require(root + '/utils/share-payment')
  const task = payShareOrder(7, '10', 'PENDING_PAYMENT')
  await tick()
  auth.clearAuthSession()
  ok(pending, launchBody)
  await assert.rejects(task, /登录状态已变化/)
  assert.equal(launches, 0)
})

test('C02 account switch during prepay launches cashier zero times', async () => {
  const auth = freshAuth()
  auth.storeAuthSession(token('a'))
  let pending
  route = o => o.url.endsWith('/wechat') ? pending = o : ok(o, { shareOrderId: 7, canPay: false })
  const { payShareOrder } = require(root + '/utils/share-payment')
  const task = payShareOrder(7, '10', 'PENDING_PAYMENT')
  await tick()
  auth.storeAuthSession(token('b'))
  ok(pending, launchBody)
  await assert.rejects(task, /登录状态已变化/)
  assert.equal(launches, 0)
})

test('C02 entry change during prepay launches cashier zero times', async () => {
  const auth = freshAuth()
  auth.storeAuthSession(token('a'))
  let pending, current = true
  route = o => o.url.endsWith('/wechat') ? pending = o : ok(o, { shareOrderId: 7, canPay: false })
  const { payShareOrder } = require(root + '/utils/share-payment')
  const task = payShareOrder(7, '10', 'PENDING_PAYMENT', () => current)
  await tick()
  current = false
  ok(pending, launchBody)
  await assert.rejects(task, /登录状态已变化/)
  assert.equal(launches, 0)
})

test('C02 same-account rotation during prepay still launches once', async () => {
  const auth = freshAuth()
  auth.storeAuthSession(token('a'))
  let pending
  route = o => o.url.endsWith('/wechat') ? pending = o
    : ok(o, { shareOrderId: 7, canPay: false, status: 'PENDING_REVIEW' })
  const { payShareOrder } = require(root + '/utils/share-payment')
  const task = payShareOrder(7, '10', 'PENDING_PAYMENT')
  await tick()
  db.fahuo_consumer_access_token = 'a2'; db.fahuo_consumer_refresh_token = 'a2r'
  ok(pending, launchBody)
  const status = await task
  assert.equal(launches, 1)
  assert.equal(status.status, 'PENDING_REVIEW')
})

test('C02 logout during cashier stops polling under the new session', async () => {
  const auth = freshAuth()
  auth.storeAuthSession(token('a'))
  let polls = 0
  wx.requestPayment = o => { launches++; auth.clearAuthSession(); o.success({}) }
  route = o => o.url.endsWith('/wechat') ? ok(o, launchBody)
    : (polls++, ok(o, { shareOrderId: 7, canPay: false }))
  const { payShareOrder } = require(root + '/utils/share-payment')
  await assert.rejects(payShareOrder(7, '10', 'PENDING_PAYMENT'), /登录状态已变化/)
  assert.equal(launches, 1)
  assert.equal(polls, 0)
})

test('V7-027 hanging prepay plus repeat clicks starts payment once', async () => {
  const auth = freshAuth()
  auth.storeAuthSession(token('a'))
  const starts = []
  route = o => o.url.endsWith('/wechat') ? starts.push(o) : ok(o, { shareOrderId: 7, canPay: false })
  const { payShareOrder } = require(root + '/utils/share-payment')
  const a = payShareOrder(7, '10', 'PENDING_PAYMENT')
  const b = payShareOrder(7, '10', 'PENDING_PAYMENT')
  await tick()
  assert.equal(starts.length, 1)
  ok(starts[0], launchBody)
  await Promise.all([a, b])
  assert.equal(launches, 1)
  // After settling, a deliberate retry is allowed again.
  route = o => o.url.endsWith('/wechat') ? (starts.push(o), ok(o, launchBody))
    : ok(o, { shareOrderId: 7, canPay: false })
  await payShareOrder(7, '10', 'PENDING_PAYMENT')
  assert.equal(starts.length, 2)
})

test('V7-027 share-detail hide/show during hanging payment starts once', async () => {
  const auth = freshAuth()
  auth.storeAuthSession(token('a'))
  const starts = []
  const row = { id: 7, status: 'PENDING_PAYMENT', amountDue: 10, canPay: true }
  route = o => o.url.endsWith('/wechat') ? starts.push(o) : ok(o, row)
  const p = page('share-detail'); p.onLoad({ id: 7 })
  await p.onShow()
  const a = p.payShare()
  p.onHide()
  await p.onShow()
  const b = p.payShare()
  await tick()
  assert.equal(starts.length, 1)
  starts.forEach(o => o.fail({ errMsg: 'mock' }))
  await Promise.allSettled([a, b])
})

test('V7-027 share-detail confirm lock survives hide/show and new instance', async () => {
  const auth = freshAuth()
  auth.storeAuthSession(token('a'))
  const confirms = []
  const row = {
    id: 7, status: 'PRICE_CONFIRMING', amountDue: 10, payableAmount: 110,
    paidAmount: 100, canConfirmPrice: true, canPay: false,
  }
  route = o => o.url.endsWith('/confirm-price') ? confirms.push(o) : ok(o, row)
  const p = page('share-detail'); p.onLoad({ id: 7 })
  const sharedDef = def
  await p.onShow()
  const a = p.confirmPrice({ currentTarget: { dataset: { accept: 'true' } } })
  await tick(); await tick()
  p.onHide()
  // A fresh page instance shares the same module (and its lock table).
  const p2 = { ...sharedDef, data: structuredClone(sharedDef.data),
    setData(x) { Object.assign(this.data, x) } }
  p2.onLoad({ id: 7 })
  await p2.onShow()
  const b = p2.confirmPrice({ currentTarget: { dataset: { accept: 'true' } } })
  await tick(); await tick()
  assert.equal(confirms.length, 1)
  ok(confirms[0], { ...row, status: 'PRICE_CONFIRMING', canPay: true, canConfirmPrice: false })
  await Promise.allSettled([a, b])
})

// ---- V7-001: expired credential quote refreshes instead of guest price ----

test('V7-001 quote 401 refreshes once and retries as the customer', async () => {
  const auth = freshAuth()
  auth.storeAuthSession(token('expired'))
  const seenAuth = []
  let quotes = 0
  route = o => {
    if (o.url.endsWith('/refresh')) return ok(o, token('fresh'))
    seenAuth.push((o.header && o.header.Authorization) || '')
    quotes++
    return quotes === 1 ? http(o, 401, 'UNAUTHORIZED')
      : ok(o, { items: [{ productId: 1, skuId: 2, unitPrice: 50, priceAvailable: true }] })
  }
  const { quotePrices } = require(root + '/api/pricing')
  const result = await quotePrices([{ skuId: 2, quantity: 1 }])
  assert.equal(result.data.items[0].unitPrice, 50)
  assert.deepEqual(seenAuth, ['Bearer expired', 'Bearer fresh'])
})

test('V7-001 guest quote sends no credential and does not refresh', async () => {
  freshAuth()
  let refreshes = 0
  const seenAuth = []
  route = o => {
    if (o.url.endsWith('/refresh')) { refreshes++; return ok(o, token('x')) }
    seenAuth.push((o.header && o.header.Authorization) || '')
    return ok(o, { items: [{ productId: 1, skuId: 2, unitPrice: 99, priceAvailable: true }] })
  }
  const { quotePrices } = require(root + '/api/pricing')
  const result = await quotePrices([{ skuId: 2, quantity: 1 }])
  assert.equal(result.data.items[0].unitPrice, 99)
  assert.deepEqual(seenAuth, [''])
  assert.equal(refreshes, 0)
})

test('V7-001 definitive refresh failure surfaces authExpired, no guest price', async () => {
  const auth = freshAuth()
  auth.storeAuthSession(token('expired'))
  route = o => o.url.endsWith('/refresh')
    ? http(o, 401, 'CONSUMER_REFRESH_INVALID', 'refresh invalid')
    : http(o, 401, 'UNAUTHORIZED')
  const { quotePrices } = require(root + '/api/pricing')
  await assert.rejects(quotePrices([{ skuId: 2, quantity: 1 }]),
    e => e.authExpired === true)
  assert.equal(auth.getAccessToken(), '')
})

// ---- V7-002 / C05: home price lifecycle ----

function homeRoute(price) {
  return o => o.url.endsWith('/catalog')
    ? ok(o, { items: [{ id: 1, representativeSku: { id: 2 } }], hasMore: false })
    : ok(o, { items: [{ productId: 1, skuId: 2, unitPrice: price, priceAvailable: true }] })
}

test('C05 hiding during quote re-quotes on return instead of sticking', async () => {
  const auth = freshAuth()
  auth.storeAuthSession(token('a'))
  let pending, prices = 0
  route = o => o.url.endsWith('/catalog')
    ? ok(o, { items: [{ id: 1, representativeSku: { id: 2 } }], hasMore: false })
    : (prices++, pending = o)
  const p = page('index')
  const task = p.refreshCatalog()
  await tick(); await tick()
  p.onHide()
  ok(pending, { items: [{ productId: 1, skuId: 2, unitPrice: 17, priceAvailable: true }] })
  await task
  route = homeRoute(17)
  const before = prices
  p.onShow()
  await tick(); await tick(); await tick()
  assert.ok(prices >= before, 'return must finish the quote')
  assert.equal(p.data.products[0].priceLabel, '¥17.00')
  assert.equal(p.data.loading, false)
})

test('V7-002 account switch re-quotes, same-account return does not', async () => {
  const auth = freshAuth()
  auth.storeAuthSession(token('a'))
  let prices = 0
  route = o => { if (!o.url.endsWith('/catalog')) prices++; return homeRoute(50)(o) }
  const p = page('index')
  await p.refreshCatalog()
  assert.equal(p.data.products[0].priceLabel, '¥50.00')
  p._scrollTop = 420
  let scrolled = null
  wx.pageScrollTo = o => { scrolled = o.scrollTop }
  p.onHide(); p.onShow()
  await tick(); await tick()
  assert.equal(prices, 1, 'same session return must not re-quote')
  assert.equal(scrolled, 420, 'scroll position preserved')
  p.onHide()
  auth.storeAuthSession(token('b'))
  route = o => { if (!o.url.endsWith('/catalog')) prices++; return homeRoute(99)(o) }
  p.onShow()
  await tick(); await tick(); await tick()
  assert.equal(p.data.products[0].priceLabel, '¥99.00')
  assert.equal(prices, 2)
  p.onHide()
  auth.clearAuthSession()
  route = o => { if (!o.url.endsWith('/catalog')) prices++; return homeRoute(120)(o) }
  p.onShow()
  await tick(); await tick(); await tick()
  assert.equal(p.data.products[0].priceLabel, '¥120.00', 'logout re-quotes as guest')
})

test('V7-002 rapid account flips settle on the latest session price', async () => {
  const auth = freshAuth()
  auth.storeAuthSession(token('a'))
  route = homeRoute(50)
  const p = page('index')
  await p.refreshCatalog()
  assert.equal(p.data.products[0].priceLabel, '¥50.00')
  p.onHide()
  auth.storeAuthSession(token('b'))
  let pending
  route = o => { pending = o }
  p.onShow()
  await tick()
  auth.storeAuthSession(token('c'))
  // B's quote returns late; it must be discarded and re-quoted for C.
  route = homeRoute(33)
  ok(pending, { items: [{ productId: 1, skuId: 2, unitPrice: 99, priceAvailable: true }] })
  await tick(); await tick(); await tick(); await tick()
  assert.equal(p.data.products[0].priceLabel, '¥33.00')
})
