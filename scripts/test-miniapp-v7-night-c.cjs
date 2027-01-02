'use strict'
// V7 night C batch (043/044) regressions: pull-down refresh wiring for
// share-detail/search, dead-code removal stays removed, bottom-nav no
// longer depends on Unicode icon glyphs, dark mode stays explicitly
// off until a full dark acceptance exists.
const test = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const root = path.resolve(__dirname, '../miniprogram')
let stops = 0
global.wx = {
  getStorageSync: () => undefined,
  setStorageSync: () => {},
  removeStorageSync: () => {},
  stopPullDownRefresh: () => { stops++ },
  showToast: () => {},
  navigateTo: () => {},
  reLaunch: () => {}
}
function page(file) {
  let config
  global.Page = x => { config = x }
  delete require.cache[require.resolve(root + file)]
  require(root + file)
  const p = { ...config, data: structuredClone(config.data) }
  p.setData = function (v) { Object.assign(this.data, v) }
  return p
}

test('share-detail pull-down refresh reloads and stops the spinner', async () => {
  const p = page('/pages/share-detail/index.js')
  let calls = 0
  p.refresh = async () => { calls++ }
  stops = 0
  p.onPullDownRefresh()
  await new Promise(r => setImmediate(r))
  assert.equal(calls, 1)
  assert.equal(stops, 1)
  const json = JSON.parse(fs.readFileSync(root + '/pages/share-detail/index.json', 'utf8'))
  assert.equal(json.enablePullDownRefresh, true)
})

test('search pull-down refresh re-searches only with a keyword', async () => {
  const p = page('/pages/search/index.js')
  let calls = 0
  p.onSearch = async () => { calls++ }
  stops = 0
  p.setData({ keyword: '' })
  p.onPullDownRefresh()
  await new Promise(r => setImmediate(r))
  assert.equal(calls, 0)
  assert.equal(stops, 1)
  p.setData({ keyword: 'A001' })
  p.onPullDownRefresh()
  await new Promise(r => setImmediate(r))
  assert.equal(calls, 1)
  assert.equal(stops, 2)
  const json = JSON.parse(fs.readFileSync(root + '/pages/search/index.json', 'utf8'))
  assert.equal(json.enablePullDownRefresh, true)
})

test('product and share-order keep pull-down refresh off (reload drops state)', () => {
  // Product reload resets the selected SKU; share-order reload clears
  // the typed amount/form. Both stay disabled on purpose (V7-044).
  for (const name of ['product', 'share-order']) {
    const json = JSON.parse(fs.readFileSync(root + `/pages/${name}/index.json`, 'utf8'))
    assert.notEqual(json.enablePullDownRefresh, true, name)
  }
})

test('dead exports and wrappers stay removed, internal helpers still work', () => {
  assert.equal(require(root + '/api/auth').refreshWechatSession, undefined)
  assert.equal(require(root + '/api/cart').removeCartItem, undefined)
  assert.equal(require(root + '/utils/money').moneyLabel, undefined)
  const motion = require(root + '/utils/motion')
  assert.equal(motion.shouldReveal, undefined)
  assert.equal(motion.motionLevel, undefined)
  assert.equal(motion.easeOutCubic, undefined)
  assert.equal(typeof motion.currentMotionLevel, 'function')
  const aftersale = require(root + '/utils/aftersale')
  assert.equal(aftersale.CASE_LABELS, undefined)
  assert.equal(aftersale.REFUND_LABELS, undefined)
  assert.equal(typeof aftersale.decorateCase, 'function')
  const orderList = require(root + '/utils/order-list')
  assert.equal(orderList.sortKey, undefined)
  assert.equal(orderList.shareCategory, undefined)
  assert.equal(orderList.shareStatusLabel, undefined)
  assert.equal(typeof orderList.buildDisplay, 'function')
  assert.equal(require(root + '/utils/share-payment').validShareLaunch, undefined)
  assert.equal(require(root + '/utils/shipment').TIMEZONE_LABEL, undefined)
})

test('bottom-nav items carry no Unicode icon glyph', () => {
  let config
  global.Component = x => { config = x }
  delete require.cache[require.resolve(root + '/components/bottom-nav/index.js')]
  require(root + '/components/bottom-nav/index.js')
  assert.equal(config.data.items.length, 4)
  for (const item of config.data.items) {
    assert.equal(item.icon, undefined)
    assert.ok(item.label && item.path)
  }
  const wxml = fs.readFileSync(root + '/components/bottom-nav/index.wxml', 'utf8')
  assert.ok(wxml.includes('icon-{{item.key}}'))
})

test('dark mode stays explicitly off until full dark acceptance', () => {
  const app = JSON.parse(fs.readFileSync(root + '/app.json', 'utf8'))
  assert.equal(app.darkmode, false)
  assert.equal(app.window.navigationBarTextStyle, 'black')
})
