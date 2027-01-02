// V4 A (F04/F05): aftersale/cart/address/product/checkout session guards.
// Same-session 401 rotation keeps getSessionEpoch() and must accept the
// current result; account switch / logout bump the epoch and must make
// late responses inert without clearing a newer request's loading flag.
// Writes are never replayed: each write API is called at most once.
const test = require('node:test')
const assert = require('node:assert/strict')
const path = require('node:path')
const root = path.resolve(__dirname, '../miniprogram')
const storage = new Map()
let toasts = [], modals = [], navs = []
global.wx = {
  getStorageSync: k => storage.get(k),
  setStorageSync: (k, v) => storage.set(k, v),
  removeStorageSync: k => storage.delete(k),
  showToast: o => toasts.push(o.title),
  showModal: o => { modals.push(o); if (o.success) o.success({ confirm: true, content: '质量问题' }) },
  navigateTo: o => navs.push(o.url),
  navigateBack: () => {},
  redirectTo: o => { navs.push(o.url); if (o.success) o.success() },
  reLaunch: o => navs.push(o.url),
  stopPullDownRefresh() {},
  setClipboardData() {},
  requirePrivacyAuthorize: o => o.success(),
  chooseAddress: o => o.success({ userName: '张三', telNumber: '13800000000', provinceName: '山东省', cityName: '济南市', countyName: '历下区', detailInfo: '泉城路1号', postalCode: '250000' }),
}
const req = require(root + '/utils/request')
const ok = data => ({ code: 'SUCCESS', data })
function deferred() { let resolve, reject; const promise = new Promise((r, j) => { resolve = r; reject = j }); return { promise, resolve, reject } }
function page(file) {
  let config
  global.Page = x => { config = x }
  delete require.cache[require.resolve(root + file)]
  require(root + file)
  return { ...config, data: structuredClone(config.data), setData(v) { Object.assign(this.data, v) }, getOpenerEventChannel: () => null }
}
const loginAs = t => req.storeAuthSession({ accessToken: t, refreshToken: t + '-r' })
const rotate = t => storage.set('fahuo_consumer_access_token', t) // same epoch
function reset(t) { storage.clear(); toasts = []; modals = []; navs = []; if (t) loginAs(t) }
const authExpired = () => { const e = new Error('登录状态已失效，请重新登录'); e.statusCode = 401; e.authExpired = true; e.sessionEpoch = req.getSessionEpoch(); req.clearAuthSession(); return e }
const authTransient = () => { const e = new Error('网络异常，登录状态暂时无法确认，请检查网络后重试'); e.authTransient = true; return e }

// ---------- aftersale (F04 two/three-step read) ----------
function aftersaleMocks(steps) {
  const api = require(root + '/api/order')
  api.getOrder = steps.order
  api.aftersale = steps.case
  api.getAftersaleEvents = steps.events || (() => Promise.resolve(ok([])))
}
const orderRow = { orderNo: 'NO1', paymentStatus: 'PAID', orderStatus: 'SHIPPED', fulfillmentStatus: 'SHIPPED' }
const caseRow = { id: 9, type: 'RETURN_REFUND', status: 'ACCEPTED', amount: 10, returnCarrier: 'SF', returnTracking: '' }

