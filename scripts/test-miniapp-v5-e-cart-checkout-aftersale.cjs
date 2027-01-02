// V5 E (R26-R30): cart business-rejection retention + account isolation,
// keyed add-cart pending scope, checkout recovery GET session renewal and
// pending-key survival, aftersale submit vs pull-down refresh ordering.
// Writes are counted in every scenario: refresh/recovery never replays one.
const test = require('node:test')
const assert = require('node:assert/strict')
const path = require('node:path')
const root = path.resolve(__dirname, '../miniprogram')
const storage = new Map()
let toasts = [], modals = [], navs = [], redirects = [], stopRefresh = 0
let modalResult = { confirm: true, content: '质量问题' }
let redirectHandler = o => { redirects.push(o.url); if (o.success) o.success() }
let requestHandler = null, requestCalls = []
global.wx = {
  getStorageSync: k => storage.get(k),
  setStorageSync: (k, v) => storage.set(k, v),
  removeStorageSync: k => storage.delete(k),
  showToast: o => toasts.push(o.title),
  showModal: o => { modals.push(o); if (o.success) o.success(modalResult) },
  navigateTo: o => navs.push(o.url),
  navigateBack: () => {},
  redirectTo: o => redirectHandler(o),
  reLaunch: o => navs.push(o.url),
  stopPullDownRefresh() { stopRefresh++ },
  setClipboardData() {},
  request(opts) {
    const call = { url: opts.url.replace(/^.*\/api\/v1/, ''), method: opts.method || 'GET', auth: (opts.header && opts.header.Authorization) || '' }
    requestCalls.push(call)
    Promise.resolve().then(() => requestHandler(call)).then(r => {
      if (r && r.fail) opts.fail({ errMsg: r.fail })
      else opts.success({ statusCode: r.statusCode, data: r.data })
    })
  },
}
const req = require(root + '/utils/request')
const orderApi = require(root + '/api/order')
const originalFindOrderByRequest = orderApi.findOrderByRequest
const ok = data => ({ code: 'SUCCESS', data })
const tick = () => new Promise(r => setImmediate(r))
function deferred() { let resolve, reject; const promise = new Promise((r, j) => { resolve = r; reject = j }); return { promise, resolve, reject } }
function page(file) {
  let config
  global.Page = x => { config = x }
  delete require.cache[require.resolve(root + file)]
  require(root + file)
  return { ...config, data: structuredClone(config.data), setData(v) { Object.assign(this.data, v) } }
}
const loginAs = t => req.storeAuthSession({ accessToken: t, refreshToken: t + '-r' })
function reset(t) {
  storage.clear(); toasts = []; modals = []; navs = []; redirects = []; stopRefresh = 0
  requestCalls = []; requestHandler = null; modalResult = { confirm: true, content: '质量问题' }
  redirectHandler = o => { redirects.push(o.url); if (o.success) o.success() }
  if (t) loginAs(t)
}
const httpError = (statusCode, code, message) => Object.assign(new Error(message), { statusCode, code })

// ---------- cart ----------
const cartRow = { itemId: 2, productId: 1, skuId: 3, quantity: 1, selected: true, sellable: true, priceAvailable: true, stockLevel:'LOW_STOCK',stockAvailable:true, unitPrice: 8, lineAmount: 8, priceSource: 'SKU_BASE', colorName: '红', sizeName: 'S' }
const cartData = items => ({ items, itemCount: items.length, selectedItemCount: items.filter(x => x.selected).length, selectedQuantity: items.filter(x => x.selected).reduce((s, x) => s + x.quantity, 0), selectedStockAvailable: true, selectedPriceAvailable: true, selectedAmount: 8, pricingStatus: 'READY' })

test('cart: definitive business rejection keeps readable cart and explicit reason, blocks writes until reload', async () => {
  reset('a1'); const api = require(root + '/api/cart'); let writes = 0, reads = 0
  api.getCart = () => (reads++, Promise.resolve(ok(cartData([cartRow]))))
  api.updateCartItemQuantity = () => (writes++, Promise.reject(httpError(409, 'CART_STOCK_INSUFFICIENT', '目标规格库存不足，请先减少数量')))
  const p = page('/pages/cart/index.js'); p._hidden = false; await p.loadCart()
  assert.equal(p.data.cart.canCheckout, true)
  const done = await p.changeQuantity({ currentTarget: { dataset: { id: 2, delta: 1 } } })
  assert.equal(done, false); assert.equal(writes, 1)
  assert.ok(p.data.cart, 'cart must stay readable after a business rejection')
  assert.equal(p.data.cart.items[0].itemId, 2)
  assert.match(p.data.error, /库存不足/)
  assert.equal(p.data.cart.canCheckout, false, 'stale retained cart must not check out before reload')
  // Further writes are blocked while stale; a successful reload restores use.
  await p.changeQuantity({ currentTarget: { dataset: { id: 2, delta: 1 } } })
  assert.equal(writes, 1, 'no write against the stale retained cart')
  await p.loadCart()
  assert.equal(p.data.error, ''); assert.equal(p.data.cart.canCheckout, true)
  api.updateCartItemQuantity = () => (writes++, Promise.resolve(ok(cartData([{ ...cartRow, quantity: 2 }]))))
  await p.changeQuantity({ currentTarget: { dataset: { id: 2, delta: 1 } } })
  assert.equal(writes, 2); assert.equal(p.data.cart.items[0].quantity, 2)
})

