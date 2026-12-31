// V4-C (Issue #97 F05-orders/F06/F07/F09/F11) behaviour tests for the
// orders page: session-epoch guard, converted share cards following the
// formal order, full-precision sorting, partial share failure and share
// history pagination past 50. Synthetic data only.
const test = require('node:test')
const assert = require('node:assert/strict')
const path = require('node:path')
const root = path.resolve(__dirname, '../miniprogram')
const storage = new Map()
let nav = ''
let toasts = []
let modalImpl = o => o.success({ confirm: true })
global.wx = {
  getStorageSync: k => storage.get(k),
  setStorageSync: (k, v) => storage.set(k, v),
  removeStorageSync: k => storage.delete(k),
  navigateTo: o => { nav = o.url },
  showToast: o => { toasts.push(o.title) },
  showModal: o => modalImpl(o),
  stopPullDownRefresh: () => {},
}
const request = require(root + '/utils/request')
const orderApi = require(root + '/api/order')
const shareApi = require(root + '/api/share-order')
const sharePayment = require(root + '/utils/share-payment')
const ok = data => ({ code: 'SUCCESS', data })
const deferred = () => { let resolve, reject; const promise = new Promise((r, j) => { resolve = r; reject = j }); return { promise, resolve, reject } }
function page() {
  let config
  global.Page = x => { config = x }
  delete require.cache[require.resolve(root + '/pages/orders/index.js')]
  require(root + '/pages/orders/index.js')
  const p = { ...config, data: structuredClone(config.data), setData(v) { Object.assign(this.data, v) } }
  p.onLoad({})
  p._hidden = false
  return p
}
function login(token) { request.storeAuthSession({ accessToken: token, refreshToken: token + '-refresh' }) }
function rotate(token) { storage.set('fahuo_consumer_access_token', token) }
const formal = (n, category, extra = {}) => ({
  cursor: String(n), orderNo: 'ORDER-' + n, category,
  orderStatus: category === 'SHIPPED' ? 'SHIPPED' : category === 'UNPAID' ? 'PENDING_PAYMENT' : 'PAID',
  paymentStatus: category === 'UNPAID' ? 'UNPAID' : 'PAID',
  fulfillmentStatus: category === 'SHIPPED' ? 'SHIPPED' : 'UNFULFILLED',
  payableAmount: 20, paidAmount: 20, createdAt: '2026-12-01T10:00:01', ...extra,
})
const share = (id, extra = {}) => ({
  id, status: 'PENDING_REVIEW', amountInput: 20, paidAmount: 20,
  productName: '分享商品' + id, createdAt: '2026-12-01T10:00:59', ...extra,
})
const converted = (id, formalCategory, extra = {}) => share(id, {
  status: 'PAID', salesOrderNo: 'ORDER-' + id, formalCategory,
  formalOrderStatus: formalCategory === 'SHIPPED' ? 'SHIPPED'
    : formalCategory === 'CLOSED' ? 'CLOSED'
    : formalCategory === 'COMPLETED' ? 'COMPLETED'
    : formalCategory === 'AFTERSALE' ? 'REFUNDED' : 'PAID',
  formalPaymentStatus: 'PAID',
  formalFulfillmentStatus: formalCategory === 'SHIPPED' ? 'SHIPPED' : 'UNFULFILLED',
  ...extra,
})
function mocks({ orders, shares }) {
  orderApi.listOrders = orders || (async () => ok({ items: [], hasMore: false }))
  shareApi.listMyShareOrders = shares || (async () => ok([]))
  nav = ''; toasts = []; modalImpl = o => o.success({ confirm: true })
}
const keys = p => p.data.displayItems.map(x => x.kind + ':' + (x.kind === 'SHARE' ? x.id : x.orderNo))
const labels = p => p.data.displayItems.map(x => x.statusLabel)

test('F05 same-session token rotation is accepted for formal and share lists', async () => {
  login('a1')
  const fo = deferred(), sh = deferred()
  mocks({ orders: () => fo.promise, shares: () => sh.promise })
  const p = page()
  const pending = p.refresh()
  rotate('a2') // refresh rotation: same epoch, new token string
  sh.resolve(ok([share(1)]))
  fo.resolve(ok({ items: [formal(2, 'WAIT_SHIP')], hasMore: false }))
  await pending
  assert.deepEqual(keys(p).sort(), ['ORDER:ORDER-2', 'SHARE:1'])
  assert.equal(p.data.error, '')
  assert.equal(p.data.loading, false)
})

test('F05 account switch: late old responses never write or clear new loading', async () => {
  login('a1')
  const oldFo = deferred(), oldSh = deferred(), newFo = deferred(), newSh = deferred()
  let orderCall = 0, shareCall = 0
  mocks({
    orders: () => (++orderCall === 1 ? oldFo.promise : newFo.promise),
    shares: () => (++shareCall === 1 ? oldSh.promise : newSh.promise),
  })
  const p = page()
  const oldPending = p.refresh()
  login('b1') // switch account, page re-reads under B
  const newPending = p.refresh()
  assert.equal(p.data.loading, true)
  oldFo.resolve(ok({ items: [formal(1, 'WAIT_SHIP')], hasMore: false }))
  oldSh.resolve(ok([share(1)]))
  await oldPending
  assert.equal(p.data.loading, true, 'old finally must not clear new loading')
  assert.equal(p.data.shareLoading, true)
  assert.deepEqual(p.data.items, [])
  assert.deepEqual(p.data.shareOrders, [])
  newFo.resolve(ok({ items: [formal(9, 'WAIT_SHIP')], hasMore: false }))
  newSh.resolve(ok([share(9)]))
  await newPending
  assert.deepEqual(keys(p).sort(), ['ORDER:ORDER-9', 'SHARE:9'])
})

test('F05 hide and logout: late response is inert, no old-account residue', async () => {
  login('a1')
  const fo = deferred(), sh = deferred()
  mocks({ orders: () => fo.promise, shares: () => sh.promise })
  const p = page()
  const pending = p.refresh()
  p.onHide()
  request.clearAuthSession()
  fo.resolve(ok({ items: [formal(1, 'WAIT_SHIP')], hasMore: false }))
  sh.resolve(ok([share(1)]))
  await pending
  assert.deepEqual(p.data.displayItems, [])
  assert.equal(p.data.loading, false)
  mocks({})
  await p.onShow()
  assert.equal(p.data.loginRequired, true)
  assert.deepEqual(p.data.displayItems, [])
})

test('F05/F07 out-of-order filter responses and reversed stream arrival agree', async () => {
  login('a1')
  const all = deferred(), shipped = deferred()
  mocks({
    orders: f => (f === 'ALL' ? all.promise : shipped.promise),
    shares: async () => ok([converted(3, 'SHIPPED', { createdAt: '2026-12-01T10:00:59' })]),
  })
  const p = page()
  const first = p.refresh()
  const second = p.selectFilter({ currentTarget: { dataset: { filter: 'SHIPPED' } } })
  shipped.resolve(ok({ items: [formal(3, 'SHIPPED')], hasMore: false }))
  await second
  all.resolve(ok({ items: [formal(8, 'WAIT_SHIP')], hasMore: false }))
  await first
  // Converted share + its formal order count once, as shipped.
  assert.deepEqual(keys(p), ['SHARE:3'])
  assert.deepEqual(labels(p), ['已发货'])
})

test('F06 converted share follows formal state when formal is not on the page', async () => {
  login('a1')
  mocks({
    orders: async () => ok({ items: [], hasMore: false }),
    shares: async () => ok([converted(5, 'SHIPPED')]),
  })
  const p = page()
  await p.refresh()
  assert.deepEqual(labels(p), ['已发货'])
  await p.selectFilter({ currentTarget: { dataset: { filter: 'WAIT_SHIP' } } })
  assert.deepEqual(p.data.displayItems, [], 'shipped converted share must leave WAIT_SHIP')
  await p.selectFilter({ currentTarget: { dataset: { filter: 'SHIPPED' } } })
  assert.deepEqual(keys(p), ['SHARE:5'])
  p.openFormal({ currentTarget: { dataset: { no: 'ORDER-5' } } })
  assert.equal(nav, '/pages/order-detail/index?orderNo=ORDER-5')
})

