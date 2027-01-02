const { request } = require('../utils/request')

function searchProducts(keyword) {
  return request({
    url: '/products/search',
    method: 'GET',
    data: { q: keyword }
  })
}

function getProduct(productId) {
  return request({
    url: '/products/' + encodeURIComponent(productId),
    method: 'GET'
  })
}

function getSku(skuId, quantity) {
  // Tier + whether the picked quantity can be fulfilled (V7-028);
  // the exact sellable quantity is never returned.
  const data = {}
  if (quantity != null) data.quantity = quantity
  return request({
    url: '/skus/' + encodeURIComponent(skuId),
    method: 'GET',
    data
  })
}

function listProducts(cursor) {
  const data = { size: 12 }
  if (cursor) { data.afterSort = cursor.sort; data.afterId = cursor.id }
  return request({ url: '/products/catalog', method: 'GET', data })
}

module.exports = {
  listProducts,
  searchProducts,
  getProduct,
  getSku
}
