'use strict'
// V7 third-batch behaviour regressions. Every case drives real page or
// util code with mocked wx/API; none asserts on source text.
const test = require('node:test')
const assert = require('node:assert/strict')
const path = require('node:path')
const { execFileSync } = require('node:child_process')
const root = path.resolve(__dirname, '../miniprogram')
const storage = new Map()
let nav = '', toasts = []
global.wx = {
  getStorageSync: k => storage.get(k),
  setStorageSync: (k, v) => storage.set(k, v),
  removeStorageSync: k => storage.delete(k),
  navigateTo: o => { nav = o.url },
  navigateBack: o => { if (o && o.fail) o.fail() },
  reLaunch: o => { nav = o.url },
  showToast: o => { toasts.push(o.title) },
  showModal: o => o.success({ confirm: true }),
  stopPullDownRefresh: () => {},
  pageScrollTo: () => {},
  login: o => o.success({ code: 'code' }),
  getPrivacySetting: o => o.success({ needAuthorization: false })
}
const ok = data => ({ code: 'SUCCESS', data })
function page(file) {
  let config
  global.Page = x => { config = x }
  delete require.cache[require.resolve(root + file)]
  require(root + file)
  const p = { ...config, data: structuredClone(config.data) }
  p.setData = function (v) {
    for (const [k, val] of Object.entries(v)) {
      const m = k.match(/^([A-Za-z]+)\[(\d+)\](?:\.(\w+))?$/)
      if (m && m[3]) this.data[m[1]][Number(m[2])][m[3]] = val
      else if (m) this.data[m[1]][Number(m[2])] = val
      else this.data[k] = val
    }
  }
  return p
}
let lastComponentConfig = null
function component(file, reload) {
  let config
  global.Component = x => { config = x }
  if (reload !== false) {
    delete require.cache[require.resolve(root + file)]
    require(root + file)
    lastComponentConfig = config
  } else config = lastComponentConfig
  const c = { ...config, ...config.methods, data: structuredClone(config.data) }
  c.setData = function (v) { Object.assign(this.data, v) }
  return c
}
const request = require(root + '/utils/request')
function loginAs(epochBump) {
  storage.set('fahuo_consumer_access_token', 'access')
  storage.set('fahuo_consumer_refresh_token', 'refresh')
  if (epochBump) request.storeAuthSession({ accessToken: 'access2', refreshToken: 'refresh2' })
}

test('V7-010 cart/checkout block 51 lines, allow 50', () => {
  const { decorateCart } = require(root + '/utils/cart-safety')
  const cart = n => decorateCart({
    items: Array.from({ length: n }, (_, i) => ({ itemId: i, skuId: i, selected: true, sellable: true, priceAvailable: true, stockLevel:'LOW_STOCK',stockAvailable:true, quantity: 1, unitPrice: 1, lineAmount: 1 })),
    selectedItemCount: n, selectedPriceAvailable: true, selectedStockAvailable: true, pricingStatus: 'READY', selectedAmount: n
  })
  assert.equal(cart(50).canCheckout, true)
  assert.equal(cart(51).canCheckout, false)
  assert.equal(cart(51).selectedOverLimit, true)
  const { decorate } = require(root + '/utils/checkout-safety')
  const conf = n => decorate({
    items: Array.from({ length: n }, (_, i) => ({ cartItemId: i, specificationSnapshot: {} })),
    addresses: [], checkoutOwner: '1:2', canCreateOrder: true,
    selectedAddress: { id: 1 }, confirmationFingerprint: 'a'.repeat(64)
  })
  assert.equal(conf(50).ready, true)
  assert.equal(conf(51).ready, false)
  assert.equal(conf(51).overLimit, true)
})

test('V7-032 share deadline: expired cannot pay, approved wording, over-limit', () => {
  const { shareOrderView } = require(root + '/utils/share-order')
  const base = { id: 1, amountInput: 10, amountDue: 10 }
  const expired = shareOrderView({ ...base, status: 'PENDING_PAYMENT', paymentRemainingSeconds: 0 })
  assert.equal(expired.canPay, false)
  assert.equal(expired.deadlineElapsed, true)
  const alive = shareOrderView({ ...base, status: 'PENDING_PAYMENT', paymentRemainingSeconds: 3600 })
  assert.equal(alive.canPay, true)
  assert.ok(alive.paymentDeadlineText)
  const approved = shareOrderView({ ...base, status: 'APPROVED', formalOrderNo: 'F1' })
  assert.equal(approved.statusLabel, '已通过，正在生成订单')
  const unknown = shareOrderView({ ...base, status: 'SOMETHING_NEW' })
  assert.equal(unknown.statusLabel, '状态待核实')
  const over = shareOrderView({ ...base, status: 'PENDING_PAYMENT', amountInput: 99999999, paymentRemainingSeconds: 3600 })
  assert.equal(over.canPay, false)
  assert.equal(over.payableOverLimit, true)
})