test('F06 cancelled, refunded, completed, unpaid and review converted shares', async () => {
  login('a1')
  const rows = [
    converted(11, 'CLOSED', { createdAt: '2026-12-01T09:00:00' }),
    converted(12, 'AFTERSALE', { createdAt: '2026-12-01T09:01:00' }),
    converted(13, 'COMPLETED', { createdAt: '2026-12-01T09:02:00' }),
    converted(14, 'UNPAID', { status: 'APPROVED', formalOrderStatus: 'PENDING_PAYMENT', createdAt: '2026-12-01T09:03:00' }),
    converted(15, 'REVIEW', { formalOrderStatus: 'PAYMENT_REVIEW', createdAt: '2026-12-01T09:04:00' }),
    converted(16, 'WAIT_SHIP', { createdAt: '2026-12-01T09:05:00' }),
  ]
  mocks({ orders: async () => ok({ items: [], hasMore: false }), shares: async () => ok(rows) })
  const p = page()
  await p.refresh()
  const byId = Object.fromEntries(p.data.displayItems.map(x => [x.id, x.statusLabel]))
  assert.equal(byId[11], '已关闭')
  assert.equal(byId[12], '已全额退款')
  assert.equal(byId[13], '已完成')
  assert.equal(byId[14], '待付款')
  assert.equal(byId[15], '付款核实')
  assert.equal(byId[16], '已付款，待发货')
  await p.selectFilter({ currentTarget: { dataset: { filter: 'AFTERSALE' } } })
  assert.deepEqual(keys(p), ['SHARE:12'])
  await p.selectFilter({ currentTarget: { dataset: { filter: 'UNPAID' } } })
  assert.deepEqual(keys(p), ['SHARE:14'])
})

test('F06 old backend without formal category never hardcodes wait-ship', async () => {
  login('a1')
  const legacy = share(21, { status: 'PAID', salesOrderNo: 'ORDER-21' })
  mocks({
    orders: async f => ok({ items: f === 'SHIPPED' ? [formal(21, 'SHIPPED')] : [], hasMore: false }),
    shares: async () => ok([legacy]),
  })
  const p = page()
  await p.refresh()
  assert.deepEqual(labels(p), ['已生成正式订单，状态待核实'])
  await p.selectFilter({ currentTarget: { dataset: { filter: 'SHIPPED' } } })
  // R24: the newer formal row reconciles into the retained share card,
  // which stays the single representative with the real shipped state.
  assert.deepEqual(keys(p), ['SHARE:21'], 'single card carries the formal state, not lost or doubled')
  assert.deepEqual(labels(p), ['已发货'])
})

test('F07 same minute different seconds and fractions sort by original time', async () => {
  login('a1')
  mocks({
    orders: async () => ok({ items: [formal(31, 'WAIT_SHIP', { createdAt: '2026-12-01T10:00:01.500' })], hasMore: false }),
    shares: async () => ok([
      share(32, { createdAt: '2026-12-01T10:00:59' }),
      share(33, { createdAt: '2026-12-01T10:00:01.900' }),
      share(34, { createdAt: '2026-12-01T10:00:01.500' }),
    ]),
  })
  const p = page()
  await p.refresh()
  // 59s first, then .900, then the .500 tie broken deterministically (share before formal).
  assert.deepEqual(keys(p), ['SHARE:32', 'SHARE:33', 'SHARE:34', 'ORDER:ORDER-31'])
})

test('F09 share failure keeps formal list, marks partial failure, retries alone', async () => {
  login('a1')
  let shareCalls = 0, orderCalls = 0
  mocks({
    orders: async () => { orderCalls++; return ok({ items: [formal(41, 'WAIT_SHIP')], hasMore: false }) },
    shares: async () => { shareCalls++; if (shareCalls === 1) { const e = new Error('服务暂不可用'); e.statusCode = 503; throw e } return ok([share(42)]) },
  })
  const p = page()
  await p.refresh()
  assert.deepEqual(keys(p), ['ORDER:ORDER-41'])
  assert.match(p.data.shareError, /分享单.*失败|部分/)
  await p.retryShare()
  assert.equal(orderCalls, 1, 'share retry must not refetch formal orders')
  assert.equal(p.data.shareError, '')
  assert.deepEqual(keys(p).sort(), ['ORDER:ORDER-41', 'SHARE:42'])
})

test('F09 share failure with empty formal list is not shown as no orders', async () => {
  login('a1')
  mocks({
    orders: async () => ok({ items: [], hasMore: false }),
    shares: async () => { throw new Error('down') },
  })
  const p = page()
  await p.refresh()
  assert.equal(p.data.loaded, true)
  assert.deepEqual(p.data.displayItems, [])
  assert.ok(p.data.shareError, 'partial failure must be visible instead of an empty state')
})

test('F09 invalid share payload is a partial failure, formal list retained', async () => {
  login('a1')
  mocks({
    orders: async () => ok({ items: [formal(43, 'WAIT_SHIP')], hasMore: false }),
    shares: async () => ok({ nope: true }),
  })
  const p = page()
  await p.refresh()
  assert.deepEqual(keys(p), ['ORDER:ORDER-43'])
  assert.ok(p.data.shareError)
})

test('formal failure keeps share cards visible with an error', async () => {
  login('a1')
  mocks({
    orders: async () => { throw new Error('正式订单读取失败') },
    shares: async () => ok([share(44)]),
  })
  const p = page()
  await p.refresh()
  assert.deepEqual(keys(p), ['SHARE:44'])
  assert.match(p.data.error, /正式订单/)
})

test('F11 more than 51 share history entries are all reachable without dup or gap', async () => {
  login('a1')
  const all = Array.from({ length: 55 }, (_, i) => share(55 - i, {
    createdAt: '2026-12-01T10:' + String(54 - i).padStart(2, '0') + ':00',
  }))
  const seenCursors = []
  mocks({
    orders: async () => ok({ items: [], hasMore: false }),
    shares: async (beforeId, size) => {
      seenCursors.push(beforeId || null)
      const rows = all.filter(x => !beforeId || x.id < Number(beforeId)).slice(0, size || 50)
      return ok(rows)
    },
  })
  const p = page()
  await p.refresh()
  let guard = 0
  while (p.data.shareHasMore && guard++ < 10) await p.loadMore()
  assert.equal(p.data.shareOrders.length, 55)
  assert.equal(new Set(p.data.shareOrders.map(x => x.id)).size, 55)
  assert.equal(p.data.displayItems.length, 55)
  assert.ok(p.data.displayItems.some(x => x.id === 1), 'oldest (55th) share reachable')
  assert.equal(p.data.shareHasMore, false)
  assert.ok(seenCursors.length >= 3)
})

test('F11 legacy backend returning 50 ignoring pagination is kept whole, no loop', async () => {
  login('a1')
  const rows = Array.from({ length: 50 }, (_, i) => share(50 - i))
  let shareCalls = 0
  mocks({
    orders: async () => ok({ items: [], hasMore: false }),
    shares: async () => { shareCalls++; return ok(rows) },
  })
  const p = page()
  await p.refresh()
  assert.equal(p.data.shareOrders.length, 50)
  assert.equal(p.data.shareHasMore, false)
  await p.loadMore()
  assert.equal(shareCalls, 1)
})

test('pagination overlap in both streams deduplicates, cross-stream too', async () => {
  login('a1')
  let orderCall = 0, shareCall = 0
  mocks({
    orders: async (f, cursor) => {
      orderCall++
      if (!cursor) return ok({ items: [formal(61, 'SHIPPED'), formal(60, 'WAIT_SHIP')], hasMore: true, nextCursor: '60' })
      return ok({ items: [formal(60, 'WAIT_SHIP'), formal(59, 'WAIT_SHIP')], hasMore: false })
    },
    shares: async beforeId => {
      shareCall++
      if (!beforeId) {
        const rows = Array.from({ length: 21 }, (_, i) => share(100 - i))
        rows[0] = converted(61, 'SHIPPED', { salesOrderNo: 'ORDER-61', createdAt: '2026-12-01T09:00:00' })
        return ok(rows)
      }
      // Overlapping page repeats the cursor row.
      return ok([share(Number(beforeId)), share(Number(beforeId) - 1)])
    },
  })
  const p = page()
  await p.refresh()
  await p.loadMore()
  const orderNos = p.data.displayItems.filter(x => x.kind === 'ORDER').map(x => x.orderNo)
  assert.ok(!orderNos.includes('ORDER-61'), 'formal duplicate of converted share suppressed')
  assert.equal(new Set(keys(p)).size, keys(p).length)
  assert.equal(p.data.items.length, 3)
  assert.equal(new Set(p.data.shareOrders.map(x => x.id)).size, p.data.shareOrders.length)
  assert.ok(orderCall >= 2 && shareCall >= 2)
})