test('cart: unknown mutation result still clears cart and asks to verify (no readable stale state)', async () => {
  reset('a1'); const api = require(root + '/api/cart'); let writes = 0
  api.getCart = () => Promise.resolve(ok(cartData([cartRow])))
  api.updateCartItemSelection = () => (writes++, Promise.reject(new Error('network timeout')))
  const p = page('/pages/cart/index.js'); p._hidden = false; await p.loadCart()
  await p.toggleItem({ currentTarget: { dataset: { id: 2 } } })
  assert.equal(writes, 1); assert.equal(p.data.cart, null); assert.match(p.data.error, /核实/)
})

test('cart: reload failure keeps same-account cart readable with reason; checkout re-reads and does not navigate on failure', async () => {
  reset('a1'); const api = require(root + '/api/cart'); let reads = 0
  api.getCart = () => ++reads === 1 ? Promise.resolve(ok(cartData([cartRow]))) : Promise.reject(httpError(503, '', '服务暂时不可用'))
  const p = page('/pages/cart/index.js'); p._hidden = false; await p.loadCart()
  await p.loadCart()
  assert.ok(p.data.cart); assert.equal(p.data.cart.items.length, 1)
  assert.match(p.data.error, /服务暂时不可用/); assert.equal(p.data.cart.canCheckout, false)
  await p.checkout()
  assert.deepEqual(navs, [], 'failed re-read must not navigate to checkout with stale cart')
  api.getCart = () => Promise.resolve(ok(cartData([cartRow])))
  await p.checkout()
  assert.deepEqual(navs, ['/pages/checkout/index'], 'unchanged fresh cart may proceed')
})

test('cart: account switch never shows old cart, during load or after a rejected write', async () => {
  reset('a1'); const api = require(root + '/api/cart'); let writes = 0
  api.getCart = () => Promise.resolve(ok(cartData([cartRow])))
  const p = page('/pages/cart/index.js'); p._hidden = false; await p.loadCart()
  assert.equal(p.data.cart.items.length, 1)
  // Switch, then start a load whose response is still in flight.
  loginAs('b1'); const d = deferred(); api.getCart = () => d.promise
  const loading = p.loadCart()
  assert.equal(p.data.cart, null, 'old-account cart must be dropped immediately on switch')
  d.resolve(ok(cartData([]))); await loading
  assert.equal(p.data.cart.items.length, 0)
  // Switch during a write that then gets a business rejection: re-read new
  // account, never retain the old cart, never replay the write.
  reset('a1'); api.getCart = () => Promise.resolve(ok(cartData([cartRow])))
  const p2 = page('/pages/cart/index.js'); p2._hidden = false; await p2.loadCart()
  const wd = deferred()
  api.updateCartItemQuantity = () => (writes++, wd.promise)
  const run = p2.changeQuantity({ currentTarget: { dataset: { id: 2, delta: 1 } } })
  loginAs('b1'); api.getCart = () => Promise.resolve(ok(cartData([])))
  wd.reject(httpError(409, 'CART_ITEM_CHANGED', '购物车商品已变化，请刷新后重试'))
  await run; await tick()
  assert.equal(writes, 1)
  assert.ok(p2.data.cart); assert.equal(p2.data.cart.items.length, 0, 'new account cart, not retained old cart')
})

// ---------- product keyed add ----------
async function productPage(addImpl) {
  const prod = require(root + '/api/product'), price = require(root + '/api/pricing'), cart = require(root + '/api/cart')
  prod.getSku = id => Promise.resolve(ok({ id, productId: 1, stockLevel:'LOW_STOCK',quantityAvailable:true }))
  price.quotePrices = items => Promise.resolve(ok({ items: [{ productId: 1, skuId: items[0].skuId, quantity: items[0].quantity, priceAvailable: true, unitPrice: 8, lineAmount: 8 * items[0].quantity }] }))
  cart.addCartItem = addImpl
  cart.prepareBuyNow = () => Promise.resolve(ok({ items: [{ skuId: 3, quantity: 1, selected: true, livestreamActivityId: null }] }))
  const p = page('/pages/product/index.js')
  p.data.product = { id: 1, images: [] }; p.data.skus = [{ id: 3, colorName: '红', sizeName: 'S', stockLevel:'LOW_STOCK' }]
  p._hidden = false
  await p.selectSku({ currentTarget: { dataset: { id: 3 } } })
  return p
}

