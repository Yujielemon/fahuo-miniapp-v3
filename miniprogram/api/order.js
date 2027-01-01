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

// Aftersale reads may renew the session and retry once; aftersale writes
// (submit / partial / exchange / cancel case / return registration) and
// order cancellation (which can trigger a refund) are never replayed
// after a 401. recoverSessionOn401 only recovers the same-account session
// so the page can re-read the original state and let the user explicitly
// decide whether to act again.
function aftersale(orderNo, method = 'GET', data, suffix = '') {
  const write = method !== 'GET'
  return request({ url: '/consumer/orders/' + encodeURIComponent(orderNo) + '/aftersale' + suffix, method, data,
    ...(write ? { skipAuthRefresh: true, recoverSessionOn401: true } : {}) })
}

function getAftersaleEligibility(orderNo) {
  return request({ url: '/consumer/orders/' + encodeURIComponent(orderNo) + '/aftersale/eligibility', method: 'GET' })
}

function cancelOrder(orderNo){return request({url:'/consumer/orders/'+encodeURIComponent(orderNo)+'/cancel',method:'POST',data:{},skipAuthRefresh:true,recoverSessionOn401:true})}
// Logistics refresh writes are never replayed after a 401 (the server may
// already have claimed the 60s query slot); recoverSessionOn401 only
// renews/clears the same-account session so the page can re-read state and
// let the user decide whether to query again.
function refreshShipment(orderNo) {
  return request({url:'/consumer/orders/'+encodeURIComponent(orderNo)+'/shipment/refresh',method:'POST',data:{},skipAuthRefresh:true,recoverSessionOn401:true})
}
function refreshPackageShipment(orderNo,packageId) {
  return request({url:'/consumer/orders/'+encodeURIComponent(orderNo)+'/packages/'+encodeURIComponent(packageId)+'/shipment/refresh',method:'POST',data:{},skipAuthRefresh:true,recoverSessionOn401:true})
}
function getAftersaleEvents(orderNo,caseId) {
  return request({url:'/consumer/orders/'+encodeURIComponent(orderNo)+'/aftersale/'+encodeURIComponent(caseId)+'/events',method:'GET'})
}
function findOrderByRequest(key) {
  // Recovery is a read-only GET by the original submission key: a 401 may
  // renew the same session and retry this GET once. It never creates an
  // order, so it must not skip auth refresh like the create POST does.
  return request({url:'/consumer/orders/by-request/'+encodeURIComponent(key),method:'GET'})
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
  aftersale,getAftersaleEligibility,
  getOrderConfirmation,
  createOrder,
  getOrder,
  startWechatPayment,
  getPaymentStatus
}