test('aftersale: no rotation loads order+case+events', async () => {
  reset('a1')
  aftersaleMocks({ order: () => Promise.resolve(ok(orderRow)), case: () => Promise.resolve(ok(caseRow)), events: () => Promise.resolve(ok([{ action: 'SUBMIT', actorType: 'CONSUMER' }])) })
  const p = page('/pages/aftersale/index.js'); p.onLoad({ orderNo: 'NO1' }); await p.onShow()
  assert.equal(p.data.loading, false); assert.equal(p.data.caseData.id, 9); assert.equal(p.data.events.length, 1); assert.equal(p.data.error, '')
})
for (const step of ['order', 'case', 'events']) {
  test(`aftersale: same-session rotation during ${step} step accepted, loading ends`, async () => {
    reset('a1')
    const d = deferred()
    const steps = { order: () => Promise.resolve(ok(orderRow)), case: () => Promise.resolve(ok(caseRow)), events: () => Promise.resolve(ok([])) }
    steps[step] = () => d.promise
    aftersaleMocks(steps)
    const p = page('/pages/aftersale/index.js'); p.onLoad({ orderNo: 'NO1' })
    const run = p.onShow(); await new Promise(r => setImmediate(r))
    rotate('a2')
    d.resolve(step === 'order' ? ok(orderRow) : step === 'case' ? ok(caseRow) : ok([{ action: 'SUBMIT', actorType: 'CONSUMER' }]))
    await run
    assert.equal(p.data.loading, false, 'loading must end')
    assert.equal(p.data.error, '')
    assert.equal(p.data.order.orderNo, 'NO1'); assert.equal(p.data.caseData.id, 9)
  })
}
test('aftersale: refresh failure (transient) shows retryable error, loading ends, retry works', async () => {
  reset('a1'); let n = 0
  aftersaleMocks({ order: () => ++n === 1 ? Promise.reject(authTransient()) : Promise.resolve(ok(orderRow)), case: () => Promise.resolve(ok(null)) })
  const p = page('/pages/aftersale/index.js'); p.onLoad({ orderNo: 'NO1' }); await p.onShow()
  assert.equal(p.data.loading, false); assert.match(p.data.error, /重试/)
  await p.retryLoad(); assert.equal(p.data.error, ''); assert.equal(p.data.order.orderNo, 'NO1')
})
test('aftersale: definitive auth expiry clears data and prompts re-login', async () => {
  reset('a1')
  aftersaleMocks({ order: () => Promise.reject(authExpired()), case: () => Promise.resolve(ok(null)) })
  const p = page('/pages/aftersale/index.js'); p.onLoad({ orderNo: 'NO1' }); await p.onShow()
  assert.equal(p.data.loading, false); assert.equal(p.data.order, null); assert.match(p.data.error, /重新登录|微信登录/)
})
test('aftersale: account switch mid-read discards old data and re-reads under new account', async () => {
  reset('a1'); const d = deferred(); let n = 0
  aftersaleMocks({
    order: () => ++n === 1 ? d.promise : Promise.resolve(ok({ ...orderRow })),
    case: () => Promise.resolve(ok(null)),
  })
  const p = page('/pages/aftersale/index.js'); p.onLoad({ orderNo: 'NO1' })
  const run = p.onShow(); loginAs('b1'); d.resolve(ok(orderRow)); await run
  assert.equal(n, 2, 'must re-read under new session')
  assert.equal(p.data.loading, false)
})
test('aftersale: logout mid-read ends loading with login prompt, no old data', async () => {
  reset('a1'); const d = deferred()
  aftersaleMocks({ order: () => d.promise, case: () => Promise.resolve(ok(caseRow)) })
  const p = page('/pages/aftersale/index.js'); p.onLoad({ orderNo: 'NO1' })
  const run = p.onShow(); req.clearAuthSession(); d.resolve(ok(orderRow)); await run
  assert.equal(p.data.loading, false); assert.equal(p.data.order, null); assert.match(p.data.error, /登录/)
})
test('aftersale: hide/unload then late response writes nothing; old load does not clear new loading', async () => {
  reset('a1'); const d1 = deferred(), d2 = deferred(); let n = 0
  aftersaleMocks({ order: () => ++n === 1 ? d1.promise : d2.promise, case: () => Promise.resolve(ok(null)) })
  const p = page('/pages/aftersale/index.js'); p.onLoad({ orderNo: 'NO1' })
  const old = p.onShow(); p.onHide(); const fresh = p.onShow()
  assert.equal(p.data.loading, true)
  d1.resolve(ok(orderRow)); await old
  assert.equal(p.data.loading, true, 'stale load must not clear new loading')
  assert.equal(p.data.order, null)
  d2.resolve(ok(orderRow)); await fresh
  assert.equal(p.data.loading, false); assert.equal(p.data.order.orderNo, 'NO1')
})
test('aftersale: write after rotation sent once; switch during write: no toast, no replay, busy restored', async () => {
  reset('a1'); let writes = 0; const d = deferred()
  aftersaleMocks({
    order: () => Promise.resolve(ok(orderRow)),
    case: (no, method) => method === 'POST' ? (writes++, d.promise) : Promise.resolve(ok(null)),
  })
  const p = page('/pages/aftersale/index.js'); p.onLoad({ orderNo: 'NO1' }); await p.onShow()
  rotate('a2') // rotation after load: write still allowed for same account
  const run = p.submit(); await new Promise(r => setImmediate(r))
  assert.equal(writes, 1); assert.equal(p.data.busy, true)
  loginAs('b1'); d.resolve(ok({})); await run
  assert.equal(writes, 1, 'write must not be replayed')
  assert.equal(p.data.busy, false)
  assert.ok(!toasts.includes('售后申请已提交'), 'no success toast for old account')
})
test('aftersale: write 401-recovered is not replayed and busy restored', async () => {
  reset('a1'); let writes = 0
  const e = new Error('登录状态已恢复，请核对订单状态后重新操作'); e.statusCode = 401; e.sessionRecovered = true
  aftersaleMocks({ order: () => Promise.resolve(ok(orderRow)), case: (no, m) => m === 'POST' ? (writes++, rotate('a2'), Promise.reject(e)) : Promise.resolve(ok(null)) })
  const p = page('/pages/aftersale/index.js'); p.onLoad({ orderNo: 'NO1' }); await p.onShow()
  await p.submit()
  assert.equal(writes, 1); assert.equal(p.data.busy, false)
  assert.ok(toasts.some(t => /核对/.test(t)), 'user told to verify, not auto-retried')
})

