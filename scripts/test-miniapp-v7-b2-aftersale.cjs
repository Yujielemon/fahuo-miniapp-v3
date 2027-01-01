// V7 batch 2 (015/016/017/018/024/025 + 401 no-replay): behavioral tests.
// Writes are counted through a mocked wx.request / mocked api modules;
// no assertion reads source text.
const test = require('node:test')
const assert = require('node:assert/strict')
const path = require('node:path')
const root = path.resolve(__dirname, '../miniprogram')
const storage = new Map()
let toasts = [], modals = [], navs = []
let modalResult = { confirm: true, content: '质量问题' }
let modalHandler = null
let requestHandler = null, requestCalls = []
global.wx = {
  getStorageSync: k => storage.get(k),
  setStorageSync: (k, v) => storage.set(k, v),
  removeStorageSync: k => storage.delete(k),
  showToast: o => toasts.push(o.title),
  showModal: o => { modals.push(o); if (modalHandler) modalHandler(o); else if (o.success) o.success(modalResult) },
  navigateTo: o => navs.push(o.url),
  navigateBack: () => {},
  redirectTo: o => { if (o.success) o.success() },
  reLaunch: o => navs.push(o.url),
  stopPullDownRefresh() {},
  setClipboardData() {},
  request(opts) {
    const call = { url: opts.url.replace(/^.*\/api\/v1/, ''), method: opts.method || 'GET', data: opts.data, auth: (opts.header && opts.header.Authorization) || '' }
    requestCalls.push(call)
    Promise.resolve().then(() => requestHandler(call)).then(r => {
      if (r && r.fail) opts.fail({ errMsg: r.fail })
      else opts.success({ statusCode: r.statusCode, data: r.data })
    })
  },
}
const req = require(root + '/utils/request')
const orderApi = require(root + '/api/order')
const productApi = require(root + '/api/product')
const af = require(root + '/utils/aftersale')
const ok = data => ({ code: 'SUCCESS', data })
const http = (statusCode, data) => ({ statusCode, data })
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
  storage.clear(); toasts = []; modals = []; navs = []
  requestCalls = []; requestHandler = null; modalHandler = null
  modalResult = { confirm: true, content: '质量问题' }
  if (t) loginAs(t)
}
const httpError = (statusCode, code, message) => Object.assign(new Error(message), { statusCode, code })

// ---------- 018: 401 never replays cancel/aftersale writes ----------
test('401: cancel and every aftersale write are sent once, session recovered, explicit retry writes again', async () => {
  const writes = [
    ['cancelOrder', () => orderApi.cancelOrder('NO1'), '/consumer/orders/NO1/cancel'],
    ['aftersale submit', () => orderApi.aftersale('NO1', 'POST', { reason: 'x' }), '/consumer/orders/NO1/aftersale'],
    ['aftersale cancel', () => orderApi.aftersale('NO1', 'POST', {}, '/9/cancel'), '/consumer/orders/NO1/aftersale/9/cancel'],
    ['aftersale return', () => orderApi.aftersale('NO1', 'POST', { carrier: 'SF', tracking: 'SF12345' }, '/9/return'), '/consumer/orders/NO1/aftersale/9/return'],
    ['aftersale partial', () => orderApi.aftersale('NO1', 'POST', { reason: 'x', items: [{ orderItemId: 1, quantity: 1 }] }, '/partial'), '/consumer/orders/NO1/aftersale/partial'],
    ['aftersale exchange', () => orderApi.aftersale('NO1', 'POST', { reason: 'x', orderItemId: 1, exchangeSkuId: 2, quantity: 1 }, '/exchange'), '/consumer/orders/NO1/aftersale/exchange'],
  ]
  for (const [name, call, url] of writes) {
    reset('a1')
    let attempts = 0
    requestHandler = c => {
      if (c.url.endsWith('/auth/wechat/refresh')) return http(200, ok({ accessToken: 'a2', refreshToken: 'a2-r' }))
      attempts++
      return attempts === 1 ? http(401, { code: 'UNAUTHORIZED', message: 'expired' }) : http(200, ok({}))
    }
    await assert.rejects(call(), e => e.sessionRecovered === true, name + ': sessionRecovered, not replayed success')
    assert.equal(attempts, 1, name + ': exactly one write attempt after 401')
    assert.equal(requestCalls.filter(c => c.url === url).length, 1, name + ': one request to ' + url)
    assert.equal(req.getAccessToken(), 'a2', name + ': same-account session recovered')
    await call()
    assert.equal(attempts, 2, name + ': only the explicit user retry writes again')
  }
})