test('product: same-account unknown add still blocks different scope; account switch discards old pending key', async () => {
  reset('a1'); const keys = []; let writes = 0
  const p = await productPage((id, qty, activity, key) => {
    writes++; keys.push(key)
    return writes === 1 ? Promise.reject(new Error('network timeout')) : Promise.resolve(ok({ items: [], totalQuantity: qty }))
  })
  await p.addToCart(); await tick()
  assert.equal(writes, 1); assert.ok(p._pendingAdd, 'unknown result keeps pending key for same account')
  // Different quantity under the same account: blocked, no second write.
  p.data.quantity = 2; await p.refreshQuote()
  modalResult = { confirm: false } // user stays on the page instead of going to cart
  modals = []; await p.addToCart(); await tick()
  assert.equal(writes, 1, 'same-account unknown add must still prevent a different-scope write')
  assert.ok(modals.some(m => /核实上一笔加购/.test(m.title)))
  await p.buyNow(); await tick()
  assert.equal(writes, 1, 'same-account unknown add must still prevent buy-now')
  // Switch account: old pending key must not block or be reused.
  loginAs('b1'); await p.refreshQuote()
  modalResult = { confirm: false }
  modals = []; await p.addToCart(); await tick()
  assert.equal(writes, 2, 'new account add must go through')
  assert.notEqual(keys[1], keys[0], 'old account request key must not be reused')
  assert.ok(!modals.some(m => /核实上一笔加购/.test(m.title)), 'no verify-previous modal for new account')
  assert.equal(p._pendingAdd, null)
})

// ---------- checkout ----------
const confirmation = owner => ({ checkoutOwner: owner, items: [], addresses: [{ id: 1 }], selectedAddress: { id: 1 }, canCreateOrder: true, confirmationFingerprint: 'b'.repeat(64), shippingFeeConfigured: true, shippingFee: 0, payableAmount: 20 })

test('checkout recovery GET: 401 renews same session once and retries the GET, never creates', async () => {
  reset('a1'); orderApi.findOrderByRequest = originalFindOrderByRequest
  let gets = 0
  requestHandler = call => {
    if (call.url.startsWith('/consumer/orders/by-request/')) {
      gets++
      return gets === 1
        ? { statusCode: 401, data: { code: 'UNAUTHORIZED', message: '登录状态已过期' } }
        : { statusCode: 200, data: { code: 'SUCCESS', data: { orderNo: 'ORDER-RENEWED' } } }
    }
    if (call.url === '/auth/wechat/refresh') return { statusCode: 200, data: { code: 'SUCCESS', data: { accessToken: 'a2', refreshToken: 'a2-r' } } }
    return { statusCode: 500, data: { code: '', message: 'unexpected ' + call.url } }
  }
  const r = await orderApi.findOrderByRequest('pending-key-123')
  assert.equal(r.data.orderNo, 'ORDER-RENEWED')
  assert.deepEqual(requestCalls.map(c => c.method + ' ' + c.url), [
    'GET /consumer/orders/by-request/pending-key-123',
    'POST /auth/wechat/refresh',
    'GET /consumer/orders/by-request/pending-key-123',
  ], 'exactly one refresh and one GET retry, no order creation')
  assert.equal(requestCalls[2].auth, 'Bearer a2')
})

test('checkout: redirect failure keeps pending key and order; exit and re-enter recovers without creating', async () => {
  reset('a1'); const u = require(root + '/utils/checkout-safety'), owner = '201:301'
  const key = u.getOrCreatePending(owner); let creates = 0, finds = 0
  orderApi.getOrderConfirmation = () => Promise.resolve(ok(confirmation(owner)))
  orderApi.createOrder = () => (creates++, Promise.resolve(ok({ orderNo: 'SHOULD-NOT-CREATE' })))
  orderApi.findOrderByRequest = k => { finds++; assert.equal(k, key); return Promise.resolve(ok({ orderNo: 'ORDER-JUMP' })) }
  redirectHandler = o => { redirects.push(o.url); o.fail({ errMsg: 'redirectTo:fail' }) }
  const p = page('/pages/checkout/index.js'); p._hidden = false; await p.loadConfirmation()
  assert.equal(p.data.orderNo, 'ORDER-JUMP'); assert.match(p.data.error, /查看订单/)
  assert.equal(u.readPending(owner), key, 'pending key kept until the order page is actually opened')
  assert.equal(creates, 0)
  // Exit and re-enter: recovery runs again, jump now succeeds, key cleared.
  p.onHide(); redirectHandler = o => { redirects.push(o.url); o.success() }
  p.onShow(); await tick(); await tick()
  assert.equal(finds, 2); assert.equal(creates, 0)
  assert.deepEqual(redirects, ['/pages/order-detail/index?orderNo=ORDER-JUMP', '/pages/order-detail/index?orderNo=ORDER-JUMP'])
  assert.equal(u.readPending(owner), null)
})

