const { request, uploadFile } = require('../utils/request')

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

function logoutWechatSession(refreshToken, accessToken) {
  return request({
    url: '/auth/wechat/logout',
    method: 'POST',
    data: { refreshToken },
    ...(accessToken ? {skipAuthHeader:true,header:{Authorization:'Bearer '+accessToken}} : {}),
    skipAuthRefresh: true
  })
}

function getConsumerProfile() {
  return request({
    url: '/consumer/me',
    method: 'GET'
  })
}

function updateConsumerProfile(displayName) {
  return request({
    url: '/consumer/me',
    method: 'PUT',
    data: { displayName }
  })
}

function bindConsumerWechatPhone(code) {\n  return request({\n    url: '/consumer/me/phone',\n    method: 'POST',\n    data: { code }\n  })\n}\n\nfunction uploadConsumerAvatar(filePath) {
  return uploadFile({
    url: '/consumer/me/avatar',
    filePath,
    name: 'file'
  })
}

module.exports = {
  loginWithWechatCode,
  refreshWechatSession,
  logoutWechatSession,
  getConsumerProfile,
  updateConsumerProfile,
  uploadConsumerAvatar
}
