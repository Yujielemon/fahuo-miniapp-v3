const { request } = require('../utils/request')

// 接口前缀与现有封装一致：env.apiBaseUrl 已含 /api/v1，此处只写 /consumer/...
// 写操作 skipAuthRefresh 永不自动重放；recoverSessionOn401 只恢复/清理会话，
// 401 后由页面提示核对订单状态、用户决定是否再次操作。
function getShareLink(code) {
  return request({ url: '/consumer/share-links/' + encodeURIComponent(code), method: 'GET' })
}
function createShareOrder(data) {
  return request({ url: '/consumer/share-orders', method: 'POST', skipAuthRefresh: true, recoverSessionOn401: true, data })
}
// Optional cursor pagination (F11): no arguments keeps the legacy
// "latest 50" response; beforeId/size page through the whole history.
function listMyShareOrders(beforeId, size) {
  const data = {}
  if (beforeId != null) data.beforeId = beforeId
  if (size != null) data.size = size
  return request({ url: '/consumer/share-orders/mine', method: 'GET', data })
}
// 按 id 查自己的一单（mine 只回最近 50 单，详情页不能在列表里找）
function getShareOrder(id) {
  return request({ url: '/consumer/share-orders/' + encodeURIComponent(id), method: 'GET' })
}
// 后端 confirm-price 无请求体（确认改价）；拒绝改价走 cancel
function confirmSharePrice(id) {
  return request({ url: '/consumer/share-orders/' + encodeURIComponent(id) + '/confirm-price', method: 'POST', skipAuthRefresh: true, recoverSessionOn401: true, data: {} })
}
function cancelShareOrder(id) {
  return request({ url: '/consumer/share-orders/' + encodeURIComponent(id) + '/cancel', method: 'POST', skipAuthRefresh: true, recoverSessionOn401: true, data: {} })
}
// 先付款后审核：预付自填金额 / 改价补差；结果以 payment-status 服务器状态为准
function startSharePayment(id) {
  return request({ url: '/consumer/share-orders/' + encodeURIComponent(id) + '/payments/wechat', method: 'POST', skipAuthRefresh: true, recoverSessionOn401: true, data: {} })
}
function getSharePaymentStatus(id) {
  return request({ url: '/consumer/share-orders/' + encodeURIComponent(id) + '/payment-status', method: 'GET' })
}
// 仅测试环境开启模拟支付时存在，正式环境 404
function mockSharePaySuccess(id) {
  return request({ url: '/consumer/share-orders/' + encodeURIComponent(id) + '/payments/mock-success', method: 'POST', skipAuthRefresh: true, recoverSessionOn401: true, data: {} })
}
module.exports = { getShareLink, createShareOrder, listMyShareOrders, getShareOrder, confirmSharePrice, cancelShareOrder, startSharePayment, getSharePaymentStatus, mockSharePaySuccess }
