const { request } = require('../utils/request')

function searchProducts(keyword) {
  return request({
    url: '/products/search',
    method: 'GET',
    data: { q: keyword }
  })
}

module.exports = { searchProducts }
