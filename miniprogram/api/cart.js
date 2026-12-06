const { request } = require('../utils/request')

function getCart() {
  return request({
    url: '/consumer/cart',
    method: 'GET'
  })
}

function addCartItem(skuId, quantity, livestreamActivityId) {
  const data = { skuId: Number(skuId), quantity: Number(quantity) }
  if (livestreamActivityId) data.livestreamActivityId = Number(livestreamActivityId)
  return request({
    url: '/consumer/cart/items',
    method: 'POST',
    data
  })
}

function updateCartItemQuantity(itemId, quantity) {
  return request({
    url: '/consumer/cart/items/' + encodeURIComponent(itemId) + '/quantity',
    method: 'PUT',
    data: { quantity: Number(quantity) }
  })
}

function updateCartItemSelection(itemId, selected) {
  return request({
    url: '/consumer/cart/items/' + encodeURIComponent(itemId) + '/selection',
    method: 'PUT',
    data: { selected: Boolean(selected) }
  })
}

function updateCartSelection(selected) {
  return request({
    url: '/consumer/cart/selection',
    method: 'PUT',
    data: { selected: Boolean(selected) }
  })
}

function removeCartItem(itemId) {
  return request({
    url: '/consumer/cart/items/' + encodeURIComponent(itemId),
    method: 'DELETE'
  })
}

function clearCart() {
  return request({
    url: '/consumer/cart/items',
    method: 'DELETE'
  })
}

function prepareBuyNow(skuId, quantity, livestreamActivityId) {
  const data = { skuId: Number(skuId), quantity: Number(quantity) }
  if (livestreamActivityId) data.livestreamActivityId = Number(livestreamActivityId)
  return request({url:'/consumer/cart/buy-now',method:'POST',data})
}

module.exports = {
  prepareBuyNow,
  getCart,
  addCartItem,
  updateCartItemQuantity,
  updateCartItemSelection,
  updateCartSelection,
  removeCartItem,
  clearCart
}