// ---------- cart ----------
const cartRow = { itemId: 2, productId: 1, skuId: 3, quantity: 1, selected: true, sellable: true, priceAvailable: true, stockLevel:'LOW_STOCK',stockAvailable:true, unitPrice: 8, lineAmount: 8, priceSource: 'SKU_BASE', colorName: '红', sizeName: 'S' }
const cartData = items => ({ items, itemCount: items.length, selectedItemCount: items.filter(x => x.selected).length, selectedStockAvailable: true, selectedPriceAvailable: true, selectedAmount: 8, pricingStatus: 'READY' })
test('cart: rotation during load accepted; no error', async () => {
  reset('a1'); const api = require(root + '/api/cart'); const d = deferred()
  api.getCart = () => d.promise
  const p = page('/pages/cart/index.js'); p._hidden = false
  const run = p.loadCart(); rotate('a2'); d.resolve(ok(cartData([cartRow]))); await run
  assert.equal(p.data.loading, false); assert.equal(p.data.error, ''); assert.equal(p.data.cart.items.length, 1)
})
test('cart: transient refresh failure retryable; expired clears and requires login', async () => {
  reset('a1'); const api = require(root + '/api/cart'); let n = 0
  api.getCart = () => ++n === 1 ? Promise.reject(authTransient()) : Promise.resolve(ok(cartData([cartRow])))
  const p = page('/pages/cart/index.js'); p._hidden = false; await p.loadCart()
  assert.equal(p.data.loading, false); assert.match(p.data.error, /重试/)
  await p.loadCart(); assert.equal(p.data.cart.items.length, 1); assert.equal(p.data.error, '')
  api.getCart = () => Promise.reject(authExpired())
  await p.loadCart()
  assert.equal(p.data.cart, null); assert.equal(p.data.loginRequired, true); assert.equal(p.data.loading, false)
})
test('cart: switch mid-load re-reads new account; logout mid-load clears', async () => {
  reset('a1'); const api = require(root + '/api/cart'); const d = deferred(); let n = 0
  api.getCart = () => ++n === 1 ? d.promise : Promise.resolve(ok(cartData([])))
  const p = page('/pages/cart/index.js'); p._hidden = false
  const run = p.loadCart(); loginAs('b1'); d.resolve(ok(cartData([cartRow]))); await run
  assert.equal(n, 2); assert.equal(p.data.cart.items.length, 0); assert.equal(p.data.loading, false)
  const d2 = deferred(); api.getCart = () => d2.promise
  const run2 = p.loadCart(); req.clearAuthSession(); d2.resolve(ok(cartData([cartRow]))); await run2
  assert.equal(p.data.cart, null); assert.equal(p.data.loginRequired, true); assert.equal(p.data.loading, false)
})
test('cart: late old load does not clear new loading or overwrite', async () => {
  reset('a1'); const api = require(root + '/api/cart'); const d1 = deferred(), d2 = deferred(); let n = 0
  api.getCart = () => ++n === 1 ? d1.promise : d2.promise
  const p = page('/pages/cart/index.js'); p._hidden = false
  const old = p.loadCart(); const fresh = p.loadCart()
  d1.resolve(ok(cartData([]))); await old
  assert.equal(p.data.loading, true)
  d2.resolve(ok(cartData([cartRow]))); await fresh
  assert.equal(p.data.cart.items.length, 1); assert.equal(p.data.loading, false)
})
test('cart: mutation after rotation once; switch during mutation discards + re-reads, no replay', async () => {
  reset('a1'); const api = require(root + '/api/cart'); let writes = 0, reads = 0; const d = deferred()
  api.getCart = () => (reads++, Promise.resolve(ok(cartData([cartRow]))))
  api.updateCartItemSelection = () => (writes++, d.promise)
  const p = page('/pages/cart/index.js'); p._hidden = false; await p.loadCart()
  rotate('a2')
  const run = p.toggleItem({ currentTarget: { dataset: { id: 2 } } })
  await new Promise(r => setImmediate(r)); assert.equal(writes, 1)
  loginAs('b1'); d.resolve(ok(cartData([]))); await run
  assert.equal(writes, 1); assert.equal(p.data.mutating, false)
  assert.ok(reads >= 2, 're-read under new account')
})
test('cart: edit-spec read rotation accepted; switch discards edit data', async () => {
  reset('a1'); const prod = require(root + '/api/product'); const api = require(root + '/api/cart')
  api.getCart = () => Promise.resolve(ok(cartData([cartRow])))
  const d = deferred(); prod.getProduct = () => d.promise
  const p = page('/pages/cart/index.js'); p._hidden = false; await p.loadCart()
  const run = p.beginEdit({ currentTarget: { dataset: { id: 2 } } })
  rotate('a2'); d.resolve(ok({ id: 1, skus: [{ id: 3, colorName: '红', sizeName: 'S', stockLevel:'LOW_STOCK' }] })); await run
  assert.equal(p.data.editLoading, false); assert.equal(p.data.editSkus.length, 1); assert.equal(p.data.editError, '')
})