test('checkout: unknown submit and unknown recovery keep the same key; explicit retry reuses it', async () => {
  reset('a1'); const u = require(root + '/utils/checkout-safety'), owner = '202:302'
  u.clearPending(owner, u.readPending(owner))
  orderApi.getOrderConfirmation = () => Promise.resolve(ok(confirmation(owner)))
  const keys = []; let creates = 0
  orderApi.createOrder = data => { creates++; keys.push(data.idempotencyKey); return creates === 1 ? Promise.reject(new Error('timeout')) : Promise.resolve(ok({ orderNo: 'ORDER-RETRY' })) }
  const p = page('/pages/checkout/index.js'); p._hidden = false; await p.loadConfirmation(); await p.submitOrder()
  assert.equal(creates, 1); assert.equal(u.readPending(owner), keys[0])
  // Recovery itself unknown (5xx): key kept, submit stays blocked.
  orderApi.findOrderByRequest = () => Promise.reject(httpError(503, '', '服务暂时不可用'))
  await p.recover()
  assert.equal(u.readPending(owner), keys[0]); assert.equal(p.data.retryReady, false)
  await p.submitOrder(); assert.equal(creates, 1, 'no resubmit while recovery result is unknown')
  // Recovery definitively not found: explicit same-key retry only.
  orderApi.findOrderByRequest = () => Promise.reject(httpError(404, 'ORDER_REQUEST_NOT_FOUND', '暂未查到原订单'))
  await p.recover(); assert.equal(p.data.retryReady, true); assert.equal(creates, 1, 'recovery never auto-submits')
  await p.loadConfirmation() // re-read confirmation; auto-recovery 404s again
  assert.equal(p.data.retryReady, true); assert.ok(p.data.confirmation)
  await p.submitOrder()
  assert.equal(creates, 2); assert.equal(keys[1], keys[0], 'retry reuses the original submission key')
  assert.equal(u.readPending(owner), null, 'key cleared after order page opened')
})

test('checkout: business-rejected submit keeps key for same-key retry after not-found recovery', async () => {
  reset('a1'); const u = require(root + '/utils/checkout-safety'), owner = '203:303'
  u.clearPending(owner, u.readPending(owner))
  orderApi.getOrderConfirmation = () => Promise.resolve(ok(confirmation(owner)))
  const keys = []; let creates = 0
  orderApi.createOrder = data => { creates++; keys.push(data.idempotencyKey); return creates === 1 ? Promise.reject(httpError(409, 'ORDER_STOCK_NOT_ENOUGH', '库存不足')) : Promise.resolve(ok({ orderNo: 'ORDER-AFTER-REJECT' })) }
  orderApi.findOrderByRequest = () => Promise.reject(httpError(404, 'ORDER_REQUEST_NOT_FOUND', '暂未查到原订单'))
  const p = page('/pages/checkout/index.js'); p._hidden = false; await p.loadConfirmation(); await p.submitOrder()
  assert.equal(creates, 1); assert.equal(u.readPending(owner), keys[0], 'rejection must not silently drop the pending key')
  await p.recover(); await p.loadConfirmation(); await p.submitOrder()
  assert.equal(creates, 2); assert.equal(keys[1], keys[0])
})

// ---------- aftersale ----------
const orderRow = { orderNo: 'NO1', paymentStatus: 'PAID', orderStatus: 'SHIPPED', fulfillmentStatus: 'SHIPPED' }
const caseRow = status => ({ id: 9, type: 'ONLY_REFUND', status, amount: 10, returnCarrier: '', returnTracking: '' })
function aftersalePage(impl) {
  orderApi.getOrder = impl.order
  orderApi.aftersale = impl.case
  orderApi.getAftersaleEvents = impl.events || (() => Promise.resolve(ok([])))
  orderApi.getAftersaleEligibility = impl.eligibility || (() => Promise.resolve(ok({ canApply: true, canApplyPartial: true, canApplyExchange: true, blockedReason: '', remainingRefundableAmount: 10, lines: [] })))
  const p = page('/pages/aftersale/index.js'); p.onLoad({ orderNo: 'NO1' }); p._hidden = false
  return p
}

