const test = require('node:test')
const assert = require('node:assert/strict')
const path = require('node:path')
const root = path.resolve(__dirname, '../miniprogram')
global.wx = { getStorageSync: () => null, setStorageSync: () => {}, removeStorageSync: () => {} }

test('stock tier labels are the only consumer stock wording', () => {
  const { stockLevelOf, stockLabel, bestLevel } = require(root + '/utils/stock-level')
  assert.equal(stockLabel('IN_STOCK'), '有货')
  assert.equal(stockLabel('LOW_STOCK'), '库存紧张')
  assert.equal(stockLabel('SOLD_OUT'), '已售罄')
  // Missing/unrecognised tier is unknown, never sold out.
  assert.equal(stockLevelOf({}), 'UNKNOWN')
  assert.equal(stockLevelOf(null), 'UNKNOWN')
  assert.equal(stockLevelOf({ stockLevel: 'WHATEVER' }), 'UNKNOWN')
  assert.equal(stockLabel(stockLevelOf({})), '库存待确认')
  assert.equal(bestLevel([{ stockLevel: 'SOLD_OUT' }, { stockLevel: 'LOW_STOCK' }]), 'LOW_STOCK')
  assert.equal(bestLevel([{ stockLevel: 'LOW_STOCK' }, { stockLevel: 'IN_STOCK' }]), 'IN_STOCK')
  assert.equal(bestLevel([{ stockLevel: 'SOLD_OUT' }, { stockLevel: 'SOLD_OUT' }]), 'SOLD_OUT')
  assert.equal(bestLevel([{}]), 'UNKNOWN')
})

test('product selection tiers colour/size/candidates without exact quantity', () => {
  const s = require(root + '/utils/product-selection')
  const skus = [
    { id: 1, colorName: '红', sizeName: 'M', stockLevel: 'IN_STOCK' },
    { id: 2, colorName: '红', sizeName: 'L', stockLevel: 'LOW_STOCK' },
    { id: 3, colorName: '白', sizeName: 'M', stockLevel: 'SOLD_OUT' },
  ]
  const sel = s.selection(skus, '红', 'L', null)
  assert.equal(sel.selectedSku.id, 2)
  assert.equal(sel.selectedSku.stockLabel, '库存紧张')
  assert.equal(sel.colorOptions.find(x => x.value === '红').stockLevel, 'IN_STOCK')
  assert.equal(sel.colorOptions.find(x => x.value === '白').soldOut, true)
  assert.equal(sel.colorOptions.find(x => x.value === '白').stockLabel, '已售罄')
  assert.equal(s.initial(skus).selectedSku.id, 1)
})

test('cart decoration: sold out vs over-quantity vs unknown are distinct', () => {
  const { decorateCart } = require(root + '/utils/cart-safety')
  const row = { itemId: 1, skuId: 3, quantity: 2, selected: true, sellable: true, priceAvailable: true, stockLevel: 'LOW_STOCK', stockAvailable: true, unitPrice: 10, lineAmount: 20, priceSource: 'SKU_BASE' }
  const cart = { items: [row], itemCount: 1, selectedItemCount: 1, selectedStockAvailable: true, selectedPriceAvailable: true, selectedAmount: 20, pricingStatus: 'READY' }
  const okCart = decorateCart(cart, null)
  assert.equal(okCart.items[0].stockLabel, '库存紧张')
  assert.equal(okCart.items[0].invalid, '')
  assert.equal(okCart.canCheckout, true)
  // Over the sellable range but not sold out: prompt to reduce/split.
  const over = decorateCart({ ...cart, items: [{ ...row, stockAvailable: false }] }, null)
  assert.match(over.items[0].invalid, /减少数量或分开下单/)
  assert.equal(over.items[0].stockLabel, '库存紧张')
  assert.equal(over.canCheckout, false)
  const sold = decorateCart({ ...cart, items: [{ ...row, stockLevel: 'SOLD_OUT', stockAvailable: false }] }, null)
  assert.match(sold.items[0].invalid, /已售罄/)
  const unknown = decorateCart({ ...cart, items: [{ ...row, stockLevel: undefined }] }, null)
  assert.match(unknown.items[0].invalid, /重新加载/)
  assert.equal(unknown.items[0].stockLabel, '库存待确认')
})

test('share variants and checkout items carry tier labels', () => {
  const { linkView } = require(root + '/utils/share-order')
  const link = linkView({ status: 'ENABLED', variants: [
    { skuId: 1, colorName: '红', sizeName: 'M', available: true, stockLevel: 'LOW_STOCK' },
    { skuId: 2, colorName: '白', sizeName: 'M', available: false, stockLevel: 'SOLD_OUT' },
    { skuId: 3, colorName: '黑', sizeName: 'M', available: true, stockLevel: 'IN_STOCK' },
  ] })
  assert.deepEqual(link.variants.map(v => v.stockLabel), ['库存紧张', '已售罄', '有货'])
  assert.deepEqual(link.variants.map(v => v.available), [true, false, true])

  const { decorate } = require(root + '/utils/checkout-safety')
  const c = decorate({ items: [{ cartItemId: 1, stockLevel: 'LOW_STOCK', stockAvailable: false, unitPrice: 10, lineAmount: 20, quantity: 2 }],
    addresses: [], checkoutOwner: '1:2', selectedPriceAvailable: true, itemAmount: 20, shippingFeeConfigured: true, shippingFee: 0, payableAmount: 20 })
  assert.equal(c.items[0].stockLabel, '库存紧张')
  assert.equal(c.items[0].stockAvailable, false)
})