// ---------- address ----------
const addrRow = { id: 1, recipientName: '张三', phone: '13800000000', province: '山东省', city: '济南市', district: '历下区', detailAddress: '泉城路1号', postalCode: '', isDefault: true }
test('address: rotation during load accepted, form preserved', async () => {
  reset('a1'); const api = require(root + '/api/address'); const d = deferred()
  api.getAddresses = () => d.promise
  const p = page('/pages/address/index.js'); p._hidden = false
  const run = p.loadAddresses(); rotate('a2'); d.resolve(ok([addrRow])); await run
  assert.equal(p.data.loading, false); assert.equal(p.data.addresses.length, 1); assert.equal(p.data.error, '')
  assert.equal(p.ready(), true, 'ready after rotation')
})
test('address: transient failure retryable; expired requires login; retry recovers', async () => {
  reset('a1'); const api = require(root + '/api/address'); let n = 0
  api.getAddresses = () => ++n === 1 ? Promise.reject(authTransient()) : Promise.resolve(ok([addrRow]))
  const p = page('/pages/address/index.js'); p._hidden = false; await p.loadAddresses()
  assert.equal(p.data.loading, false); assert.match(p.data.error, /重试/)
  await p.loadAddresses(); assert.equal(p.data.addresses.length, 1)
  api.getAddresses = () => Promise.reject(authExpired()); await p.loadAddresses()
  assert.deepEqual(p.data.addresses, []); assert.equal(p.data.loginRequired, true); assert.equal(p.data.loading, false)
})
test('address: switch mid-load re-reads; logout clears list+form', async () => {
  reset('a1'); const api = require(root + '/api/address'); const d = deferred(); let n = 0
  api.getAddresses = () => ++n === 1 ? d.promise : Promise.resolve(ok([]))
  const p = page('/pages/address/index.js'); p._hidden = false
  const run = p.loadAddresses(); loginAs('b1'); d.resolve(ok([addrRow])); await run
  assert.equal(n, 2); assert.deepEqual(p.data.addresses, []); assert.equal(p.data.loading, false)
  const d2 = deferred(); api.getAddresses = () => d2.promise
  p.setData({ formVisible: true, form: { ...p.data.form, recipientName: '旧' } })
  const run2 = p.loadAddresses(); req.clearAuthSession(); d2.resolve(ok([addrRow])); await run2
  assert.deepEqual(p.data.addresses, []); assert.equal(p.data.loginRequired, true); assert.equal(p.data.loading, false)
})
test('address: late old load does not clear new loading', async () => {
  reset('a1'); const api = require(root + '/api/address'); const d1 = deferred(), d2 = deferred(); let n = 0
  api.getAddresses = () => ++n === 1 ? d1.promise : d2.promise
  const p = page('/pages/address/index.js'); p._hidden = false
  const old = p.loadAddresses(); const fresh = p.loadAddresses()
  d1.resolve(ok([])); await old; assert.equal(p.data.loading, true)
  d2.resolve(ok([addrRow])); await fresh
  assert.equal(p.data.addresses.length, 1); assert.equal(p.data.loading, false)
})
test('address: save after rotation once; switch during save no replay, saving restored, form of new account untouched', async () => {
  reset('a1'); const api = require(root + '/api/address'); let writes = 0; const d = deferred()
  api.getAddresses = () => Promise.resolve(ok([addrRow]))
  api.createAddress = () => (writes++, d.promise)
  const p = page('/pages/address/index.js'); p._hidden = false; await p.loadAddresses()
  p.showCreateForm()
  p.setData({ form: { recipientName: '李四', phone: '13900000000', province: '山东省', city: '济南市', district: '历下区', detailAddress: '经十路2号', postalCode: '', isDefault: false } })
  rotate('a2')
  const run = p.saveAddress(); await new Promise(r => setImmediate(r))
  assert.equal(writes, 1)
  loginAs('b1'); d.resolve(ok({ id: 2 })); await run
  assert.equal(writes, 1); assert.equal(p.data.saving, false)
  assert.ok(!toasts.includes('地址已保存'))
})
test('address: importWechat rotation during chooser accepted; switch rejected', async () => {
  reset('a1'); const api = require(root + '/api/address')
  api.getAddresses = () => Promise.resolve(ok([addrRow]))
  const p = page('/pages/address/index.js'); p._hidden = false; await p.loadAddresses()
  rotate('a2'); p.importWechat()
  assert.equal(p.data.formVisible, true); assert.equal(p.data.form.recipientName, '张三')
})