test('aftersale: pull-down refresh during submit does not swallow success or show old state', async () => {
  reset('a1'); let writes = 0, orderReads = 0, submitted = false
  const post = deferred()
  const p = aftersalePage({
    order: () => (orderReads++, Promise.resolve(ok(orderRow))),
    case: (no, method) => method === 'POST' ? (writes++, post.promise) : Promise.resolve(ok(submitted ? caseRow('PENDING') : null)),
  })
  await p.onShow(); assert.equal(p.data.caseData, null); assert.equal(p.data.canApply, true)
  const submitting = p.submit(); await tick()
  assert.equal(writes, 1); assert.equal(p.data.busy, true)
  await p.submit(); assert.equal(writes, 1, 'double submit while busy writes once')
  const readsBeforeRefresh = orderReads
  p.onPullDownRefresh(); await tick()
  assert.equal(orderReads, readsBeforeRefresh, 'refresh read must not race ahead of the in-flight submit')
  submitted = true; post.resolve(ok({})); await submitting; await tick()
  assert.equal(writes, 1)
  assert.ok(toasts.includes('售后申请已提交'), 'success toast must not be swallowed by the refresh')
  assert.ok(p.data.caseData); assert.equal(p.data.caseData.status, 'PENDING', 'final state is post-submit, not the pre-submit refresh')
  assert.equal(p.data.busy, false); assert.equal(p.data.loading, false)
})

test('aftersale: refresh started before submit cannot overwrite post-submit state (reverse order)', async () => {
  reset('a1'); let writes = 0, submitted = false, orderReads = 0
  const staleRead = deferred()
  const p = aftersalePage({
    order: () => (++orderReads === 2 ? staleRead.promise : Promise.resolve(ok(orderRow))),
    case: (no, method) => method === 'POST' ? (writes++, submitted = true, Promise.resolve(ok({}))) : Promise.resolve(ok(submitted ? caseRow('PENDING') : null)),
  })
  await p.onShow()
  const refreshing = p.load(false); await tick()
  await p.submit(); await tick()
  assert.equal(writes, 1); assert.equal(p.data.caseData.status, 'PENDING')
  staleRead.resolve(ok(orderRow)); await refreshing; await tick()
  assert.equal(p.data.caseData.status, 'PENDING', 'late pre-submit refresh must not restore old state')
  assert.equal(writes, 1)
})

test('aftersale: failed submit with queued refresh shows reason, refreshes truth, explicit retry writes again', async () => {
  reset('a1'); let writes = 0, submitted = false
  const post = deferred()
  const p = aftersalePage({
    order: () => Promise.resolve(ok(orderRow)),
    case: (no, method) => {
      if (method !== 'POST') return Promise.resolve(ok(submitted ? caseRow('PENDING') : null))
      writes++
      return writes === 1 ? post.promise : (submitted = true, Promise.resolve(ok({})))
    },
  })
  await p.onShow()
  const submitting = p.submit(); await tick()
  p.onPullDownRefresh(); await tick()
  post.reject(httpError(409, 'AFTERSALE_STATE', '订单状态已变化，请刷新后重试'))
  await submitting; await tick()
  assert.equal(writes, 1); assert.equal(p.data.busy, false)
  assert.ok(toasts.some(t => /订单状态已变化/.test(t)), 'failure reason shown')
  assert.equal(p.data.caseData, null); assert.equal(p.data.canApply, true, 'queued refresh restored truthful apply state')
  await p.submit(); await tick()
  assert.equal(writes, 2, 'only the explicit user retry writes again')
  assert.equal(p.data.caseData.status, 'PENDING')
})

test('aftersale: account switch during submit + refresh shows no old data and no success toast', async () => {
  reset('a1'); let writes = 0, submitted = false
  const post = deferred()
  const p = aftersalePage({
    order: () => req.getAccessToken() === 'b1'
      ? Promise.reject(httpError(404, 'ORDER_NOT_FOUND', '订单不存在'))
      : Promise.resolve(ok(orderRow)),
    case: (no, method) => method === 'POST' ? (writes++, post.promise) : Promise.resolve(ok(submitted ? caseRow('PENDING') : null)),
  })
  await p.onShow(); assert.equal(p.data.order.orderNo, 'NO1')
  const submitting = p.submit(); await tick()
  p.onPullDownRefresh(); await tick()
  loginAs('b1'); submitted = true; post.resolve(ok({}))
  await submitting; await tick(); await tick()
  assert.equal(writes, 1, 'write never replayed under the new account')
  assert.ok(!toasts.includes('售后申请已提交'))
  assert.equal(p.data.order, null, 'old account order must not remain displayed')
  assert.equal(p.data.caseData, null)
  assert.match(p.data.error, /订单不存在|登录/)
  assert.equal(p.data.busy, false); assert.equal(p.data.loading, false)
})

test('aftersale: hide during submit + refresh writes nothing back; re-show reads current state', async () => {
  reset('a1'); let writes = 0, submitted = false, orderReads = 0
  const post = deferred()
  const p = aftersalePage({
    order: () => (orderReads++, Promise.resolve(ok(orderRow))),
    case: (no, method) => method === 'POST' ? (writes++, post.promise) : Promise.resolve(ok(submitted ? caseRow('PENDING') : null)),
  })
  await p.onShow()
  const submitting = p.submit(); await tick()
  p.onPullDownRefresh(); await tick()
  p.onHide()
  const readsAtHide = orderReads
  submitted = true; post.resolve(ok({})); await submitting; await tick()
  assert.equal(writes, 1)
  assert.ok(!toasts.includes('售后申请已提交'), 'no toast after leaving the page')
  assert.equal(orderReads, readsAtHide, 'queued refresh must not run while hidden')
  await p.onShow()
  assert.equal(p.data.caseData.status, 'PENDING')
  assert.equal(writes, 1)
})

