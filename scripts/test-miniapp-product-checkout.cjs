const test = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const root = __dirname + '/../miniprogram/'
let page, epoch = 1, writes = 0
const pending = [], urls = []
global.wx = {navigateTo: ({url}) => urls.push(url), showModal() {}}
global.Page = config => { page = config }
const ok = data => ({code:'SUCCESS', data})
const sku = {id:2, productId:1, stockLevel:'IN_STOCK', quantityAvailable:true}
Object.assign(require(root+'utils/request'), {getAccessToken:()=> 'token', getSessionEpoch:()=>epoch})
require(root+'api/product').getSku = async () => ok(sku)
require(root+'api/pricing').quotePrices = ([item]) => new Promise(resolve => {
  pending.push(amount => resolve(ok({items:[{...item,productId:1,priceAvailable:true,unitPrice:1.15,lineAmount:amount}]})))
})
require(root+'api/cart').prepareBuyNow = async () => {
  writes++
  return ok({items:[{skuId:2, quantity:1, selected:true}]})
}
function load(name) {
  require(root+'pages/'+name+'/index')
  return {...page, data:{...page.data, product:{id:1}, selectedSku:sku, skus:[sku]},
    setData(fields) { Object.assign(this.data, fields) }}
}
const product = load('product')
const order = load('order-detail')
async function ready() {
  const request = product.loadPriceQuote(2,1)
  pending.shift()(1.15)
  await request
  assert.equal(product.data.canBuy,true)
}
test('buy now indicates checkout only and blocks duplicate taps', async () => {
  await ready()
  const buying = product.submit(true)
  await product.submit(true)
  await buying
  assert.equal(writes,1)
  assert.equal(product.data.buySubmitting,false)
  const next = product.submit(true)
  assert.equal(product.data.buySubmitting,true)
  await next
})
test('rapid quantity changes keep an estimate, never authorize it, and ignore old responses', async () => {
  await ready()
  const plus = () => product.changeQuantity({currentTarget:{dataset:{delta:1}}})
  const first = plus(), second = plus()
  assert.equal(product.data.canBuy,false)
  assert.equal(product.data.priceQuote,null)
  assert.equal(product.data.pricePreview?.amount,'3.45')
  pending.pop()(3.25)
  await second
  pending.shift()(2.30)
  await first
  assert.equal(product.data.priceQuote.lineAmountText,'3.25')
  assert.equal(product.data.pricePreview,null)
  const third = plus()
  epoch++
  pending.shift()(4.60)
  await third
  assert.equal(product.data.pricePreview,null)
  assert.equal(product.data.canBuy,false)
})
test('order item opens the purchased product and variant', () => {
  order.openProduct({currentTarget:{dataset:{productId:8,skuId:9}}})
  assert.equal(urls.at(-1),'/pages/product/index?id=8&skuId=9')
})
test('checkout keeps warnings and omits internal identifiers and pricing source', () => {
  const template = fs.readFileSync(root+'pages/checkout/index.wxml','utf8')
  assert.doesNotMatch(template,/item\.(styleCode|skuCode|sourceLabel)/)
  assert.match(template,/!item.stockAvailable/)
  assert.match(template,/item.lineLabel/)
})
test('subtotal remains mounted and address actions share the same button sizing', () => {
  const read = path => fs.readFileSync(root+'pages/'+path,'utf8')
  assert.match(read('product/index.wxml'), /<view class="subtotal">/)
  assert.match(read('order-detail/index.wxml'), /data-product-id="{{item.productId}}".*bindtap="openProduct"/)
  assert.equal(read('address/index.wxml').match(/class="address-btn /g).length,4)
  assert.match(read('address/index.wxss'), /\.address-actions \.address-btn\s*\{[^}]*min-height:\s*88rpx/)
  assert.match(read('checkout/index.wxss'), /\.address-option,\.address-manage\{width:100%/)
})