test('401: aftersale GET read still renews and retries once', async () => {
  reset('a1'); let attempts = 0
  requestHandler = c => {
    if (c.url.endsWith('/auth/wechat/refresh')) return http(200, ok({ accessToken: 'a2', refreshToken: 'a2-r' }))
    attempts++
    return attempts === 1 ? http(401, { code: 'UNAUTHORIZED', message: 'expired' }) : http(200, ok(null))
  }
  const r = await orderApi.aftersale('NO1')
  assert.equal(r.code, 'SUCCESS'); assert.equal(attempts, 2, 'read retried after renewal')
})

// ---------- 015/016/025: labels, canApply, eligibility ----------
test('015: exchange/partial type, supplement and event labels are not mislabelled as refund-only', () => {
  const ex = af.decorateCase({ type: 'EXCHANGE', status: 'ACCEPTED', amount: 0, exchangeDiffAmount: 20, supplementStatus: 'PENDING', canSendReturn: true })
  assert.equal(ex.typeLabel, '换货')
  assert.match(ex.supplementLabel, /待补差价.*20\.00/)
  const exRefund = af.decorateCase({ type: 'EXCHANGE', status: 'PENDING', amount: 15, exchangeDiffAmount: -15, supplementStatus: 'REFUND' })
  assert.match(exRefund.supplementLabel, /15\.00.*退/)
  const partialItems = af.decorateCase({ type: 'PARTIAL_REFUND', status: 'ACCEPTED', amount: 30, hasItems: true, canSendReturn: true })
  assert.match(partialItems.typeLabel, /按商品/)
  const partialUnshipped = af.decorateCase({ type: 'PARTIAL_REFUND', status: 'ACCEPTED', amount: 30, hasItems: false, canSendReturn: false })
  assert.match(partialUnshipped.typeLabel, /未发/)
  assert.equal(af.decorateCase({ type: 'REFUND_ONLY', status: 'PENDING', amount: 10 }).typeLabel, '仅退款')
  const events = af.decorateEvents([{ action: 'SUBMIT_PARTIAL', actorType: 'CONSUMER' }, { action: 'SUBMIT_EXCHANGE', actorType: 'CONSUMER' }, { action: 'INSPECT_ITEMS', actorType: 'STAFF' }])
  assert.match(events[0].actionLabel, /部分退款/); assert.match(events[1].actionLabel, /换货/); assert.match(events[2].actionLabel, /验收/)
})

test('016: approved partial refund frees the slot; other active cases still block', () => {
  const order = { paymentStatus: 'PAID', orderStatus: 'SHIPPED', fulfillmentStatus: 'SHIPPED' }
  assert.equal(af.canApply(order, { type: 'PARTIAL_REFUND', status: 'APPROVED' }), true)
  assert.equal(af.canApply(order, { type: 'PARTIAL_REFUND', status: 'PENDING' }), false)
  assert.equal(af.canApply(order, { type: 'RETURN_REFUND', status: 'APPROVED' }), false)
  assert.equal(af.canApply(order, { type: 'EXCHANGE', status: 'APPROVED' }), false)
  assert.equal(af.canApply(order, null), true)
})

test('025: server eligibility blocks doomed applies and exposes remaining quota', () => {
  const order = { paymentStatus: 'PAID', orderStatus: 'COMPLETED', fulfillmentStatus: 'SIGNED' }
  const expired = { canApply: false, canApplyPartial: false, canApplyExchange: false, blockedReason: '已超过签收后7天退货申请期限，请联系商家处理', remainingRefundableAmount: 80 }
  assert.equal(af.canApply(order, null, expired), false)
  assert.equal(af.canApplyPartial(order, null, expired), false)
  assert.equal(af.canApplyExchange(order, null, expired), false)
  const priorRefund = { canApply: false, canApplyPartial: true, canApplyExchange: true, blockedReason: '已有成功售后退款记录，整单售后请走人工核实', remainingRefundableAmount: 40 }
  assert.equal(af.canApply(order, { type: 'PARTIAL_REFUND', status: 'APPROVED' }, priorRefund), false, 'whole-order blocked after successful partial')
  assert.equal(af.canApplyPartial(order, { type: 'PARTIAL_REFUND', status: 'APPROVED' }, priorRefund), true, 'remaining quota still usable per line')
})