test('share page-two failure keeps page one and formal, retry uses same cursor', async () => {
  login('a1')
  const cursors = []
  let failOnce = true
  mocks({
    orders: async () => ok({ items: [formal(71, 'WAIT_SHIP')], hasMore: false }),
    shares: async (beforeId, size) => {
      cursors.push(beforeId || null)
      if (!beforeId) return ok(Array.from({ length: size }, (_, i) => share(100 - i)))
      if (failOnce) { failOnce = false; throw new Error('page2 down') }
      return ok([share(79)])
    },
  })
  const p = page()
  await p.refresh()
  const firstCount = p.data.shareOrders.length
  await p.loadMore()
  assert.equal(p.data.shareOrders.length, firstCount)
  assert.ok(p.data.shareError)
  assert.ok(keys(p).includes('ORDER:ORDER-71'))
  await p.retryShare()
  assert.equal(p.data.shareError, '')
  assert.ok(p.data.shareOrders.some(x => x.id === 79))
  assert.equal(cursors[1], cursors[2], 'retry reuses the failed cursor')
})

test('filter switch keeps already-paged share history without refetching shares', async () => {
  login('a1')
  let shareCalls = 0
  const all = Array.from({ length: 30 }, (_, i) => share(30 - i, i === 29 ? { status: 'REJECTED' } : {}))
  mocks({
    orders: async () => ok({ items: [], hasMore: false }),
    shares: async (beforeId, size) => { shareCalls++; return ok(all.filter(x => !beforeId || x.id < Number(beforeId)).slice(0, size || 50)) },
  })
  const p = page()
  await p.refresh()
  await p.loadMore()
  assert.equal(p.data.shareOrders.length, 30)
  const callsBefore = shareCalls
  await p.selectFilter({ currentTarget: { dataset: { filter: 'AFTERSALE' } } })
  assert.equal(shareCalls, callsBefore)
  assert.deepEqual(keys(p), ['SHARE:1'], 'deep-paged rejected share still filterable')
})

test('loadMore after rotation uses cursor; after switch it re-reads instead', async () => {
  login('a1')
  const cursors = []
  mocks({
    orders: async (f, cursor) => {
      cursors.push(cursor || null)
      if (!cursor) return ok({ items: [formal(81, 'WAIT_SHIP')], hasMore: true, nextCursor: '81' })
      return ok({ items: [formal(80, 'WAIT_SHIP')], hasMore: false })
    },
    shares: async () => ok([]),
  })
  const p = page()
  await p.refresh()
  rotate('a2')
  await p.loadMore()
  assert.deepEqual(cursors, [null, '81'])
  assert.equal(p.data.items.length, 2)
  // Switch account: loadMore must not continue the old cursor.
  login('b1')
  p.data.hasMore = true; p._cursor = '80'
  await p.loadMore()
  assert.equal(cursors[cursors.length - 1], null)
  assert.deepEqual(p.data.items.map(x => x.orderNo), ['ORDER-81'])
})

test('write is not submitted when account switches during the confirm modal', async () => {
  login('a1')
  let cancelCalls = 0
  mocks({
    orders: async () => ok({ items: [], hasMore: false }),
    shares: async () => ok([share(91, { status: 'PENDING_PAYMENT' })]),
  })
  shareApi.cancelShareOrder = async () => { cancelCalls++; return ok(share(91, { status: 'CANCELLED' })) }
  const p = page()
  await p.refresh()
  modalImpl = o => { login('b1'); o.success({ confirm: true }) }
  await p.cancelShare({ currentTarget: { dataset: { id: 91 } } })
  assert.equal(cancelCalls, 0, 'old account write must not be replayed under the new account')
})

test('write under same-session rotation succeeds and reloads', async () => {
  login('a1')
  let cancelled = false
  mocks({
    orders: async () => ok({ items: [], hasMore: false }),
    shares: async () => ok([share(92, { status: cancelled ? 'CANCELLED' : 'PENDING_PAYMENT' })]),
  })
  shareApi.cancelShareOrder = async () => { rotate('a2'); cancelled = true; return ok(share(92, { status: 'CANCELLED' })) }
  const p = page()
  await p.refresh()
  await p.cancelShare({ currentTarget: { dataset: { id: 92 } } })
  assert.equal(p.data.shareOrders[0].status, 'CANCELLED')
  assert.equal(p.data.shareBusyId, null)
})

test('confirm-price does not pay the difference after an account switch', async () => {
  login('a1')
  let payCalls = 0
  const raw = share(93, { status: 'PRICE_CONFIRMING', amountInput: 80, amountApproved: 90, freight: 5, paidAmount: 80 })
  mocks({ orders: async () => ok({ items: [], hasMore: false }), shares: async () => ok([raw]) })
  shareApi.confirmSharePrice = async () => { login('b1'); return ok({ ...raw, priceConfirmedAt: '2026-12-01T10:00:00' }) }
  sharePayment.payShareOrder = async () => { payCalls++; return { status: 'PAID' } }
  const p = page()
  await p.refresh()
  await p.confirmPrice({ currentTarget: { dataset: { id: 93, accept: 'true' } } })
  assert.equal(payCalls, 0)
})

test('openShare/openOrder after switch do not navigate with old data', async () => {
  login('a1')
  mocks({
    orders: async () => ok({ items: [formal(95, 'WAIT_SHIP')], hasMore: false }),
    shares: async () => ok([share(96)]),
  })
  const p = page()
  await p.refresh()
  login('b1')
  p.openShare({ currentTarget: { dataset: { id: 96 } } })
  assert.equal(nav, '')
  await new Promise(r => setImmediate(r))
  assert.deepEqual(keys(p).sort(), ['ORDER:ORDER-95', 'SHARE:96'], 're-read under new session')
})

const tick = () => new Promise(r => setImmediate(r))

test('F09 v2 both streams failing shows combined failure, reload-both entry, then recovers', async () => {
  login('a1')
  let down = true
  mocks({
    orders: async () => { if (down) throw new Error('offline'); return ok({ items: [formal(101, 'WAIT_SHIP')], hasMore: false }) },
    shares: async () => { if (down) throw new Error('offline'); return ok([share(102)]) },
  })
  const p = page()
  await p.onShow()
  assert.deepEqual(p.data.displayItems, [])
  assert.equal(p.data.bothFailed, true)
  assert.match(p.data.error, /均加载失败/)
  assert.match(p.data.shareError, /均加载失败/)
  assert.doesNotMatch(p.data.shareError, /正式订单已显示/)
  assert.doesNotMatch(p.data.error, /分享单已显示/)
  // WXML must expose a visible reload-both entry for the empty dual failure.
  const wxml = require('node:fs').readFileSync(root + '/pages/orders/index.wxml', 'utf8')
  assert.match(wxml, /bothFailed&&!displayItems\.length[\s\S]*?bindtap="refresh">重新加载/)
  assert.match(wxml, /error&&!bothFailed[\s\S]*?bindtap="retryFormal"/)
  down = false
  await p.refresh() // the reload-both entry
  assert.equal(p.data.bothFailed, false)
  assert.equal(p.data.error, '')
  assert.equal(p.data.shareError, '')
  assert.deepEqual(keys(p).sort(), ['ORDER:ORDER-101', 'SHARE:102'])
})