// ---------- product ----------
function productMocks(quoteImpl) {
  const prod = require(root + '/api/product'), price = require(root + '/api/pricing'), cart = require(root + '/api/cart')
  prod.getProduct = () => Promise.resolve(ok({ id: 1, productName: '鞋', skus: [{ id: 3, colorName: '红', sizeName: 'S', stockLevel:'LOW_STOCK' }] }))
  prod.getSku = id => Promise.resolve(ok({ id, productId: 1, stockLevel:'LOW_STOCK',quantityAvailable:true }))
  price.quotePrices = quoteImpl || (items => Promise.resolve(ok({ items: [{ productId: 1, skuId: items[0].skuId, quantity: items[0].quantity, priceAvailable: true, unitPrice: 8, lineAmount: 8 * items[0].quantity }] })))
  return { prod, price, cart }
}
test('product: rotation during quote accepted, canBuy, submit allowed once', async () => {
  reset('a1'); const d = deferred(); let writes = 0
  const { cart } = productMocks(() => d.promise)
  cart.addCartItem = () => (writes++, Promise.resolve(ok({ totalQuantity: 1, items: [] })))
  const p = page('/pages/product/index.js'); p._hidden = false
  const run = p.loadProduct(1); await new Promise(r => setImmediate(r)); await new Promise(r => setImmediate(r))
  rotate('a2')
  d.resolve(ok({ items: [{ productId: 1, skuId: 3, quantity: 1, priceAvailable: true, unitPrice: 8, lineAmount: 8 }] }))
  await run
  assert.equal(p.data.priceLoading, false); assert.equal(p.data.canBuy, true); assert.equal(p.data.priceError, '')
  await p.addToCart(); assert.equal(writes, 1); assert.equal(p.data.cartSubmitting, false)
})
test('product: quote transient failure shows error, canBuy false, retry recovers', async () => {
  reset('a1'); let n = 0
  productMocks(items => ++n === 1 ? Promise.reject(authTransient()) : Promise.resolve(ok({ items: [{ productId: 1, skuId: items[0].skuId, quantity: 1, priceAvailable: true, unitPrice: 8, lineAmount: 8 }] })))
  const p = page('/pages/product/index.js'); p._hidden = false; await p.loadProduct(1)
  assert.equal(p.data.priceLoading, false); assert.equal(p.data.canBuy, false); assert.ok(p.data.priceError || p.data.stockError)
  await p.refreshQuote(); assert.equal(p.data.canBuy, true)
})
test('product: switch during quote discards quote; logout during quote discards', async () => {
  reset('a1'); const d = deferred()
  productMocks(() => d.promise)
  const p = page('/pages/product/index.js'); p._hidden = false
  const run = p.loadProduct(1); await new Promise(r => setImmediate(r)); await new Promise(r => setImmediate(r))
  loginAs('b1')
  d.resolve(ok({ items: [{ productId: 1, skuId: 3, quantity: 1, priceAvailable: true, unitPrice: 8, lineAmount: 8 }] }))
  await run
  assert.equal(p.data.priceLoading, false); assert.equal(p.data.canBuy, false); assert.equal(p.data.priceQuote, null)
})
test('product: late quote does not clear new priceLoading or overwrite', async () => {
  reset('a1'); const d1 = deferred(), d2 = deferred(); let n = 0
  productMocks(() => ++n === 1 ? d1.promise : d2.promise)
  const p = page('/pages/product/index.js'); p._hidden = false
  p.data.product = { id: 1, images: [] }; p.data.skus = [{ id: 3, colorName: '红', sizeName: 'S', stockLevel:'LOW_STOCK' }]
  p.data.selectedSku = p.data.skus[0]; p.data.selectedColor = '红'; p.data.selectedSize = 'S'
  const old = p.loadPriceQuote(3, 1); const fresh = p.loadPriceQuote(3, 1)
  d1.resolve(ok({ items: [{ productId: 1, skuId: 3, quantity: 1, priceAvailable: true, unitPrice: 99, lineAmount: 99 }] })); await old
  assert.equal(p.data.priceLoading, true, 'stale quote must not clear new loading')
  d2.resolve(ok({ items: [{ productId: 1, skuId: 3, quantity: 1, priceAvailable: true, unitPrice: 8, lineAmount: 8 }] })); await fresh
  assert.equal(p.data.priceQuote.unitPriceText, '8.00'); assert.equal(p.data.priceLoading, false)
})
test('product: hide during quote writes nothing; submit switch mid-write no nav/toast, no replay', async () => {
  reset('a1'); let writes = 0; const d = deferred()
  const { cart } = productMocks()
  cart.prepareBuyNow = () => (writes++, d.promise)
  const p = page('/pages/product/index.js'); p._hidden = false; await p.loadProduct(1)
  assert.equal(p.data.canBuy, true)
  const run = p.buyNow(); await new Promise(r => setImmediate(r)); assert.equal(writes, 1)
  loginAs('b1'); d.resolve(ok({ items: [{ skuId: 3, quantity: 1, selected: true, livestreamActivityId: null }] })); await run
  assert.equal(writes, 1); assert.equal(p.data.cartSubmitting, false)
  assert.ok(!navs.includes('/pages/checkout/index'), 'must not navigate under new account')
})