// ---------- aftersale page harness ----------
const shippedOrder = { orderNo: 'NO1', paymentStatus: 'PAID', orderStatus: 'SHIPPED', fulfillmentStatus: 'SHIPPED', payableAmount: 100,
  items: [{ itemId: 11, productId: 1, skuId: 101, productName: '鞋', skuCode: 'A-40', quantity: 2, unitPrice: 30, lineAmount: 60, specificationSnapshot: { colorName: '红', sizeName: '40' } },
          { itemId: 12, productId: 2, skuId: 201, productName: '包', skuCode: 'B-1', quantity: 1, unitPrice: 40, lineAmount: 40, specificationSnapshot: { colorName: '黑', sizeName: '均码' } }] }
function aftersalePage(impl) {
  orderApi.getOrder = impl.order || (() => Promise.resolve(ok(structuredClone(shippedOrder))))
  orderApi.aftersale = impl.case
  orderApi.getAftersaleEvents = impl.events || (() => Promise.resolve(ok([])))
  orderApi.getAftersaleEligibility = impl.eligibility || (() => Promise.resolve(ok({ canApply: true, canApplyPartial: true, canApplyExchange: true, blockedReason: '', remainingRefundableAmount: 100, lines: [{ orderItemId: 11, claimedQuantity: 0, returnableQuantity: 2 }, { orderItemId: 12, claimedQuantity: 0, returnableQuantity: 1 }] })))
  productApi.getProduct = impl.product || (() => Promise.resolve(ok({ id: 1, skus: [{ id: 101, skuCode: 'A-40', colorName: '红', sizeName: '40' }, { id: 102, skuCode: 'A-41', colorName: '红', sizeName: '41' }] })))
  const p = page('/pages/aftersale/index.js'); p.onLoad({ orderNo: 'NO1' }); p._hidden = false
  return p
}

test('015: return registration follows the server-allowed flag, not type alone', async () => {
  const scenarios = [
    [{ id: 9, type: 'EXCHANGE', status: 'ACCEPTED', amount: 0, canSendReturn: true, hasItems: true }, 1],
    [{ id: 9, type: 'PARTIAL_REFUND', status: 'ACCEPTED', amount: 30, canSendReturn: true, hasItems: true }, 1],
    [{ id: 9, type: 'PARTIAL_REFUND', status: 'ACCEPTED', amount: 30, canSendReturn: false, hasItems: false }, 0],
    [{ id: 9, type: 'REFUND_ONLY', status: 'ACCEPTED', amount: 30, canSendReturn: false }, 0],
    [{ id: 9, type: 'RETURN_REFUND', status: 'PENDING', amount: 30, canSendReturn: false }, 0],
  ]
  for (const [caseRow, expected] of scenarios) {
    reset('a1'); let writes = 0
    const p = aftersalePage({ case: (no, method) => method === 'POST' ? (writes++, Promise.resolve(ok({}))) : Promise.resolve(ok(structuredClone(caseRow))) })
    await p.onShow()
    assert.equal(p.data.canSendReturn, expected === 1, caseRow.type + '/' + caseRow.status + ' canSendReturn')
    p.setData({ returnTracking: 'SF123456' })
    await p.sendReturn()
    assert.equal(writes, expected, caseRow.type + ' writes=' + expected)
  }
})

test('015: per-line partial refund entry submits selected lines only when shipped', async () => {
  reset('a1'); let writes = [], submitted = false
  const p = aftersalePage({ case: (no, method, data, suffix) => {
    if (method !== 'POST') return Promise.resolve(ok(submitted ? { id: 9, type: 'PARTIAL_REFUND', status: 'PENDING', amount: 30, hasItems: true } : null))
    writes.push({ data, suffix }); submitted = true; return Promise.resolve(ok({}))
  } })
  await p.onShow()
  assert.equal(p.data.canApplyPartial, true)
  p.changePartialQty({ currentTarget: { dataset: { itemId: 11 } }, detail: { value: 1 } })
  await p.submitPartial()
  assert.equal(writes.length, 1); assert.equal(writes[0].suffix, '/partial')
  assert.deepEqual(writes[0].data.items, [{ orderItemId: 11, quantity: 1 }])
  assert.equal(writes[0].data.reason, '质量问题')
})