test('F09 v2 formal fails first while share still loading, then share fails too', async () => {
  login('a1')
  const fo = deferred(), sh = deferred()
  mocks({ orders: () => fo.promise, shares: () => sh.promise })
  const p = page()
  const pending = p.refresh()
  fo.reject(new Error('offline'))
  await tick()
  assert.equal(p.data.bothFailed, false)
  assert.match(p.data.error, /正式订单加载失败，分享单加载中/)
  assert.doesNotMatch(p.data.error, /已显示/)
  assert.equal(p.data.shareError, '')
  sh.reject(new Error('offline'))
  await pending
  assert.equal(p.data.bothFailed, true)
  assert.match(p.data.shareError, /均加载失败/)
  assert.doesNotMatch(p.data.shareError, /正式订单已显示/)
})

test('F09 v2 share fails first while formal still loading, then formal fails too', async () => {
  login('a1')
  const fo = deferred(), sh = deferred()
  mocks({ orders: () => fo.promise, shares: () => sh.promise })
  const p = page()
  const pending = p.refresh()
  sh.reject(new Error('offline'))
  await tick()
  assert.equal(p.data.bothFailed, false)
  assert.match(p.data.shareError, /分享单加载失败，正式订单加载中/)
  assert.doesNotMatch(p.data.shareError, /已显示/)
  assert.equal(p.data.error, '')
  fo.reject(new Error('offline'))
  await pending
  assert.equal(p.data.bothFailed, true)
  assert.match(p.data.error, /均加载失败/)
  assert.doesNotMatch(p.data.error, /分享单已显示/)
})

test('F09 v2 single failure with other side succeeding empty does not claim shown', async () => {
  login('a1')
  mocks({
    orders: async () => ok({ items: [], hasMore: false }),
    shares: async () => { throw new Error('offline') },
  })
  const p = page()
  await p.refresh()
  assert.equal(p.data.bothFailed, false)
  assert.match(p.data.shareError, /分享单加载失败，正式订单暂无数据/)
  assert.doesNotMatch(p.data.shareError, /已显示/)
  mocks({
    orders: async () => { throw new Error('offline') },
    shares: async () => ok([]),
  })
  const q = page()
  await q.refresh()
  assert.equal(q.data.bothFailed, false)
  assert.match(q.data.error, /正式订单加载失败，分享单暂无数据/)
  assert.doesNotMatch(q.data.error, /已显示/)
})

test('F09 v2 single failure with other side data keeps it, formal retry alone recovers', async () => {
  login('a1')
  let orderCalls = 0, shareCalls = 0
  mocks({
    orders: async () => { orderCalls++; if (orderCalls === 1) throw new Error('offline'); return ok({ items: [formal(111, 'WAIT_SHIP')], hasMore: false }) },
    shares: async () => { shareCalls++; return ok([share(112)]) },
  })
  const p = page()
  await p.refresh()
  assert.deepEqual(keys(p), ['SHARE:112'])
  assert.match(p.data.error, /正式订单加载失败，分享单已显示/)
  await p.retryFormal()
  assert.equal(shareCalls, 1, 'formal retry must not refetch shares')
  assert.equal(p.data.error, '')
  assert.equal(p.data.bothFailed, false)
  assert.deepEqual(keys(p).sort(), ['ORDER:ORDER-111', 'SHARE:112'])
  // Symmetric wording when shares fail and formal data is shown.
  mocks({
    orders: async () => ok({ items: [formal(113, 'WAIT_SHIP')], hasMore: false }),
    shares: async () => { throw new Error('offline') },
  })
  const q = page()
  await q.refresh()
  assert.match(q.data.shareError, /分享单加载失败，正式订单已显示/)
})

test('F09 v2 failure wording follows the other side from loading to settled', async () => {
  login('a1')
  const fo = deferred()
  mocks({
    orders: () => fo.promise,
    shares: async () => { throw new Error('offline') },
  })
  const p = page()
  const pending = p.refresh()
  await tick()
  assert.match(p.data.shareError, /正式订单加载中/)
  fo.resolve(ok({ items: [], hasMore: false }))
  await pending
  assert.match(p.data.shareError, /正式订单暂无数据/)
  const sh = deferred()
  mocks({
    orders: async () => { throw new Error('offline') },
    shares: () => sh.promise,
  })
  const q = page()
  const pendingQ = q.refresh()
  await tick()
  assert.match(q.data.error, /分享单加载中/)
  sh.resolve(ok([share(121)]))
  await pendingQ
  assert.match(q.data.error, /分享单已显示/)
  assert.deepEqual(keys(q), ['SHARE:121'])
})

test('F09 v2 both failing with retained share data still flags bothFailed', async () => {
  login('a1')
  let phase = 0
  mocks({
    orders: async () => { if (phase === 2) throw new Error('offline'); return ok({ items: [], hasMore: false }) },
    shares: async (beforeId, size) => {
      if (!beforeId) return ok(Array.from({ length: size }, (_, i) => share(200 - i)))
      throw new Error('page2 offline')
    },
  })
  const p = page()
  await p.refresh()
  phase = 1
  await p.loadMore() // share page two fails, page one retained
  assert.ok(p.data.shareError)
  assert.equal(p.data.bothFailed, false)
  phase = 2
  await p.selectFilter({ currentTarget: { dataset: { filter: 'WAIT_SHIP' } } })
  assert.equal(p.data.bothFailed, true, 'retained data must not mask the dual failure')
  assert.ok(p.data.displayItems.length > 0, 'retained share cards stay visible')
  assert.doesNotMatch(p.data.shareError, /正式订单已显示/)
})

test('F09 v3 single-side failure never shows all-loaded footer, retry recovery does', async () => {
  login('a1')
  let shareDown = true
  mocks({
    orders: async () => ok({ items: [formal(131, 'WAIT_SHIP')], hasMore: false }),
    shares: async () => { if (shareDown) throw new Error('offline'); return ok([share(132)]) },
  })
  const p = page()
  await p.onShow()
  assert.deepEqual(keys(p), ['ORDER:ORDER-131'])
  assert.match(p.data.shareError, /分享单加载失败，正式订单已显示/)
  assert.equal(p.data.showAllLoaded, false, 'share failure must not claim all orders shown')
  assert.equal(p.data.showEmpty, false)
  // Footer/empty WXML must key off the computed flags, not raw counts.
  const wxml = require('node:fs').readFileSync(root + '/pages/orders/index.wxml', 'utf8')
  assert.doesNotMatch(wxml, /items\.length\|\|shareOrders\.length/)
  assert.match(wxml, /showAllLoaded[\s\S]*?已显示当前分类全部订单/)
  assert.match(wxml, /hasMore\|\|shareHasMore[\s\S]*?bindtap="loadMore">加载更多/)
  assert.match(wxml, /showEmpty[\s\S]*?暂无此类订单/)
  assert.match(wxml, /showMoreHint[\s\S]*?暂无匹配/)
  shareDown = false
  await p.retryShare()
  assert.equal(p.data.shareError, '')
  assert.equal(p.data.showAllLoaded, true, 'both ok and paging exhausted shows all-loaded')
  // Reverse direction: formal offline, share visible.
  let formalDown = true
  mocks({
    orders: async () => { if (formalDown) throw new Error('offline'); return ok({ items: [formal(133, 'WAIT_SHIP')], hasMore: false }) },
    shares: async () => ok([share(134)]),
  })
  const q = page()
  await q.onShow()
  assert.deepEqual(keys(q), ['SHARE:134'])
  assert.match(q.data.error, /正式订单加载失败，分享单已显示/)
  assert.equal(q.data.showAllLoaded, false)
  formalDown = false
  await q.retryFormal()
  assert.equal(q.data.error, '')
  assert.equal(q.data.showAllLoaded, true)
})