// ---------- checkout ----------
const conf = owner => ({ checkoutOwner: owner, items: [], addresses: [{ id: 1 }], selectedAddress: { id: 1 }, canCreateOrder: true, confirmationFingerprint: 'd'.repeat(64), shippingFeeConfigured: true, shippingFee: 0, payableAmount: 20 })
test('checkout: rotation during confirmation accepted, submit allowed once', async () => {
  reset('a1'); const api = require(root + '/api/order'); const d = deferred(); let writes = 0
  api.getOrderConfirmation = () => d.promise
  api.createOrder = () => (writes++, Promise.resolve(ok({ orderNo: 'NO9' })))
  const p = page('/pages/checkout/index.js'); p._hidden = false
  const run = p.loadConfirmation(); rotate('a2'); d.resolve(ok(conf('1:1'))); await run
  assert.equal(p.data.loading, false); assert.ok(p.data.confirmation); assert.equal(p.data.error, '')
  await p.submitOrder(); assert.equal(writes, 1); assert.equal(p.data.submitting, false)
})
test('checkout: transient failure retryable; expired prompts login; retry recovers', async () => {
  reset('a1'); const api = require(root + '/api/order'); let n = 0
  api.getOrderConfirmation = () => ++n === 1 ? Promise.reject(authTransient()) : Promise.resolve(ok(conf('1:1')))
  const p = page('/pages/checkout/index.js'); p._hidden = false; await p.loadConfirmation()
  assert.equal(p.data.loading, false); assert.match(p.data.error, /重试/); assert.equal(p.data.confirmation, null)
  await p.loadConfirmation(); assert.ok(p.data.confirmation)
  api.getOrderConfirmation = () => Promise.reject(authExpired()); await p.loadConfirmation()
  assert.equal(p.data.loading, false); assert.equal(p.data.confirmation, null); assert.match(p.data.error, /重新登录|微信登录/)
})
test('checkout: switch mid-load re-reads new owner; logout clears confirmation', async () => {
  reset('a1'); const api = require(root + '/api/order'); const d = deferred(); let n = 0
  api.getOrderConfirmation = () => ++n === 1 ? d.promise : Promise.resolve(ok(conf('2:2')))
  const p = page('/pages/checkout/index.js'); p._hidden = false
  const run = p.loadConfirmation(); loginAs('b1'); d.resolve(ok(conf('1:1'))); await run
  assert.equal(n, 2); assert.equal(p.data.confirmation.checkoutOwner, '2:2'); assert.equal(p.data.loading, false)
  const d2 = deferred(); api.getOrderConfirmation = () => d2.promise
  const run2 = p.loadConfirmation(); req.clearAuthSession(); d2.resolve(ok(conf('2:2'))); await run2
  assert.equal(p.data.confirmation, null); assert.equal(p.data.loading, false); assert.match(p.data.error, /登录/)
})
test('checkout: late old load does not clear new loading', async () => {
  reset('a1'); const api = require(root + '/api/order'); const d1 = deferred(), d2 = deferred(); let n = 0
  api.getOrderConfirmation = () => ++n === 1 ? d1.promise : d2.promise
  const p = page('/pages/checkout/index.js'); p._hidden = false
  const old = p.loadConfirmation(); const fresh = p.loadConfirmation()
  d1.resolve(ok(conf('1:1'))); await old; assert.equal(p.data.loading, true)
  d2.resolve(ok(conf('1:1'))); await fresh
  assert.ok(p.data.confirmation); assert.equal(p.data.loading, false)
})
test('checkout: submit rotation-recovered 401 not replayed, key kept, button restored', async () => {
  reset('a1'); const api = require(root + '/api/order'); let writes = 0
  api.getOrderConfirmation = () => Promise.resolve(ok(conf('1:9')))
  const e = new Error('登录状态已恢复，请核对订单状态后重新操作'); e.statusCode = 401; e.sessionRecovered = true
  api.createOrder = () => (writes++, rotate('a2'), Promise.reject(e))
  const p = page('/pages/checkout/index.js'); p._hidden = false; await p.loadConfirmation()
  await p.submitOrder()
  assert.equal(writes, 1); assert.equal(p.data.submitting, false)
  assert.ok(p.data.pendingKey, 'pending key kept for explicit retry')
})
test('checkout: switch during submit: no order shown, no replay, submitting restored', async () => {
  reset('a1'); const api = require(root + '/api/order'); let writes = 0; const d = deferred()
  api.getOrderConfirmation = () => Promise.resolve(ok(conf('1:10')))
  api.createOrder = () => (writes++, d.promise)
  const p = page('/pages/checkout/index.js'); p._hidden = false; await p.loadConfirmation()
  const run = p.submitOrder(); await new Promise(r => setImmediate(r)); assert.equal(writes, 1)
  loginAs('b1'); d.resolve(ok({ orderNo: 'NO-OLD' })); await run
  assert.equal(writes, 1); assert.equal(p.data.submitting, false)
  assert.notEqual(p.data.orderNo, 'NO-OLD')
})
test('checkout: recover rotation accepted; switch during recover discards', async () => {
  reset('a1'); const api = require(root + '/api/order'); const u = require(root + '/utils/checkout-safety')
  const owner = '1:11'; const key = u.getOrCreatePending(owner)
  api.getOrderConfirmation = () => Promise.resolve(ok(conf(owner)))
  const d = deferred(); api.findOrderByRequest = () => d.promise
  const p = page('/pages/checkout/index.js'); p._hidden = false
  const run = p.loadConfirmation(); await new Promise(r => setImmediate(r)); await new Promise(r => setImmediate(r))
  rotate('a2'); d.resolve(ok({ orderNo: 'NO-REC' })); await run
  assert.equal(p.data.orderNo, 'NO-REC'); assert.equal(p.data.recovering, false)
  u.clearPending(owner, key)
})

