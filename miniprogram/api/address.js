const { request } = require('../utils/request')

function getAddresses() {
  return request({ url: '/consumer/addresses', method: 'GET' })
}

function createAddress(data) {
  return request({ url: '/consumer/addresses', method: 'POST', skipAuthRefresh: true, data })
}

function updateAddress(addressId, data) {
  return request({
    url: '/consumer/addresses/' + encodeURIComponent(addressId),
    method: 'PUT', skipAuthRefresh: true,
    data
  })
}

function setDefaultAddress(addressId) {
  return request({
    url: '/consumer/addresses/' + encodeURIComponent(addressId) + '/default',
    method: 'PUT'
  })
}

function deleteAddress(addressId) {
  return request({
    url: '/consumer/addresses/' + encodeURIComponent(addressId),
    method: 'DELETE', skipAuthRefresh: true
  })
}

module.exports = {
  getAddresses,
  createAddress,
  updateAddress,
  setDefaultAddress,
  deleteAddress
}