test('F09 v3 share hidden by category filter is not claimed shown, switch and retry recover', async () => {
  login('a1')
  let formalDown = true
  mocks({
    orders: async () => { if (formalDown) throw new Error('offline'); return ok({ items: [], hasMore: false }) },
    shares: async () => ok([share(1)]), // PENDING_REVIEW => WAIT_SHIP
  })
  const p = page()
  p.onLoad({ filter: 'SHIPPED' })
  await p.onShow()
  assert.deepEqual(p.data.displayItems, [])
  assert.equal(p.data.shareOrders.length, 1)
  assert.match(p.data.error, /正式订单加载失败，分享单在当前分类暂无显示/)
  assert.doesNotMatch(p.data.error, /分享单已显示/)
  assert.equal(p.data.showAllLoaded, false)
  assert.equal(p.data.showEmpty, false, 'formal failure must not assert no such orders')
  assert.equal(p.data.showMoreHint, false)
  // Switching to the matching category makes the retained share visible
  // without refetching shares; the banner wording follows visibility.
  await p.selectFilter({ currentTarget: { dataset: { filter: 'WAIT_SHIP' } } })
  assert.deepEqual(keys(p), ['SHARE:1'])
  assert.match(p.data.error, /正式订单加载失败，分享单已显示/)
  assert.equal(p.data.showAllLoaded, false)
  // Switching back hides it again; wording must drop the shown claim.
  await p.selectFilter({ currentTarget: { dataset: { filter: 'SHIPPED' } } })
  assert.deepEqual(p.data.displayItems, [])
  assert.doesNotMatch(p.data.error, /分享单已显示/)
  assert.equal(p.data.showAllLoaded, false)
  assert.equal(p.data.showEmpty, false)
  formalDown = false
  await p.retryFormal()
  assert.equal(p.data.error, '')
  assert.equal(p.data.showEmpty, true, 'both ok, no next page, nothing visible in category')
  assert.equal(p.data.showAllLoaded, false)
})

test('F09 v3 no visible card but next page matches later, empty state withheld', async () => {
  login('a1')
  mocks({
    orders: async () => ok({ items: [], hasMore: false }),
    shares: async (beforeId, size) => {
      if (!beforeId) return ok(Array.from({ length: size }, (_, i) => share(100 - i)))
      return ok([converted(80, 'SHIPPED')])
    },
  })
  const p = page()
  p.onLoad({ filter: 'SHIPPED' })
  await p.onShow()
  assert.deepEqual(p.data.displayItems, [], 'page one shares are all wait-ship')
  assert.equal(p.data.shareHasMore, true)
  assert.equal(p.data.showEmpty, false, 'next share page may match, do not assert no orders')
  assert.equal(p.data.showMoreHint, true)
  assert.equal(p.data.showAllLoaded, false)
  await p.loadMore()
  assert.deepEqual(keys(p), ['SHARE:80'], 'matching share arrives on the next page')
  assert.equal(p.data.showMoreHint, false)
  assert.equal(p.data.showEmpty, false)
  assert.equal(p.data.showAllLoaded, true)
  // Formal stream variant: empty first page with a next page.
  let orderCall = 0
  mocks({
    orders: async () => {
      orderCall++
      if (orderCall === 1) return ok({ items: [], hasMore: true, nextCursor: '9' })
      return ok({ items: [formal(9, 'SHIPPED')], hasMore: false })
    },
    shares: async () => ok([]),
  })
  const q = page()
  q.onLoad({ filter: 'SHIPPED' })
  await q.onShow()
  assert.deepEqual(q.data.displayItems, [])
  assert.equal(q.data.hasMore, true)
  assert.equal(q.data.showEmpty, false)
  assert.equal(q.data.showMoreHint, true)
  await q.loadMore()
  assert.deepEqual(keys(q), ['ORDER:ORDER-9'])
  assert.equal(q.data.showMoreHint, false)
  assert.equal(q.data.showAllLoaded, true)
})

test('F09 v3 partial failure keeps retry and other side load-more both ways', async () => {
  login('a1')
  let shareDown = true, orderCall = 0
  mocks({
    orders: async () => {
      orderCall++
      if (orderCall === 1) return ok({ items: [formal(141, 'WAIT_SHIP')], hasMore: true, nextCursor: '141' })
      return ok({ items: [formal(140, 'WAIT_SHIP')], hasMore: false })
    },
    shares: async () => { if (shareDown) throw new Error('offline'); return ok([]) },
  })
  const p = page()
  await p.onShow()
  assert.ok(p.data.shareError, 'share retry banner retained')
  assert.equal(p.data.hasMore, true, 'formal load-more retained')
  assert.equal(p.data.showAllLoaded, false)
  await p.loadMore()
  assert.deepEqual(keys(p).sort(), ['ORDER:ORDER-140', 'ORDER:ORDER-141'])
  assert.ok(p.data.shareError, 'formal paging does not clear share failure')
  assert.equal(p.data.showAllLoaded, false)
  shareDown = false
  await p.retryShare()
  assert.equal(p.data.shareError, '')
  assert.equal(p.data.showAllLoaded, true)
  // Reverse: formal offline, share paging still works, then formal retry.
  let formalDown = true
  mocks({
    orders: async () => { if (formalDown) throw new Error('offline'); return ok({ items: [], hasMore: false }) },
    shares: async (beforeId, size) => {
      if (!beforeId) return ok(Array.from({ length: size }, (_, i) => share(160 - i)))
      return ok([share(139)])
    },
  })
  const q = page()
  await q.onShow()
  assert.match(q.data.error, /正式订单加载失败，分享单已显示/)
  assert.equal(q.data.shareHasMore, true, 'share load-more retained')
  assert.equal(q.data.showAllLoaded, false)
  await q.loadMore()
  assert.ok(q.data.shareOrders.some(x => x.id === 139))
  assert.ok(q.data.error, 'share paging does not clear formal failure')
  assert.equal(q.data.showAllLoaded, false)
  formalDown = false
  await q.retryFormal()
  assert.equal(q.data.error, '')
  assert.equal(q.data.showAllLoaded, true)
})

test('F09 v3 hidden share with next page offers load-more wording, not shown or empty', async () => {
  login('a1')
  mocks({
    orders: async () => { throw new Error('offline') },
    shares: async (beforeId, size) => {
      if (!beforeId) return ok(Array.from({ length: size }, (_, i) => share(180 - i)))
      return ok([converted(159, 'SHIPPED')])
    },
  })
  const p = page()
  p.onLoad({ filter: 'SHIPPED' })
  await p.onShow()
  assert.deepEqual(p.data.displayItems, [])
  assert.match(p.data.error, /当前分类暂无已显示订单，可加载更多或单独重试/)
  assert.doesNotMatch(p.data.error, /分享单已显示/)
  assert.equal(p.data.shareHasMore, true)
  assert.equal(p.data.showEmpty, false)
  assert.equal(p.data.showAllLoaded, false)
  await p.loadMore()
  assert.deepEqual(keys(p), ['SHARE:159'])
  assert.match(p.data.error, /正式订单加载失败，分享单已显示/)
  assert.equal(p.data.showAllLoaded, false, 'formal still failed after share paging')
})

// ---- V5 A (Issue #99 R24/R25/R31) ----
const orderList = require(root + '/utils/order-list')

test('R24 stale share WAIT_SHIP does not cover formal retry SHIPPED, category switches follow', async () => {
  login('a1')
  let formalDown = true
  mocks({
    orders: async f => {
      if (formalDown) throw new Error('offline')
      return ok({ items: f === 'WAIT_SHIP' ? [] : [formal(1, 'SHIPPED')], hasMore: false })
    },
    shares: async () => ok([converted(1, 'WAIT_SHIP')]),
  })
  const p = page()
  await p.refresh()
  assert.deepEqual(labels(p), ['已付款，待发货'])
  formalDown = false
  await p.retryFormal()
  assert.deepEqual(keys(p), ['SHARE:1'], 'same order shown once')
  assert.deepEqual(labels(p), ['已发货'], 'formal update wins over cached share card')
  assert.equal(p.data.displayItems[0].category, 'SHIPPED')
  await p.selectFilter({ currentTarget: { dataset: { filter: 'WAIT_SHIP' } } })
  assert.deepEqual(p.data.displayItems, [], 'shipped order leaves WAIT_SHIP after reconciliation')
  await p.selectFilter({ currentTarget: { dataset: { filter: 'SHIPPED' } } })
  assert.deepEqual(keys(p), ['SHARE:1'])
  assert.deepEqual(labels(p), ['已发货'])
})

