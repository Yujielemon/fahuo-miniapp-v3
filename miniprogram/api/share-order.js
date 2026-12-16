const { request } = require('../utils/request')

// 接口前缀与现有封装一致：env.apiBaseUrl 已含 /api/v1，此处只写 /consumer/...
function getShareLink(code) {
  return request({ url: '/consumer/share-links/' + encodeURIComponent(code), method: 'GET' })
}
function createShareOrder(data) {
  return request({ url: '/consumer/share-orders', method: 'POST', skipAuthRefresh: true, data })
}
function listMyShareOrders() {
  return request({ url: '/consumer/share-orders/mine', method: 'GET' })
}
// 后端 confirm-price 无请求体（确认改价）；拒绝改价走 cancel
function confirmSharePrice(id) {
  return request({ url: '/consumer/share-orders/' + encodeURIComponent(id) + '/confirm-price', method: 'POST', skipAuthRefresh: true, data: {} })
}
function cancelShareOrder(id) {
  return request({ url: '/consumer/share-orders/' + encodeURIComponent(id) + '/cancel', method: 'POST', skipAuthRefresh: true, data: {} })
}
module.exports = { getShareLink, createShareOrder, listMyShareOrders, confirmSharePrice, cancelShareOrder }