test('015: partial entry blocked unshipped / partially shipped; exchange blocked partially shipped', async () => {
  for (const [fulfillmentStatus, orderStatus] of [['UNFULFILLED', 'PAID'], ['PACKED', 'PAID'], ['PARTIALLY_SHIPPED', 'PAID']]) {
    reset('a1'); let writes = 0
    const order = { ...structuredClone(shippedOrder), fulfillmentStatus, orderStatus }
    const p = aftersalePage({ order: () => Promise.resolve(ok(order)),
      eligibility: () => Promise.resolve(ok({ canApply: true, canApplyPartial: false, canApplyExchange: fulfillmentStatus !== 'PARTIALLY_SHIPPED', blockedReason: '', remainingRefundableAmount: 100, unshippedAmount: 40, lines: [] })),
      case: (no, method) => method === 'POST' ? (writes++, Promise.resolve(ok({}))) : Promise.resolve(ok(null)) })
    await p.onShow()
    assert.equal(p.data.canApplyPartial, false, fulfillmentStatus + ' no per-line partial')
    p.changePartialQty({ currentTarget: { dataset: { itemId: 11 } }, detail: { value: 1 } })
    await p.submitPartial(); assert.equal(writes, 0, fulfillmentStatus + ' partial writes nothing')
    if (fulfillmentStatus === 'PARTIALLY_SHIPPED') {
      assert.equal(p.data.canApplyExchange, false)
      assert.match(p.data.applyText, /未发部分/)
    }
  }
})

test('015: exchange entry submits chosen line, target sku and quantity', async () => {
  reset('a1'); let writes = [], submitted = false
  const p = aftersalePage({ case: (no, method, data, suffix) => {
    if (method !== 'POST') return Promise.resolve(ok(submitted ? { id: 9, type: 'EXCHANGE', status: 'PENDING', amount: 0, exchangeDiffAmount: 0, supplementStatus: 'NONE', hasItems: true } : null))
    writes.push({ data, suffix }); submitted = true; return Promise.resolve(ok({}))
  } })
  await p.onShow()
  assert.equal(p.data.canApplyExchange, true)
  await p.selectExchangeItem({ currentTarget: { dataset: { itemId: 11 } } })
  assert.ok(p.data.exchangeSkus.some(s => s.id === 102), 'other sizes of same product offered')
  assert.ok(!p.data.exchangeSkus.some(s => s.id === 101), 'current sku not offered as exchange target')
  p.selectExchangeSku({ currentTarget: { dataset: { skuId: 102 } } })
  p.changeExchangeQty({ detail: { value: 1 } })
  await p.submitExchange()
  assert.equal(writes.length, 1); assert.equal(writes[0].suffix, '/exchange')
  assert.deepEqual({ orderItemId: writes[0].data.orderItemId, exchangeSkuId: writes[0].data.exchangeSkuId, quantity: writes[0].data.quantity },
    { orderItemId: 11, exchangeSkuId: 102, quantity: 1 })
})