test('R24 late older share response does not roll back newer formal state', async () => {
  login('a1')
  const sh = deferred()
  let orderCall = 0
  mocks({
    orders: async () => { orderCall++; if (orderCall === 1) throw new Error('offline'); return ok({ items: [formal(2, 'SHIPPED')], hasMore: false }) },
    shares: () => sh.promise,
  })
  const p = page()
  const pending = p.refresh()
  await tick()
  await p.retryFormal() // initiated after the share request, resolves first
  assert.deepEqual(keys(p), ['ORDER:ORDER-2'])
  sh.resolve(ok([converted(2, 'WAIT_SHIP')])) // older snapshot arrives late
  await pending
  assert.deepEqual(keys(p), ['SHARE:2'], 'still a single card')
  assert.deepEqual(labels(p), ['已发货'], 'late stale share must not restore wait-ship')
  await p.selectFilter({ currentTarget: { dataset: { filter: 'WAIT_SHIP' } } })
  assert.deepEqual(p.data.displayItems, [])
})

test('R24 newer share re-read wins over older formal row; formal absent keeps share card', async () => {
  login('a1')
  let shareCall = 0
  mocks({
    orders: async () => ok({ items: [formal(3, 'WAIT_SHIP')], hasMore: false }),
    shares: async () => { shareCall++; return ok([converted(3, shareCall === 1 ? 'WAIT_SHIP' : 'SHIPPED')]) },
  })
  const p = page()
  await p.refresh()
  assert.deepEqual(labels(p), ['已付款，待发货'])
  await p.retryShare() // share stream re-read later than the formal row
  assert.deepEqual(keys(p), ['SHARE:3'])
  assert.deepEqual(labels(p), ['已发货'])
  // Formal order not on the current page: share card retained as-is.
  mocks({
    orders: async () => ok({ items: [], hasMore: false }),
    shares: async () => ok([converted(4, 'CLOSED'), converted(5, 'AFTERSALE')]),
  })
  const q = page()
  await q.refresh()
  assert.deepEqual(keys(q).sort(), ['SHARE:4', 'SHARE:5'])
  assert.deepEqual(labels(q).sort(), ['已关闭', '已全额退款'].sort())
})

test('R24 pagination overlap updates duplicate ids in place, both streams', async () => {
  login('a1')
  mocks({
    orders: async (f, cursor) => !cursor
      ? ok({ items: [formal(60, 'WAIT_SHIP'), formal(59, 'WAIT_SHIP')], hasMore: true, nextCursor: '59' })
      : ok({ items: [formal(60, 'SHIPPED')], hasMore: false }),
    shares: async (beforeId, size) => {
      if (!beforeId) return ok(Array.from({ length: size }, (_, i) => share(100 - i)))
      return ok([share(81, { status: 'REJECTED' })])
    },
  })
  const p = page()
  await p.refresh()
  const shareOrderBefore = p.data.shareOrders.map(x => x.id)
  await p.loadMore()
  assert.equal(p.data.items.filter(x => x.orderNo === 'ORDER-60').length, 1)
  assert.equal(p.data.items.find(x => x.orderNo === 'ORDER-60').category, 'SHIPPED', 'later formal row updates stale copy')
  assert.equal(p.data.shareOrders.filter(x => x.id === 81).length, 1)
  assert.equal(p.data.shareOrders.find(x => x.id === 81).status, 'REJECTED', 'later share row updates stale copy')
  assert.deepEqual(p.data.shareOrders.map(x => x.id), shareOrderBefore, 'position retained while data refreshes')
  assert.equal(new Set(keys(p)).size, keys(p).length)
})

test('R24 buildDisplay dedupes duplicate ids with later row winning', () => {
  const items = [
    { ...formal(7, 'WAIT_SHIP'), statusLabel: '待发货', dateText: '2026-12-01 10:00:01', createdAtFull: '2026-12-01 10:00:01' },
    { ...formal(7, 'SHIPPED'), statusLabel: '已发货', dateText: '2026-12-01 10:00:01', createdAtFull: '2026-12-01 10:00:01' },
  ]
  const shares = [
    { id: 8, status: 'PAID', salesOrderNo: 'ORDER-7', formalCategory: 'WAIT_SHIP', formalOrderStatus: 'PAID', statusLabel: '已付款，待发货', createdAtFull: '2026-12-01 10:00:59' },
    { id: 8, status: 'PAID', salesOrderNo: 'ORDER-7', formalCategory: 'WAIT_SHIP', formalOrderStatus: 'PAID', statusLabel: '已付款，待发货', createdAtFull: '2026-12-01 10:00:59' },
  ]
  const display = orderList.buildDisplay(items, shares, 'ALL')
  assert.equal(display.length, 1, 'same order once across both streams and duplicates')
  assert.equal(display[0].category, 'SHIPPED')
  assert.equal(display[0].statusLabel, '已发货')
  assert.deepEqual(orderList.buildDisplay(items, shares, 'WAIT_SHIP'), [])
  assert.equal(orderList.buildDisplay(items, shares, 'SHIPPED').length, 1)
  // merge / mergeShares update in place.
  const merged = orderList.merge([orderList.decorate(formal(9, 'WAIT_SHIP'))], [formal(9, 'CLOSED')])
  assert.equal(merged.length, 1); assert.equal(merged[0].category, 'CLOSED')
  const mergedShares = orderList.mergeShares([{ id: 9, status: 'PENDING_REVIEW' }], [{ id: 9, status: 'REJECTED' }])
  assert.deepEqual(mergedShares, [{ id: 9, status: 'REJECTED' }])
})

test('R25 cancel in flight survives hide/show, second tap does not resubmit', async () => {
  login('a1')
  let cancelCalls = 0
  const gate = deferred()
  mocks({ orders: async () => ok({ items: [], hasMore: false }), shares: async () => ok([share(91, { status: 'PENDING_PAYMENT' })]) })
  shareApi.cancelShareOrder = async () => { cancelCalls++; await gate.promise; return ok(share(91, { status: 'CANCELLED' })) }
  const p = page()
  await p.refresh()
  const first = p.cancelShare({ currentTarget: { dataset: { id: 91 } } })
  await tick()
  assert.equal(cancelCalls, 1)
  p.onHide()
  await p.onShow()
  assert.equal(p.data.shareBusyId, 91, 'busy marker restored after hide/show')
  await p.cancelShare({ currentTarget: { dataset: { id: 91 } } })
  assert.equal(cancelCalls, 1, 'duplicate cancel must not be submitted')
  gate.resolve()
  await first
  assert.equal(cancelCalls, 1)
  assert.equal(p.data.shareBusyId, null, 'lock released on completion')
})

test('R25 confirm-price and pay in flight survive hide/show without duplicate calls', async () => {
  login('a1')
  let confirmCalls = 0, payCalls = 0
  const gate = deferred()
  const raw = share(93, { status: 'PRICE_CONFIRMING', amountInput: 80, amountApproved: 90, freight: 5, paidAmount: 80 })
  mocks({ orders: async () => ok({ items: [], hasMore: false }), shares: async () => ok([raw]) })
  shareApi.confirmSharePrice = async () => { confirmCalls++; await gate.promise; return ok({ ...raw, priceConfirmedAt: '2026-12-01T10:00:00' }) }
  sharePayment.payShareOrder = async () => { payCalls++; return { status: 'PAID' } }
  const p = page()
  await p.refresh()
  const first = p.confirmPrice({ currentTarget: { dataset: { id: 93, accept: 'true' } } })
  await tick()
  p.onHide(); await p.onShow()
  await p.confirmPrice({ currentTarget: { dataset: { id: 93, accept: 'true' } } })
  await p.cancelShare({ currentTarget: { dataset: { id: 93 } } }) // conflicting action, same order
  assert.equal(confirmCalls, 1)
  assert.equal(payCalls, 0)
  gate.resolve()
  await first
  assert.equal(confirmCalls, 1)
  assert.equal(payCalls, 1, 'difference paid exactly once')
  assert.equal(p.data.shareBusyId, null)
  // Standalone pay (补差支付) same guard.
  let pay2 = 0
  const gate2 = deferred()
  const raw2 = share(94, { status: 'PRICE_CONFIRMING', amountInput: 80, amountApproved: 90, freight: 5, paidAmount: 80, priceConfirmedAt: '2026-12-01T09:00:00' })
  mocks({ orders: async () => ok({ items: [], hasMore: false }), shares: async () => ok([raw2]) })
  sharePayment.payShareOrder = async () => { pay2++; await gate2.promise; return { status: 'PAID' } }
  const q = page()
  await q.refresh()
  const payFirst = q.payShare({ currentTarget: { dataset: { id: 94 } } })
  await tick()
  q.onHide(); await q.onShow()
  await q.payShare({ currentTarget: { dataset: { id: 94 } } })
  assert.equal(pay2, 1, 'duplicate pay must not be submitted')
  gate2.resolve()
  await payFirst
  assert.equal(pay2, 1)
  assert.equal(q.data.shareBusyId, null)
})

