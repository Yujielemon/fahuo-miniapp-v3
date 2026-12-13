const { request } = require('../utils/request')

function getCart() {
  return request({
    url: '/consumer/cart',
    method: 'GET'
  })
}

function addCartItem(skuId, quantity, livestreamActivityId, requestKey) {
  const data = { skuId: Number(skuId), quantity: Number(quantity) }
  if (livestreamActivityId) data.livestreamActivityId = Number(livestreamActivityId)
  if (requestKey) data.requestKey = requestKey
  return request({
    url: '/consumer/cart/items',
    method: 'POST',
    skipAuthRefresh: !!requestKey,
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

function replaceCartSku(item, skuId, removeActivity) {
  return request({url:'/consumer/cart/items/'+encodeURIComponent(item.itemId)+'/sku',method:'PUT',
    data:{expectedSkuId:item.skuId,expectedQuantity:item.quantity,expectedActivityId:item.livestreamActivityId??null,skuId:Number(skuId),removeActivity:!!removeActivity}})
}
function removeCartItems(ids) {
  return request({url:'/consumer/cart/items/batch-remove',method:'POST',data:{itemIds:ids}})
}
module.exports = {
  replaceCartSku, removeCartItems,
  prepareBuyNow,
  getCart,
  addCartItem,
  updateCartItemQuantity,
  updateCartItemSelection,
  updateCartSelection,
  removeCartItem,
  clearCart
}