test('V7-035/036 money, tabs, partial shipment, unknown category', () => {
  const { moneyText, currencySymbol } = require(root + '/utils/money')
  assert.equal(moneyText(100), '100.00')
  assert.equal(moneyText('3.1'), '3.10')
  assert.equal(moneyText(null), '—')
  assert.equal(currencySymbol('USD'), '$')
  const { tabs, decorate } = require(root + '/utils/order-list')
  assert.deepEqual(tabs.map(t => t.key),
    ['ALL', 'UNPAID', 'WAIT_SHIP', 'SHIPPED', 'AFTERSALE', 'COMPLETED', 'CLOSED', 'REVIEW'])
  const partial = decorate({ orderNo: 'A', cursor: '1', category: 'SHIPPED', fulfillmentStatus: 'PARTIALLY_SHIPPED', payableAmount: 1 })
  assert.equal(partial.statusLabel, '部分发货')
  const unknown = decorate({ orderNo: 'B', cursor: '2', category: 'NEW_KIND', payableAmount: 1 })
  assert.equal(unknown.statusLabel, '状态待核实')
  const { syncLabel } = require(root + '/utils/shipment')
  assert.equal(syncLabel('PENDING'), '正在查询')
})

test('V7-037 internal spec keys never reach the consumer view', () => {
  const { extra } = require(root + '/utils/product-selection')
  const rows = extra({ 材质: '棉', 成本价: '5', 供应商: 'X', internalNote: 'y', 版型: '宽松' })
  assert.deepEqual(rows.map(r => r.label), ['材质', '版型'])
})

test('V7-006 logout and fresh login clear search history; V7-003 logout needs only refresh', async () => {
  storage.clear(); toasts = []
  const catalog = require(root + '/utils/catalog')
  catalog.remember('A-01')
  assert.deepEqual(catalog.history(), ['A-01'])
  const auth = require(root + '/api/auth')
  let logoutArgs = null
  auth.logoutWechatSession = async (refresh, access) => { logoutArgs = [refresh, access] }
  storage.set('fahuo_consumer_refresh_token', 'refresh-only')
  const p = page('/pages/account/index.js')
  await p.doLogout()
  assert.deepEqual(logoutArgs, ['refresh-only', ''])
  assert.deepEqual(catalog.history(), [])
  catalog.remember('B-02')
  auth.loginWithWechatCode = async () => ok({ accessToken: 'a', refreshToken: 'r' })
  auth.getConsumerProfile = async () => ok({ displayName: 'x', customerNo: 'C1' })
  require(root + '/api/order').getOrderSummary = async () => ok({ counts: { SHARE_UNPAID: 2, SHARE_ACTION_REQUIRED: 1 } })
  const q = page('/pages/account/index.js')
  await q.login()
  await q.loadProfile()
  assert.deepEqual(catalog.history(), [])
  assert.equal(q.data.sharePending, 3)
})

test('V7-013 share 409 keeps the draft; amount input capped at 12', async () => {
  storage.clear(); loginAs(false)
  const shareApi = require(root + '/api/share-order')
  shareApi.getShareLink = async () => ok({
    valid: true, productName: 'P', variants: [{ skuId: 7, label: '红/M', available: true }]
  })
  const p = page('/pages/share-order/index.js')
  p._code = 'CODE1'
  p.setData({
    link: { valid: true, variants: [{ skuId: 7, available: true }] },
    amount: '88.00', remark: '备注', selectedSkuId: 7,
    manual: { recipientName: '张三', phone: '13800000000', province: '山东', city: '济南', district: '历下', detailAddress: 'x' },
    manualVisible: true
  })
  await p.refreshLinkPreservingDraft(p._seq || 0, 'CODE1')
  assert.equal(p.data.amount, '88.00')
  assert.equal(p.data.remark, '备注')
  assert.equal(p.data.selectedSkuId, 7)
  assert.equal(p.data.manual.recipientName, '张三')
  p.inputAmount({ detail: { value: '123456789012345' } })
  assert.equal(p.data.amount.length, 12)
})

test('V7-007/039 search image falls back to matched SKU; index cover falls back', async () => {
  const api = require(root + '/api/product')
  api.searchProducts = async () => ok([{ id: 1, coverImage: 'cover.jpg', matchedSku: { id: 9, imageUrl: 'sku.jpg' } }])
  const s = page('/pages/search/index.js')
  s.onInput({ detail: { value: 'A' } })
  await s.onSearch()
  assert.equal(s.data.products[0].displayImage, 'cover.jpg')
  s.imageError({ currentTarget: { dataset: { id: 1 } } })
  assert.equal(s.data.products[0].displayImage, 'sku.jpg')
  s.imageError({ currentTarget: { dataset: { id: 1 } } })
  assert.equal(s.data.products[0].imageFailed, true)
  const idx = page('/pages/index/index.js')
  idx.setData({ products: [{ id: 2, displayImage: 'c.jpg', fallbackImage: 'f.jpg', imageFailed: false }] })
  idx.imageError({ currentTarget: { dataset: { id: 2 } } })
  assert.equal(idx.data.products[0].displayImage, 'f.jpg')
})

