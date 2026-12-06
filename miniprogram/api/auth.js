const { request } = require('../utils/request')

function loginWithWechatCode(code) {
  return request({
    url: '/auth/wechat/login',
    method: 'POST',
    data: { code },
    skipAuthHeader: true,
    skipAuthRefresh: true
  })
}

function refreshWechatSession(refreshToken) {
  return request({
    url: '/auth/wechat/refresh',
    method: 'POST',
    data: { refreshToken },
    skipAuthHeader: true,
    skipAuthRefresh: true
  })
}

function logoutWechatSession(refreshToken) {
  return request({
    url: '/auth/wechat/logout',
    method: 'POST',
    data: { refreshToken },
    skipAuthRefresh: true
  })
}

function getConsumerProfile() {
  return request({
    url: '/consumer/me',
    method: 'GET'
  })
}

module.exports = {
  loginWithWechatCode,
  refreshWechatSession,
  logoutWechatSession,
  getConsumerProfile
}
