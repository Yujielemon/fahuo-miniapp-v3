const { request } = require('../utils/request')

function getAddresses() {
  return request({ url: '/consumer/addresses', method: 'GET' })
}

function createAddress(data) {
  return request({ url: '/consumer/addresses', method: 'POST', data })
}

function updateAddress(addressId, data) {
  return request({
    url: '/consumer/addresses/' + encodeURIComponent(addressId),
    method: 'PUT',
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
    method: 'DELETE'
  })
}

module.exports = {
  getAddresses,
  createAddress,
  updateAddress,
  setDefaultAddress,
  deleteAddress
}