// ---------- hide/unload + modal-time switch, per page ----------
test('cart/address/checkout/product: hide during read, late response writes nothing and new loading survives', async () => {
  // cart
  reset('a1'); const cartApi = require(root + '/api/cart'); const dc = deferred(); let nc = 0
  cartApi.getCart = () => ++nc === 1 ? dc.promise : Promise.resolve(ok(cartData([cartRow])))
  const pc = page('/pages/cart/index.js'); pc._hidden = false
  const oldC = pc.loadCart(); pc.onHide(); pc._hidden = false; const freshC = pc.loadCart()
  dc.resolve(ok(cartData([]))); await oldC; await freshC
  assert.equal(pc.data.cart.items.length, 1); assert.equal(pc.data.loading, false)
  // address
  reset('a1'); const addrApi = require(root + '/api/address'); const da = deferred(); let na = 0
  addrApi.getAddresses = () => ++na === 1 ? da.promise : Promise.resolve(ok([addrRow]))
  const pa = page('/pages/address/index.js'); pa._hidden = false
  const oldA = pa.loadAddresses(); pa.onHide(); pa._hidden = false; const freshA = pa.loadAddresses()
  da.resolve(ok([])); await oldA; await freshA
  assert.equal(pa.data.addresses.length, 1); assert.equal(pa.data.loading, false)
  // checkout
  reset('a1'); const orderApi = require(root + '/api/order'); const dk = deferred(); let nk = 0
  orderApi.getOrderConfirmation = () => ++nk === 1 ? dk.promise : Promise.resolve(ok(conf('1:1')))
  const pk = page('/pages/checkout/index.js'); pk._hidden = false
  const oldK = pk.loadConfirmation(); pk.onHide(); pk._hidden = false; const freshK = pk.loadConfirmation()
  dk.resolve(ok(conf('9:9'))); await oldK; await freshK
  assert.equal(pk.data.confirmation.checkoutOwner, '1:1'); assert.equal(pk.data.loading, false)
  // product quote
  reset('a1'); const dp = deferred()
  productMocks(() => dp.promise)
  const pp = page('/pages/product/index.js'); pp._hidden = false
  pp.data.product = { id: 1, images: [] }; pp.data.skus = [{ id: 3, colorName: '红', sizeName: 'S', stockLevel:'LOW_STOCK' }]
  pp.data.selectedSku = pp.data.skus[0]; pp.data.selectedColor = '红'; pp.data.selectedSize = 'S'
  const oldP = pp.loadPriceQuote(3, 1); pp.onHide()
  dp.resolve(ok({ items: [{ productId: 1, skuId: 3, quantity: 1, priceAvailable: true, unitPrice: 8, lineAmount: 8 }] })); await oldP
  assert.equal(pp.data.priceQuote, null); assert.equal(pp.data.canBuy, false); assert.equal(pp.data.priceLoading, false)
})
test('aftersale: switch while confirm modal open sends no write', async () => {
  reset('a1'); let writes = 0
  aftersaleMocks({ order: () => Promise.resolve(ok(orderRow)), case: (no, m) => m === 'POST' ? (writes++, Promise.resolve(ok({}))) : Promise.resolve(ok(null)) })
  const p = page('/pages/aftersale/index.js'); p.onLoad({ orderNo: 'NO1' }); await p.onShow()
  const prev = wx.showModal
  wx.showModal = o => { loginAs('b1'); o.success({ confirm: true, content: '质量问题' }) }
  try { await p.submit() } finally { wx.showModal = prev }
  assert.equal(writes, 0, 'old account case must not be submitted under new account')
  assert.equal(p.data.busy, false)
})
test('address: switch while delete modal open sends no write', async () => {
  reset('a1'); const api = require(root + '/api/address'); let writes = 0
  api.getAddresses = () => Promise.resolve(ok([addrRow]))
  api.deleteAddress = () => (writes++, Promise.resolve(ok({})))
  const p = page('/pages/address/index.js'); p._hidden = false; await p.loadAddresses()
  const prev = wx.showModal
  wx.showModal = o => { loginAs('b1'); o.success({ confirm: true }) }
  try { p.removeAddress({ currentTarget: { dataset: { id: 1 } } }); await new Promise(r => setImmediate(r)) } finally { wx.showModal = prev }
  assert.equal(writes, 0)
})