// ---------- aftersale v2: session isolation before queueing, no circular wait ----------
const returnCase = { id: 9, type: 'RETURN_REFUND', status: 'ACCEPTED', amount: 10, returnCarrier: 'ZTO', returnTracking: 'ZTO-OLD-1', canSendReturn: true, hasItems: false }
function assertIsolated(p, label) {
  assert.equal(p.data.order, null, label + ': old order cleared synchronously')
  assert.equal(p.data.caseData, null, label + ': old case cleared synchronously')
  assert.deepEqual(p.data.events, [], label + ': old timeline cleared synchronously')
  assert.equal(p.data.canApply, false, label + ': canApply cleared')
  assert.equal(p.data.timelineError, '', label + ': timeline error cleared')
  assert.equal(p.data.returnTracking, '', label + ': return tracking input cleared')
  assert.equal(p.data.returnIndex, 0, label + ': return carrier input reset')
}
function assertSettled(p, label) {
  assert.equal(p._writeInFlight, false, label + ': write flag cleared')
  assert.deepEqual(p._queuedRefreshResolvers || [], [], label + ': no queued waiters left')
  assert.ok(!p._refreshQueued, label + ': refresh queue flag cleared')
}
const settleOrFail = (promise, label) => Promise.race([
  promise,
  new Promise((_, reject) => setTimeout(() => reject(new Error(label + ': promise never settled (circular wait)')), 1000)),
])

test('aftersale v2: switch during return POST, hide/show isolates old session synchronously before any queue', async () => {
  reset('a1'); let writes = 0, orderReads = 0
  const post = deferred(), bRead = deferred()
  const p = aftersalePage({
    order: () => (++orderReads, req.getAccessToken() === 'b1' ? bRead.promise : Promise.resolve(ok(orderRow))),
    case: (no, method) => method === 'POST' ? (writes++, post.promise) : Promise.resolve(ok(returnCase)),
    events: () => Promise.resolve(ok([{ action: 'ACCEPT', actorType: 'STAFF' }])),
  })
  await p.onShow()
  assert.equal(p.data.order.orderNo, 'NO1'); assert.equal(p.data.events.length, 1)
  assert.equal(p.data.returnIndex, 1); assert.equal(p.data.returnTracking, 'ZTO-OLD-1')
  p.changeCarrier({ detail: { value: 3 } }); p.changeTracking({ detail: { value: 'USER-INPUT-1' } })
  const submitting = p.sendReturn(); await tick()
  assert.equal(writes, 1); assert.equal(p.data.busy, true)
  p.onHide(); loginAs('b1')
  const showing = p.onShow()
  // Synchronous: before the new read returns and before the old POST settles.
  assertIsolated(p, 'switch+show during POST')
  assert.equal(p.data.loading, true, 'new session read starts instead of queueing behind old write')
  assert.equal(p.data.busy, false, 'old write busy does not carry into new session')
  bRead.reject(httpError(404, 'ORDER_NOT_FOUND', '订单不存在'))
  await settleOrFail(showing, 'new session load')
  assert.match(p.data.error, /订单不存在/); assertIsolated(p, 'after new read fails')
  const readsBeforePostSettles = orderReads
  post.resolve(ok({})); await settleOrFail(submitting, 'old submit'); await tick()
  assert.equal(writes, 1, 'exactly one POST, never replayed under new account')
  assert.ok(!toasts.includes('退货物流已登记'), 'no old-session success toast')
  assert.equal(orderReads, readsBeforePostSettles, 'old write settling must not reload over the new session state')
  assert.match(p.data.error, /订单不存在/)
  assertSettled(p, 'switch during POST')
})

test('aftersale v2: logout during submit, hide/show isolates synchronously and shows login error', async () => {
  reset('a1'); let writes = 0
  const post = deferred()
  const p = aftersalePage({
    order: () => Promise.resolve(ok(orderRow)),
    case: (no, method) => method === 'POST' ? (writes++, post.promise) : Promise.resolve(ok(returnCase)),
    events: () => Promise.resolve(ok([{ action: 'ACCEPT', actorType: 'STAFF' }])),
  })
  await p.onShow(); p.changeTracking({ detail: { value: 'USER-INPUT-2' } })
  const submitting = p.sendReturn(); await tick(); assert.equal(writes, 1)
  p.onHide(); req.clearAuthSession()
  const showing = p.onShow()
  assertIsolated(p, 'logout+show during POST')
  assert.equal(p.data.loading, false); assert.match(p.data.error, /请先微信登录/)
  await settleOrFail(showing, 'logout load')
  post.resolve(ok({})); await settleOrFail(submitting, 'old submit after logout'); await tick()
  assert.equal(writes, 1); assert.ok(!toasts.includes('退货物流已登记'))
  assertIsolated(p, 'after old POST settles post-logout')
  assert.match(p.data.error, /请先微信登录/)
  assertSettled(p, 'logout during POST')
})