test('016/025 page: approved partial shows remaining quota and re-apply entries; expired window blocks with reason', async () => {
  reset('a1')
  const p = aftersalePage({
    eligibility: () => Promise.resolve(ok({ canApply: false, canApplyPartial: true, canApplyExchange: true, blockedReason: '已有成功售后退款记录，整单售后请走人工核实', remainingRefundableAmount: 40, lines: [{ orderItemId: 11, claimedQuantity: 1, returnableQuantity: 1 }, { orderItemId: 12, claimedQuantity: 1, returnableQuantity: 0 }] })),
    case: () => Promise.resolve(ok({ id: 9, type: 'PARTIAL_REFUND', status: 'APPROVED', amount: 60, hasItems: true, refundStatus: 'SUCCESS' })),
  })
  await p.onShow()
  assert.equal(p.data.canApply, false, 'whole-order blocked after successful refund')
  assert.equal(p.data.canApplyPartial, true, 'per-line re-apply open')
  assert.match(String(p.data.remainingRefundableLabel), /40\.00/)
  const line11 = p.data.partialLines.find(l => l.itemId === 11)
  assert.equal(line11.returnableQuantity, 1, 'claimed quantity caps the stepper')

  reset('a1')
  const p2 = aftersalePage({
    order: () => Promise.resolve(ok({ ...structuredClone(shippedOrder), orderStatus: 'COMPLETED', fulfillmentStatus: 'SIGNED' })),
    eligibility: () => Promise.resolve(ok({ canApply: false, canApplyPartial: false, canApplyExchange: false, blockedReason: '已超过签收后7天退货申请期限，请联系商家处理', remainingRefundableAmount: 100, returnWindowExpired: true, lines: [] })),
    case: () => Promise.resolve(ok(null)),
  })
  await p2.onShow()
  assert.equal(p2.data.canApply, false); assert.equal(p2.data.canApplyPartial, false); assert.equal(p2.data.canApplyExchange, false)
  assert.match(p2.data.applyBlockedReason, /退货申请期限/)
})

// ---------- 018 page flows: recovered / timeout / concurrent ----------
test('018 page: 401-recovered aftersale write re-reads original state, never auto-resubmits', async () => {
  reset('a1'); let writes = 0, reads = 0, submitted = false
  const p = aftersalePage({ case: (no, method) => {
    if (method !== 'POST') { reads++; return Promise.resolve(ok(submitted ? { id: 9, type: 'RETURN_REFUND', status: 'PENDING', amount: 100 } : null)) }
    writes++
    if (writes === 1) return Promise.reject(Object.assign(new Error('登录状态已恢复，请核对订单状态后重新操作'), { statusCode: 401, sessionRecovered: true }))
    submitted = true; return Promise.resolve(ok({}))
  } })
  await p.onShow(); const readsBefore = reads
  await p.submit()
  assert.equal(writes, 1, 'no automatic replay')
  assert.ok(reads > readsBefore, 'original state re-read after recovery')
  assert.ok(toasts.some(t => /核对/.test(t)), 'user told to verify before retrying')
  assert.equal(p.data.caseData, null)
  await p.submit()
  assert.equal(writes, 2, 'explicit retry writes once more')
  assert.equal(p.data.caseData.status, 'PENDING')
})

test('018 page: timeout (unknown result) re-reads state and does not auto-retry', async () => {
  reset('a1'); let writes = 0, reads = 0
  const p = aftersalePage({ case: (no, method) => {
    if (method !== 'POST') { reads++; return Promise.resolve(ok(null)) }
    writes++; return Promise.reject(Object.assign(new Error('request:fail timeout'), { networkFailure: true }))
  } })
  await p.onShow(); const readsBefore = reads
  await p.submit()
  assert.equal(writes, 1); assert.ok(reads > readsBefore, 'state re-read after unknown result')
  assert.ok(toasts.some(t => /核实|核对/.test(t)))
})

test('018 page: concurrent clicks open one modal and write once', async () => {
  reset('a1'); let writes = 0
  const modalGate = deferred()
  modalHandler = o => { modalGate.promise.then(() => o.success(modalResult)) }
  const p = aftersalePage({ case: (no, method) => method === 'POST' ? (writes++, Promise.resolve(ok({}))) : Promise.resolve(ok(null)) })
  await p.onShow()
  const a = p.submit(), b = p.submit(); await tick()
  assert.equal(modals.length, 1, 'second click does not open another modal')
  modalGate.resolve(); await Promise.all([a, b]); await tick()
  assert.equal(writes, 1)
})