test('R25 completion or failure while hidden releases the lock for the next visit', async () => {
  login('a1')
  let cancelCalls = 0, fail = false
  const gates = []
  mocks({ orders: async () => ok({ items: [], hasMore: false }), shares: async () => ok([share(95, { status: 'PENDING_PAYMENT' })]) })
  shareApi.cancelShareOrder = async () => {
    cancelCalls++
    const gate = deferred(); gates.push(gate); await gate.promise
    if (fail) throw new Error('offline')
    return ok(share(95, { status: 'CANCELLED' }))
  }
  const p = page()
  await p.refresh()
  const first = p.cancelShare({ currentTarget: { dataset: { id: 95 } } })
  await tick()
  p.onHide()
  gates[0].resolve() // completes while hidden
  await first
  assert.equal(p.data.shareBusyId, null)
  await p.onShow()
  const second = p.cancelShare({ currentTarget: { dataset: { id: 95 } } })
  await tick()
  assert.equal(cancelCalls, 2, 'a fresh tap after completion is a new action')
  fail = true
  p.onHide()
  gates[1].resolve() // fails while hidden
  await second
  assert.equal(p.data.shareBusyId, null, 'failure while hidden also releases')
  await p.onShow()
  assert.equal(p.data.shareBusyId, null)
  // User cancelling the modal releases immediately.
  modalImpl = o => o.success({ confirm: false })
  await p.cancelShare({ currentTarget: { dataset: { id: 95 } } })
  assert.equal(cancelCalls, 2, 'modal cancel submits nothing')
  assert.equal(p.data.shareBusyId, null)
  modalImpl = o => o.success({ confirm: true })
  const third = p.cancelShare({ currentTarget: { dataset: { id: 95 } } })
  await tick()
  assert.equal(cancelCalls, 3, 'tap after modal cancel works again')
  fail = false
  gates[2].resolve()
  await third
  assert.equal(p.data.shareBusyId, null)
})

test('R31 account switch: old write neither blocks nor releases the new session lock', async () => {
  login('a1')
  let cancelCalls = 0
  const gates = []
  mocks({ orders: async () => ok({ items: [], hasMore: false }), shares: async () => ok([share(96, { status: 'PENDING_PAYMENT' })]) })
  shareApi.cancelShareOrder = async () => {
    cancelCalls++
    const gate = deferred(); gates.push(gate); await gate.promise
    return ok(share(96, { status: 'CANCELLED' }))
  }
  const p = page()
  await p.refresh()
  const oldWrite = p.cancelShare({ currentTarget: { dataset: { id: 96 } } })
  await tick()
  assert.equal(cancelCalls, 1)
  login('b1') // switch account while A's cancel is in flight
  await p.refresh()
  assert.equal(p.data.shareBusyId, null, "previous account's lock does not disable new account")
  const newWrite = p.cancelShare({ currentTarget: { dataset: { id: 96 } } })
  await tick()
  assert.equal(cancelCalls, 2, 'new session may act on its own order')
  assert.equal(p.data.shareBusyId, 96)
  gates[0].resolve() // A settles late
  await oldWrite
  assert.equal(p.data.shareBusyId, 96, "old completion must not release the new lock")
  await p.cancelShare({ currentTarget: { dataset: { id: 96 } } })
  assert.equal(cancelCalls, 2, 'new session duplicate still blocked')
  gates[1].resolve()
  await newWrite
  assert.equal(p.data.shareBusyId, null)
  assert.equal(cancelCalls, 2)
})

// ---- V5 A v2 (Issue #99 same-round formal authority) ----
test('R24 v2 first concurrent SHIPPED vs converted WAIT_SHIP never downgrades, either arrival order', async () => {
  for (const shareFirst of [true, false]) {
    login('a1')
    const fo = deferred(), sh = deferred()
    let orderCalls = 0, shareCalls = 0, phase = 0
    mocks({
      orders: f => phase === 0 ? (orderCalls++, fo.promise)
        : ok({ items: f === 'SHIPPED' ? [formal(1, 'SHIPPED')] : [], hasMore: false }),
      shares: () => { shareCalls++; return sh.promise },
    })
    const p = page()
    const pending = p.refresh()
    if (shareFirst) {
      sh.resolve(ok([converted(1, 'WAIT_SHIP')]))
      await tick()
      fo.resolve(ok({ items: [formal(1, 'SHIPPED')], hasMore: false }))
    } else {
      fo.resolve(ok({ items: [formal(1, 'SHIPPED')], hasMore: false }))
      await tick()
      sh.resolve(ok([converted(1, 'WAIT_SHIP')]))
    }
    await pending
    assert.deepEqual(keys(p), ['SHARE:1'], 'same order shown once')
    assert.deepEqual(labels(p), ['已发货'], 'same-round formal SHIPPED wins over converted WAIT_SHIP')
    assert.equal(p.data.displayItems[0].category, 'SHIPPED')
    assert.equal(p.data.shareOrders[0].formalCategory, 'SHIPPED', 'retained share card reconciled, not left as wait-ship')
    assert.deepEqual([orderCalls, shareCalls], [1, 1], 'no bounded verification re-read is needed or made')
    // Classification follows the formal state across tab switches.
    phase = 1
    await p.selectFilter({ currentTarget: { dataset: { filter: 'WAIT_SHIP' } } })
    assert.deepEqual(p.data.displayItems, [], 'shipped order leaves WAIT_SHIP')
    await p.selectFilter({ currentTarget: { dataset: { filter: 'SHIPPED' } } })
    assert.deepEqual(keys(p), ['SHARE:1'])
    assert.deepEqual(labels(p), ['已发货'])
  }
})

test('R24 v2 same-round formal CLOSED / refunded wins over converted WAIT_SHIP', async () => {
  const cases = [
    [formal(2, 'CLOSED'), converted(2, 'WAIT_SHIP'), '已关闭', 'CLOSED'],
    [formal(3, 'AFTERSALE', { orderStatus: 'REFUNDED' }), converted(3, 'WAIT_SHIP'), '已全额退款', 'AFTERSALE'],
  ]
  for (const [row, card, label, category] of cases) {
    login('a1')
    mocks({
      orders: async f => ok({ items: f === 'ALL' || f === category ? [row] : [], hasMore: false }),
      shares: async () => ok([card]),
    })
    const p = page()
    await p.refresh()
    assert.equal(p.data.displayItems.length, 1, 'same order once')
    assert.deepEqual(labels(p), [label])
    assert.equal(p.data.displayItems[0].category, category)
    await p.selectFilter({ currentTarget: { dataset: { filter: 'WAIT_SHIP' } } })
    assert.deepEqual(p.data.displayItems, [], label + ' order leaves WAIT_SHIP')
    if (category === 'AFTERSALE') {
      await p.selectFilter({ currentTarget: { dataset: { filter: 'AFTERSALE' } } })
      assert.deepEqual(labels(p), ['已全额退款'], 'refund retained under refund tab')
      assert.equal(p.data.displayItems.length, 1)
    }
  }
})