test('aftersale v2: switch during submit + pull-down refresh (visible) isolates synchronously, refresh does not wait for POST', async () => {
  reset('a1'); let writes = 0
  const post = deferred()
  const p = aftersalePage({
    order: () => req.getAccessToken() === 'b1'
      ? Promise.reject(httpError(404, 'ORDER_NOT_FOUND', '订单不存在'))
      : Promise.resolve(ok(orderRow)),
    case: (no, method) => method === 'POST' ? (writes++, post.promise) : Promise.resolve(ok(returnCase)),
    events: () => Promise.resolve(ok([{ action: 'ACCEPT', actorType: 'STAFF' }])),
  })
  await p.onShow()
  const submitting = p.sendReturn(); await tick(); assert.equal(writes, 1)
  loginAs('b1')
  p.onPullDownRefresh()
  assertIsolated(p, 'switch+pull-down during POST')
  await tick(); await tick()
  assert.equal(stopRefresh, 1, 'pull-down refresh completes under new session without waiting for old POST')
  assert.match(p.data.error, /订单不存在/)
  post.resolve(ok({})); await settleOrFail(submitting, 'old submit'); await tick()
  assert.equal(writes, 1); assert.ok(!toasts.includes('退货物流已登记'))
  assertIsolated(p, 'after old POST settles')
  assertSettled(p, 'switch+pull-down during POST')
})

// Switch lands while the post-submit reload is paused at each stage; the
// reload then returns old-session data (or fails). The action must settle:
// _sessionChanged's re-read must not queue behind the write that awaits it.
for (const stage of ['order', 'case', 'events']) {
  test(`aftersale v2: switch during post-submit reload (${stage} stage) settles, no circular wait`, async () => {
    reset('a1'); let writes = 0, submitted = false, orderReads = 0, caseReads = 0
    const paused = deferred()
    const p = aftersalePage({
      order: () => {
        orderReads++
        if (req.getAccessToken() === 'b1') return Promise.reject(httpError(404, 'ORDER_NOT_FOUND', '订单不存在'))
        return stage === 'order' && orderReads === 2 ? paused.promise : Promise.resolve(ok(orderRow))
      },
      case: (no, method) => {
        if (method === 'POST') { writes++; submitted = true; return Promise.resolve(ok({})) }
        caseReads++
        return stage === 'case' && caseReads === 2 ? paused.promise : Promise.resolve(ok(submitted ? caseRow('PENDING') : null))
      },
      events: () => stage === 'events' ? paused.promise : Promise.resolve(ok([])),
    })
    await p.onShow(); assert.equal(p.data.canApply, true)
    const submitting = p.submit()
    await tick(); await tick(); await tick()
    assert.equal(writes, 1)
    loginAs('b1')
    paused.resolve(stage === 'order' ? ok(orderRow) : stage === 'case' ? ok(caseRow('PENDING')) : ok([{ action: 'SUBMIT', actorType: 'CONSUMER' }]))
    await settleOrFail(submitting, `submit with switch at reload ${stage} stage`); await tick()
    assert.equal(writes, 1, 'exactly one POST')
    assertIsolated(p, `switch at reload ${stage} stage`)
    assert.match(p.data.error, /订单不存在/, 'new session re-read result stands, old data not written back')
    assert.equal(p.data.busy, false); assert.equal(p.data.loading, false)
    assertSettled(p, `switch at reload ${stage} stage`)
  })
}

for (const stage of ['order', 'events']) {
  test(`aftersale v2: switch during post-submit reload (${stage} stage rejects) settles, no circular wait`, async () => {
    reset('a1'); let writes = 0, submitted = false, orderReads = 0
    const paused = deferred()
    const p = aftersalePage({
      order: () => {
        orderReads++
        if (req.getAccessToken() === 'b1') return Promise.reject(httpError(404, 'ORDER_NOT_FOUND', '订单不存在'))
        return stage === 'order' && orderReads === 2 ? paused.promise : Promise.resolve(ok(orderRow))
      },
      case: (no, method) => method === 'POST'
        ? (writes++, submitted = true, Promise.resolve(ok({})))
        : Promise.resolve(ok(submitted ? caseRow('PENDING') : null)),
      events: () => stage === 'events' ? paused.promise : Promise.resolve(ok([])),
    })
    await p.onShow()
    const submitting = p.submit()
    await tick(); await tick(); await tick()
    assert.equal(writes, 1)
    loginAs('b1')
    paused.reject(httpError(503, '', '服务暂时不可用'))
    await settleOrFail(submitting, `submit with switch at reload ${stage} rejection`); await tick()
    assert.equal(writes, 1, 'exactly one POST')
    assertIsolated(p, `switch at reload ${stage} rejection`)
    assert.match(p.data.error, /订单不存在/)
    assert.equal(p.data.busy, false); assert.equal(p.data.loading, false)
    assertSettled(p, `switch at reload ${stage} rejection`)
  })
}

