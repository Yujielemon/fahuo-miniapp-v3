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

function getSku(skuId) {
  return request({
    url: '/skus/' + encodeURIComponent(skuId),
    method: 'GET'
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
