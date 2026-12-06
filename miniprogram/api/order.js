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
    method: 'POST'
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

module.exports = {
  aftersale,
  getOrderConfirmation,
  createOrder,
  getOrder,
  startWechatPayment,
  getPaymentStatus
}