// ---------- 017/024: order detail ----------
function detailPage(impl) {
  orderApi.getOrder = impl.order
  orderApi.aftersale = impl.case || (() => Promise.resolve(ok(null)))
  orderApi.cancelOrder = impl.cancel
  orderApi.getPaymentStatus = impl.payment || (() => Promise.resolve(ok({ orderNo: 'NO1', orderStatus: 'PENDING_PAYMENT', paymentStatus: 'UNPAID', remainingSeconds: 600, paidAmount: 0 })))
  const p = page('/pages/order-detail/index.js'); p.onLoad({ orderNo: 'NO1' }); p._hidden = false
  return p
}
const detailOrder = (orderStatus, fulfillmentStatus, paymentStatus) => ({ orderNo: 'NO1', orderStatus, fulfillmentStatus, paymentStatus, payableAmount: 100, paidAmount: paymentStatus === 'PAID' ? 100 : 0, items: [], packageShipments: [], addressSnapshot: {} })

test('017: partially shipped order has no cancel action; packed/unpaid still can cancel', async () => {
  for (const [orderStatus, fulfillmentStatus, paymentStatus, expected] of [
    ['PAID', 'PARTIALLY_SHIPPED', 'PAID', false],
    ['PAID', 'UNFULFILLED', 'PAID', true],
    ['PAID', 'PACKED', 'PAID', true],
    ['PENDING_PAYMENT', 'UNFULFILLED', 'UNPAID', true],
    ['SHIPPED', 'SHIPPED', 'PAID', false],
  ]) {
    reset('a1'); let writes = 0
    const p = detailPage({ order: () => Promise.resolve(ok(detailOrder(orderStatus, fulfillmentStatus, paymentStatus))),
      cancel: () => (writes++, Promise.resolve(ok({ message: '已取消' }))) })
    await p.loadOrder()
    assert.equal(p.data.canCancel, expected, orderStatus + '/' + fulfillmentStatus)
    if (!expected) {
      const modalsBefore = modals.length
      p.cancelOrderTap(); await tick()
      assert.equal(writes, 0, 'blocked cancel writes nothing')
      assert.equal(modals.length, modalsBefore, 'blocked cancel does not promise refund in a modal')
    }
    p.onHide()
  }
  reset('a1')
  const p = detailPage({ order: () => Promise.resolve(ok(detailOrder('PAID', 'PARTIALLY_SHIPPED', 'PAID'))), cancel: () => Promise.resolve(ok({})) })
  await p.loadOrder()
  assert.match(p.data.cancelBlockedHint, /部分发货.*售后|未发部分/)
  p.onHide()
})

test('018 detail: cancel 401-recovered re-reads order, explicit retry only; concurrent taps write once', async () => {
  reset('a1'); let writes = 0, reads = 0
  const p = detailPage({
    order: () => (reads++, Promise.resolve(ok(detailOrder('PAID', 'PACKED', 'PAID')))),
    cancel: () => { writes++; return writes === 1
      ? Promise.reject(Object.assign(new Error('登录状态已恢复，请核对订单状态后重新操作'), { statusCode: 401, sessionRecovered: true }))
      : Promise.resolve(ok({ message: '已取消，退款处理中' })) },
  })
  await p.loadOrder(); const readsBefore = reads
  p.cancelOrderTap(); p.cancelOrderTap(); await tick(); await tick()
  assert.equal(writes, 1, 'concurrent taps + 401 recovery write exactly once')
  assert.ok(reads > readsBefore, 'order state re-read after recovery')
  assert.ok(toasts.some(t => /核对/.test(t)))
  p.cancelOrderTap(); await tick(); await tick()
  assert.equal(writes, 2, 'explicit retry writes again')
  p.onHide()
})

test('024: order detail has no dead aftersale write methods and labels exchange via shared util', async () => {
  reset('a1')
  const p = detailPage({
    order: () => Promise.resolve(ok(detailOrder('SHIPPED', 'SHIPPED', 'PAID'))),
    case: () => Promise.resolve(ok({ id: 9, type: 'EXCHANGE', status: 'ACCEPTED', amount: 0, exchangeDiffAmount: 20, supplementStatus: 'PENDING', canSendReturn: true })),
    cancel: () => Promise.resolve(ok({})),
  })
  assert.equal(typeof p.submitAftersale, 'undefined')
  assert.equal(typeof p.cancelAftersale, 'undefined')
  assert.equal(typeof p.sendReturn, 'undefined')
  await p.loadOrder()
  assert.equal(p.data.aftersaleCase.typeLabel, '换货')
  assert.match(p.data.aftersaleCase.supplementLabel, /待补差价/)
  p.onHide()
})
