const { request } = require('../utils/request')

function getOrderConfirmation(addressId) {
  const query = addressId ? '?addressId=' + encodeURIComponent(addressId) : ''
  return request({
    url: '/consumer/orders/confirmation' + query,
    method: 'GET'
  })
}

function createOrder(data) {
  return request({
    url: '/consumer/orders',
    method: 'POST',
    skipAuthRefresh: true,
    data
  })
}

function getOrder(orderNo) {
  return request({
    url: '/consumer/orders/' + encodeURIComponent(orderNo),
    method: 'GET'
  })
}

function startWechatPayment(orderNo) {
  return request({
    url: '/consumer/orders/' + encodeURIComponent(orderNo) + '/payments/wechat',
    method: 'POST', skipAuthRefresh: true
  })
}

function getPaymentStatus(orderNo) {
  return request({
    url: '/consumer/orders/' + encodeURIComponent(orderNo) + '/payment-status',
    method: 'GET'
  })
}

function aftersale(orderNo, method = 'GET', data, suffix = '') {
  return request({ url: '/consumer/orders/' + encodeURIComponent(orderNo) + '/aftersale' + suffix, method, data })
}

function findOrderByRequest(key) {
  return request({url:'/consumer/orders/by-request/'+encodeURIComponent(key),method:'GET',skipAuthRefresh:true})
}
module.exports = {
  findOrderByRequest,
  aftersale,
  getOrderConfirmation,
  createOrder,
  getOrder,
  startWechatPayment,
  getPaymentStatus
}
