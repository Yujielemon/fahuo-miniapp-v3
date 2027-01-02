'use strict'
// V7 night A (Issue #112, 022): long-list setData regressions.
// Orders: logic-only items/shareOrders never cross setData, redundant
// _syncBanners resends nothing, banner-only changes send banner fields
// alone. Index: page append and requote are index/field patches, and
// the retained-product cap is explicit instead of silent truncation.
const test = require('node:test')
const assert = require('node:assert/strict')
const path = require('node:path')
const root = path.resolve(__dirname, '../miniprogram')
const storage = new Map()
global.wx = {
  getStorageSync: k => storage.get(k),
  setStorageSync: (k, v) => storage.set(k, v),
  removeStorageSync: k => storage.delete(k),
  navigateTo: () => {},
  showToast: () => {},
  stopPullDownRefresh: () => {},
  pageScrollTo: () => {},
}
const ok = data => ({ code: 'SUCCESS', data })
const request = require(root + '/utils/request')
function page(file) {
  let config
  global.Page = x => { config = x }
  delete require.cache[require.resolve(root + file)]
  require(root + file)
  const p = { ...config, data: structuredClone(config.data), setDataLog: [] }
  p.setData = function (v) {
    this.setDataLog.push({ keys: Object.keys(v), bytes: Buffer.byteLength(JSON.stringify(v)) })
    for (const [k, val] of Object.entries(v)) {
      const m = k.match(/^([A-Za-z]+)\[(\d+)\](?:\.(\w+))?$/)
      if (m && m[3]) this.data[m[1]][Number(m[2])][m[3]] = val
      else if (m) this.data[m[1]][Number(m[2])] = val
      else this.data[k] = val
    }
  }
  return p
}
const formal = n => ({
  cursor: String(n), orderNo: 'ORDER-' + n, category: 'WAIT_SHIP',
  orderStatus: 'PAID', paymentStatus: 'PAID', fulfillmentStatus: 'UNFULFILLED',
  payableAmount: 20, paidAmount: 20, createdAt: '2027-01-01T10:00:01',
})
const share = id => ({
  id, status: 'PENDING_REVIEW', amountInput: 20, paidAmount: 20,
  productName: '分享商品' + id, createdAt: '2027-01-01T10:00:59',
})

test('orders long list: logic lists stay off setData, redundant sync resends nothing', async () => {
  request.storeAuthSession({ accessToken: 'a1', refreshToken: 'a1-refresh' })
  const orderApi = require(root + '/api/order')
  const shareApi = require(root + '/api/share-order')
  let formalPage = 0, formalEmpty = false
  orderApi.listOrders = async () => ok(formalEmpty
    ? { items: [], hasMore: false }
    : formalPage++ === 0
      ? { items: [formal(30), formal(29)], hasMore: true, nextCursor: '29' }
      : { items: [formal(28)], hasMore: false })
  shareApi.listMyShareOrders = async () => ok([share(7)])
  const p = page('/pages/orders/index.js')
  p.onLoad({})
  p._hidden = false
  await p.refresh()
  assert.equal(p.data.items.length, 2)
  assert.equal(p.data.shareOrders.length, 1)
  assert.equal(p.data.displayItems.length, 3)
  assert.ok(p.setDataLog.every(x => !x.keys.includes('items') && !x.keys.includes('shareOrders')),
    'logic-only lists must not cross setData: ' + JSON.stringify(p.setDataLog.map(x => x.keys)))
  // Redundant rebuilds with unchanged inputs send nothing at all.
  p.setDataLog.length = 0
  p.rebuild(); p.rebuild(); p._syncBanners()
  assert.equal(p.setDataLog.length, 0, 'unchanged display+banner must not resend')
  // Load-more: the new page still arrives exactly once, deduplicated.
  await p.loadMore()
  assert.deepEqual(p.data.items.map(x => x.orderNo), ['ORDER-30', 'ORDER-29', 'ORDER-28'])
  assert.equal(p.data.displayItems.filter(x => x.kind === 'ORDER').length, 3)
  assert.ok(p.setDataLog.every(x => !x.keys.includes('items') && !x.keys.includes('shareOrders')))
  // Category switch re-filters locally for shares and refetches formal.
  formalEmpty = true
  await p.selectFilter({ currentTarget: { dataset: { filter: 'UNPAID' } } })
  assert.equal(p.data.items.length, 0)
  assert.equal(p.data.displayItems.length, 0, 'wait-ship share card is filtered out under UNPAID')
  await p.selectFilter({ currentTarget: { dataset: { filter: 'WAIT_SHIP' } } })
  assert.equal(p.data.displayItems.length, 1, 'share card reappears under its own category')
})

test('index long list: append/requote are patches and the cap is explicit', async () => {
  const productApi = require(root + '/api/product')
  const pricingApi = require(root + '/api/pricing')
  let calls = 0
  productApi.listProducts = async () => ok(++calls === 1
    ? { items: [{ id: 1, representativeSku: { id: 11, skuCode: 'S1' } }, { id: 2 }], hasMore: true, nextSort: 0, nextId: 2 }
    : { items: [{ id: 3 }, { id: 2 }], hasMore: true, nextSort: 0, nextId: 3 })
  pricingApi.quotePrices = async items => ok({
    items: items.map(x => ({ productId: 1, skuId: x.skuId, priceAvailable: true, unitPrice: 12.5 })),
  })
  const p = page('/pages/index/index.js')
  await p.refreshCatalog()
  assert.deepEqual(p.data.products.map(x => x.id), [1, 2])
  assert.equal(p.data.products[0].priceLabel, '¥12.50')
  p.setDataLog.length = 0
  await p.loadMore()
  assert.deepEqual(p.data.products.map(x => x.id), [1, 2, 3], 'append dedupes by id')
  assert.ok(p.setDataLog.some(x => x.keys.includes('products[2]')), 'append is an index patch')
  assert.ok(p.setDataLog.every(x => !x.keys.includes('products')),
    'whole product list must not cross setData on append')
  // Requote sends field patches only.
  p.setDataLog.length = 0
  await p.requote(p.data.products)
  assert.ok(p.setDataLog.length > 0)
  assert.ok(p.setDataLog.every(x => x.keys.every(k => /^products\[\d+\]\.(priceLabel|priceReady)$/.test(k))),
    'requote patch keys: ' + JSON.stringify(p.setDataLog.map(x => x.keys)))
  // Retained cap: explicit message, no further fetch, nothing dropped.
  p.data.products = Array.from({ length: 600 }, (_, i) => ({ id: i + 1 }))
  p.data.hasMore = true
  p._cursor = { sort: 0, id: 600 }
  const before = calls
  await p.loadMore()
  assert.equal(calls, before, 'cap must not fetch another page')
  assert.equal(p.data.products.length, 600, 'cap must not silently truncate retained rows')
  assert.match(p.data.moreError, /已加载较多商品/)
})
