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

function cancelOrder(orderNo){return request({url:'/consumer/orders/'+encodeURIComponent(orderNo)+'/cancel',method:'POST',data:{}})}
function refreshShipment(orderNo) {
  return request({url:'/consumer/orders/'+encodeURIComponent(orderNo)+'/shipment/refresh',method:'POST',data:{},skipAuthRefresh:true})
}
function refreshPackageShipment(orderNo,packageId) {
  return request({url:'/consumer/orders/'+encodeURIComponent(orderNo)+'/packages/'+encodeURIComponent(packageId)+'/shipment/refresh',method:'POST',data:{},skipAuthRefresh:true})
}
function getAftersaleEvents(orderNo,caseId) {
  return request({url:'/consumer/orders/'+encodeURIComponent(orderNo)+'/aftersale/'+encodeURIComponent(caseId)+'/events',method:'GET'})
}
function findOrderByRequest(key) {
  return request({url:'/consumer/orders/by-request/'+encodeURIComponent(key),method:'GET',skipAuthRefresh:true})
}
function listOrders(filter='ALL',beforeId=null){
  const data={filter,size:15}
  if(beforeId)data.beforeId=beforeId
  return request({url:'/consumer/orders',method:'GET',data})
}
function getOrderSummary(){return request({url:'/consumer/orders/summary',method:'GET'})}
module.exports = {
  listOrders,getOrderSummary,refreshShipment,refreshPackageShipment,getAftersaleEvents,cancelOrder,
  findOrderByRequest,
  aftersale,
  getOrderConfirmation,
  createOrder,
  getOrder,
  startWechatPayment,
  getPaymentStatus
}