test('aftersale v2: logout during post-submit reload (order stage) settles and isolates', async () => {
  reset('a1'); let writes = 0, submitted = false, orderReads = 0
  const paused = deferred()
  const p = aftersalePage({
    order: () => (++orderReads === 2 ? paused.promise : Promise.resolve(ok(orderRow))),
    case: (no, method) => method === 'POST'
      ? (writes++, submitted = true, Promise.resolve(ok({})))
      : Promise.resolve(ok(submitted ? caseRow('PENDING') : null)),
  })
  await p.onShow()
  const submitting = p.submit()
  await tick(); await tick(); await tick()
  assert.equal(writes, 1)
  req.clearAuthSession()
  paused.resolve(ok(orderRow))
  await settleOrFail(submitting, 'submit with logout at reload order stage'); await tick()
  assert.equal(writes, 1)
  assertIsolated(p, 'logout at reload order stage')
  assert.match(p.data.error, /请先微信登录/)
  assert.equal(p.data.busy, false); assert.equal(p.data.loading, false)
  assertSettled(p, 'logout at reload order stage')
})

test('aftersale v2: switch during post-submit reload, new session data stands after old write settles', async () => {
  reset('a1'); let writes = 0, submitted = false, orderReads = 0
  const paused = deferred()
  const bCase = { id: 77, type: 'ONLY_REFUND', status: 'REJECTED', amount: 99, returnCarrier: '', returnTracking: '' }
  const p = aftersalePage({
    order: () => (++orderReads === 2 ? paused.promise : Promise.resolve(ok(orderRow))),
    case: (no, method) => {
      if (method === 'POST') { writes++; submitted = true; return Promise.resolve(ok({})) }
      return Promise.resolve(ok(req.getAccessToken() === 'b1' ? bCase : submitted ? caseRow('PENDING') : null))
    },
  })
  await p.onShow()
  const submitting = p.submit()
  await tick(); await tick(); await tick()
  assert.equal(writes, 1)
  loginAs('b1'); paused.resolve(ok(orderRow))
  await settleOrFail(submitting, 'submit with switch at reload, B read succeeds'); await tick()
  assert.equal(writes, 1)
  assert.equal(p.data.caseData.id, 77, 'new session case shown, old-session PENDING not written back')
  assert.equal(p.data.caseData.amount, 99)
  assert.equal(orderReads, 3, 'initial + paused reload + new session re-read, no extra reload')
  assertSettled(p, 'switch at reload, B read succeeds')
})

test('aftersale v2: new session can submit while old session POST still in flight; old settling does not disturb it', async () => {
  reset('a1'); let writes = 0, submittedB = false
  const postA = deferred(), postB = deferred()
  const p = aftersalePage({
    order: () => Promise.resolve(ok(orderRow)),
    case: (no, method) => {
      if (method !== 'POST') return Promise.resolve(ok(submittedB ? caseRow('PENDING') : null))
      writes++
      return req.getAccessToken() === 'b1' ? postB.promise : postA.promise
    },
  })
  await p.onShow()
  const submittingA = p.submit(); await tick(); assert.equal(writes, 1)
  p.onHide(); loginAs('b1')
  const showing = p.onShow()
  assertIsolated(p, 'switch+show synchronously, before B load completes')
  await showing
  assert.equal(p.data.order.orderNo, 'NO1'); assert.equal(p.data.canApply, true)
  const submittingB = p.submit(); await tick()
  assert.equal(writes, 2, 'one POST per account; new session not blocked by old in-flight write')
  assert.equal(p.data.busy, true)
  postA.resolve(ok({})); await settleOrFail(submittingA, 'old submit'); await tick()
  assert.equal(p.data.busy, true, 'old write settling must not clear new session busy')
  assert.ok(p.data.order, 'new session data intact')
  assert.ok(!toasts.includes('售后申请已提交'), 'no toast from old session yet')
  submittedB = true; postB.resolve(ok({}))
  await settleOrFail(submittingB, 'new session submit'); await tick()
  assert.ok(toasts.includes('售后申请已提交'))
  assert.equal(p.data.caseData.status, 'PENDING'); assert.equal(p.data.busy, false)
  assertSettled(p, 'concurrent cross-session writes')
})
