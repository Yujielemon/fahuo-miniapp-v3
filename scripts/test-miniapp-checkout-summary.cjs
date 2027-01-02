const test = require('node:test')
const assert = require('node:assert/strict')
const root = __dirname + '/../miniprogram/'
const { decorate } = require(root + 'utils/checkout-safety')
const xml = require('node:fs').readFileSync(root + 'pages/checkout/index.wxml', 'utf8')
function item(fields) {
  return decorate({checkoutOwner:'owner',addresses:[],items:[fields]}).items[0]
}
test('checkout shows only color and size when present', () => {
  const x = item({colorName:'黑色',sizeName:'XL',specificationSnapshot:{specification:{面料:'棉',产地:'杭州',容量:'5L'}}})
  assert.equal(x.checkoutSpec,'黑色 / XL')
  assert.doesNotMatch(xml,/item\.(extraSpecs|styleCode|skuCode|sourceLabel|stockLabel)/)
  assert.match(xml,/item.checkoutSpec/)
})
test('without color and size only identifying options are shown', () => {
  const x = item({specificationSnapshot:{specification:{材质:'塑料',产地:'杭州',容量:'500ml',包装:'两只装',成本价:3}}})
  assert.equal(x.checkoutSpec,'容量 500ml / 包装 两只装')
  assert.equal(item({specificationSnapshot:{specification:{材质:'棉'}}}).checkoutSpec,'')
  assert.equal(item({specificationSnapshot:{colorName:'红',sizeName:'L'}}).checkoutSpec,'红 / L')
})
test('checkout shows one address and keeps switching, prices and blocking warnings', () => {
  assert.doesNotMatch(xml,/confirmation.addresses|其他收货地址/)
  assert.match(xml,/confirmation.selectedAddress/)
  assert.match(xml,/bindtap="manageAddresses"/)
  for(const key of ['priceLabel','quantity','lineLabel','sellable','stockAvailable','priceAvailable'])
    assert.ok(xml.includes('item.'+key))
  assert.match(xml,/blockingMessages/)
})