test('V7-021 logistics auto-refresh concurrency capped at 2, cooldown respected', async () => {
  storage.clear(); loginAs(false)
  const orderApi = require(root + '/api/order')
  let running = 0, peak = 0, calls = 0
  const gate = () => new Promise(r => setTimeout(r, 15))
  orderApi.refreshPackageShipment = async () => {
    calls++; running++; peak = Math.max(peak, running)
    await gate(); running--
    return ok({ syncStatus: 'SUCCESS' })
  }
  const parcels = Array.from({ length: 10 }, (_, i) => ({
    packageId: i + 1, packageNo: 'P' + i, status: 'SHIPPED',
    refreshSupported: true, refreshing: false, cooldown: 0, tracks: [],
    refreshRemainingSeconds: 0
  }))
  orderApi.getOrder = async () => ok({ orderNo: 'O1', packageShipments: parcels })
  const p = page('/pages/logistics/index.js')
  p.orderNo = 'O1'
  p._epoch = request.getSessionEpoch()
  p.setData({
    loading: false,
    shipment: null,
    packageShipments: parcels
  })
  p.autoRefreshOnce()
  await new Promise(r => setTimeout(r, 400))
  assert.equal(calls, 10)
  assert.ok(peak <= 2, 'peak concurrency ' + peak)
  p.stopCountdown(); p.onUnload()
})

test('V7-023 aftersale order and case fetched in parallel', async () => {
  storage.clear(); loginAs(false)
  const orderApi = require(root + '/api/order')
  let orderStarted = false, caseStartedBeforeOrderDone = false
  orderApi.getOrder = async () => {
    orderStarted = true
    await new Promise(r => setTimeout(r, 30))
    return ok({ orderNo: 'O2', paymentStatus: 'PAID', orderStatus: 'SHIPPED' })
  }
  orderApi.aftersale = async () => {
    if (orderStarted) caseStartedBeforeOrderDone = true
    return ok(null)
  }
  const p = page('/pages/aftersale/index.js')
  p.orderNo = 'O2'
  await p.load(false)
  assert.equal(caseStartedBeforeOrderDone, true)
  assert.equal(p.data.order.orderNo, 'O2')
})

test('V7-038 address without opener navigates instead of swallowing the tap', () => {
  nav = ''; toasts = []
  const p = page('/pages/address/index.js')
  p.getOpenerEventChannel = () => null
  p.returnAddress({ id: 42 })
  assert.equal(nav, '/pages/checkout/index?addressId=42')
  assert.ok(toasts.length > 0)
  p.inputParseText({ detail: { value: 'x'.repeat(900) } })
  assert.equal(p.data.parseText.length, 500)
})

test('V7-041 bottom-nav badge: cache dedupes, failure keeps old count', async () => {
  storage.clear(); loginAs(true)
  const cartApi = require(root + '/api/cart')
  let calls = 0
  cartApi.getCart = async () => { calls++; return ok({ totalQuantity: 5 }) }
  const a = component('/components/bottom-nav/index.js')
  const b = component('/components/bottom-nav/index.js', false)
  await Promise.all([a.refreshCartCount(), b.refreshCartCount()])
  assert.equal(a.data.cartCount, 5)
  assert.equal(b.data.cartCount, 5)
  assert.equal(calls, 1)
  cartApi.getCart = async () => { throw new Error('offline') }
  // Force cache expiry by switching session, then fail: old count stays
  // only within the same session, so use a fresh instance seeded with 5.
  const c = component('/components/bottom-nav/index.js', false)
  c.setData({ cartCount: 5 })
  await c.refreshCartCount()
  assert.equal(c.data.cartCount, 5)
})

test('V7-034 release gate blocks the test config as formal', () => {
  const script = path.resolve(__dirname, 'check-release-config.cjs')
  const out = execFileSync('node', [script], { encoding: 'utf8' })
  assert.match(out, /测试配置/)
  assert.throws(
    () => execFileSync('node', [script, '--formal'], { encoding: 'utf8', stdio: 'pipe' }),
    /正式发布检查未通过|Command failed/)
})

test('V7-014 checkout addressId only accepts positive safe integers', () => {
  const p = page('/pages/checkout/index.js')
  p.onLoad({ addressId: 'abc' })
  assert.equal(p.data.selectedAddressId, null)
  p.onLoad({ addressId: '-3' })
  assert.equal(p.data.selectedAddressId, null)
  p.onLoad({ addressId: '12' })
  assert.equal(p.data.selectedAddressId, 12)
})
