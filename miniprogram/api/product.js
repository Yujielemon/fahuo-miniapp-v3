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

module.exports = {
  searchProducts,
  getProduct,
  getSku
}