test('R24 v2 later single-stream re-read wins: share refund after ship, formal close after wait', async () => {
  login('a1')
  let shareCall = 0
  mocks({
    orders: async f => ok({ items: f === 'WAIT_SHIP' ? [] : [formal(4, 'SHIPPED')], hasMore: false }),
    shares: async () => { shareCall++; return ok([converted(4, shareCall === 1 ? 'WAIT_SHIP' : 'AFTERSALE')]) },
  })
  const p = page()
  await p.refresh()
  assert.deepEqual(labels(p), ['已发货'], 'same round: formal wins first')
  await p.retryShare() // subsequent re-read: a newer round than the formal row
  assert.deepEqual(keys(p), ['SHARE:4'])
  assert.deepEqual(labels(p), ['已全额退款'], 'later share re-read showing refund wins')
  assert.equal(p.data.displayItems[0].category, 'AFTERSALE')
  await p.selectFilter({ currentTarget: { dataset: { filter: 'WAIT_SHIP' } } })
  assert.deepEqual(p.data.displayItems, [])

  login('a1')
  let orderCall = 0
  mocks({
    orders: async f => {
      if (f === 'WAIT_SHIP') return ok({ items: [], hasMore: false })
      orderCall++; return ok({ items: [formal(5, orderCall === 1 ? 'WAIT_SHIP' : 'CLOSED')], hasMore: false })
    },
    shares: async () => ok([converted(5, 'WAIT_SHIP')]),
  })
  const q = page()
  await q.refresh()
  assert.deepEqual(labels(q), ['已付款，待发货'])
  await q.retryFormal() // subsequent formal re-read
  assert.deepEqual(keys(q), ['SHARE:5'])
  assert.deepEqual(labels(q), ['已关闭'], 'later formal re-read wins over retained share card')
  await q.selectFilter({ currentTarget: { dataset: { filter: 'WAIT_SHIP' } } })
  assert.deepEqual(q.data.displayItems, [], 'closed order leaves WAIT_SHIP and does not revive')
})

test('R24 v2 share retry overlapping in-flight formal joins its round and cannot downgrade', async () => {
  login('a1')
  const fo = deferred()
  let shareCall = 0
  mocks({
    orders: () => fo.promise,
    shares: async () => { shareCall++; if (shareCall === 1) throw new Error('offline'); return ok([converted(6, 'WAIT_SHIP')]) },
  })
  const p = page()
  const pending = p.refresh()
  await tick(); await tick()
  assert.equal(p.data.shareLoading, false, 'share side settled failed, formal still in flight')
  await p.retryShare() // overlaps the in-flight formal snapshot
  assert.deepEqual(labels(p), ['已付款，待发货'], 'only the share card is available so far')
  fo.resolve(ok({ items: [formal(6, 'SHIPPED')], hasMore: false }))
  await pending
  assert.deepEqual(keys(p), ['SHARE:6'])
  assert.deepEqual(labels(p), ['已发货'], 'overlapping retry is same-round, formal wins')
})

test('R24 v2 superseded refresh responses stay inert after a newer refresh', async () => {
  login('a1')
  const fo = deferred(), sh = deferred()
  let phase = 0
  mocks({
    orders: () => phase === 0 ? fo.promise : ok({ items: [formal(7, 'SHIPPED')], hasMore: false }),
    shares: () => phase === 0 ? sh.promise : ok([converted(7, 'WAIT_SHIP')]),
  })
  const p = page()
  const first = p.refresh()
  phase = 1
  await p.refresh()
  assert.deepEqual(labels(p), ['已发货'])
  fo.resolve(ok({ items: [formal(7, 'WAIT_SHIP')], hasMore: false }))
  sh.resolve(ok([converted(7, 'WAIT_SHIP')]))
  await first
  assert.deepEqual(keys(p), ['SHARE:7'], 'old responses add no duplicate')
  assert.deepEqual(labels(p), ['已发货'], 'old WAIT_SHIP responses do not roll back SHIPPED')
})

test('R24 v2 buildDisplay round rules: same round formal, later round either stream, dedup retained', () => {
  const row = (category, streamRound, extra = {}) => ({
    ...formal(8, category, extra), streamRound,
    statusLabel: category, dateText: '2026-12-01 10:00:01', createdAtFull: '2026-12-01 10:00:01',
  })
  const card = (formalCategory, streamRound) => ({
    id: 8, status: 'PAID', salesOrderNo: 'ORDER-8', formalCategory, streamRound,
    formalOrderStatus: formalCategory === 'AFTERSALE' ? 'REFUNDED' : 'PAID',
    statusLabel: '已付款，待发货', createdAtFull: '2026-12-01 10:00:59',
  })
  // Same round, duplicate share rows: formal SHIPPED once.
  let display = orderList.buildDisplay([row('SHIPPED', 2)], [card('WAIT_SHIP', 2), card('WAIT_SHIP', 2)], 'ALL')
  assert.equal(display.length, 1)
  assert.equal(display[0].category, 'SHIPPED')
  assert.deepEqual(orderList.buildDisplay([row('SHIPPED', 2)], [card('WAIT_SHIP', 2)], 'WAIT_SHIP'), [])
  // Later share round: refund wins over older formal SHIPPED.
  display = orderList.buildDisplay([row('SHIPPED', 2)], [card('AFTERSALE', 3)], 'ALL')
  assert.equal(display.length, 1)
  assert.equal(display[0].statusLabel, '已全额退款')
  // Later formal round: CLOSED wins over older share WAIT_SHIP.
  display = orderList.buildDisplay([row('CLOSED', 4)], [card('WAIT_SHIP', 3)], 'ALL')
  assert.equal(display.length, 1)
  assert.equal(display[0].category, 'CLOSED')
  assert.equal(display[0].statusLabel, '已关闭')
})

test('R24 v2 concurrent paging round: formal page SHIPPED wins over share page WAIT_SHIP duplicate', async () => {
  login('a1')
  mocks({
    orders: async (f, cursor) => !cursor
      ? ok({ items: [formal(60, 'WAIT_SHIP')], hasMore: true, nextCursor: '60' })
      : ok({ items: [formal(60, 'SHIPPED')], hasMore: false }),
    shares: async beforeId => !beforeId
      ? ok([converted(60, 'WAIT_SHIP'), ...Array.from({ length: 20 }, (_, i) => share(59 - i))])
      : ok([converted(60, 'WAIT_SHIP')]),
  })
  const p = page()
  await p.refresh()
  assert.equal(p.data.displayItems.find(x => x.salesOrderNo === 'ORDER-60').category, 'WAIT_SHIP')
  await p.loadMore() // both streams page in one round, both repeat order 60
  const shown = p.data.displayItems.filter(x => x.salesOrderNo === 'ORDER-60' || x.orderNo === 'ORDER-60')
  assert.equal(shown.length, 1, 'paged duplicate shown once')
  assert.equal(shown[0].category, 'SHIPPED', 'same paging round: formal wins')
  assert.equal(shown[0].statusLabel, '已发货')
  assert.equal(p.data.shareOrders.find(x => x.id === 60).formalCategory, 'SHIPPED', 'retained card reconciled')
  assert.equal(new Set(keys(p)).size, keys(p).length, 'no duplicate keys after paging')
})

test('R25 v2 reject-price in flight survives hide/show without duplicate cancel', async () => {
  login('a1')
  let cancelCalls = 0
  const gate = deferred()
  const raw = share(97, { status: 'PRICE_CONFIRMING', amountInput: 80, amountApproved: 90, freight: 5, paidAmount: 80 })
  mocks({ orders: async () => ok({ items: [], hasMore: false }), shares: async () => ok([raw]) })
  shareApi.cancelShareOrder = async () => { cancelCalls++; await gate.promise; return ok({ ...raw, status: 'CANCELLED' }) }
  const p = page()
  await p.refresh()
  const first = p.confirmPrice({ currentTarget: { dataset: { id: 97, accept: 'false' } } })
  await tick()
  assert.equal(cancelCalls, 1)
  p.onHide(); await p.onShow()
  assert.equal(p.data.shareBusyId, 97, 'busy marker restored after hide/show')
  await p.confirmPrice({ currentTarget: { dataset: { id: 97, accept: 'false' } } })
  await p.cancelShare({ currentTarget: { dataset: { id: 97 } } })
  assert.equal(cancelCalls, 1, 'duplicate reject/cancel must not be submitted')
  gate.resolve()
  await first
  assert.equal(cancelCalls, 1)
  assert.equal(p.data.shareBusyId, null, 'lock released on completion')
})
