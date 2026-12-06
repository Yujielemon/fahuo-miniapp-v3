const env = require('../config/env')

const ACCESS_TOKEN_KEY = 'fahuo_consumer_access_token'
const REFRESH_TOKEN_KEY = 'fahuo_consumer_refresh_token'

let refreshPromise = null

function getAccessToken() {
  return wx.getStorageSync(ACCESS_TOKEN_KEY) || ''
}

function getRefreshToken() {
  return wx.getStorageSync(REFRESH_TOKEN_KEY) || ''
}

function storeAuthSession(session) {
  if (!session || !session.accessToken || !session.refreshToken) {
    throw new Error('服务器未返回完整登录凭证')
  }
  wx.setStorageSync(ACCESS_TOKEN_KEY, session.accessToken)
  wx.setStorageSync(REFRESH_TOKEN_KEY, session.refreshToken)
}

function clearAuthSession() {
  wx.removeStorageSync(ACCESS_TOKEN_KEY)
  wx.removeStorageSync(REFRESH_TOKEN_KEY)
}

function sendRequest(options) {
  const baseUrl = env.apiBaseUrl
  if (!baseUrl) {
    return Promise.reject(new Error('尚未配置 API 地址，请先设置 miniprogram/config/env.js'))
  }

  const header = {
    'Content-Type': 'application/json',
    ...(options.header || {})
  }
  if (!options.skipAuthHeader) {
    const accessToken = getAccessToken()
    if (accessToken) header.Authorization = 'Bearer ' + accessToken
  }

  return new Promise((resolve, reject) => {
    wx.request({
      url: baseUrl.replace(/\/$/, '') + options.url,
      method: options.method || 'GET',
      data: options.data || {},
      header,
      timeout: options.timeout || 15000,
      success(response) {
        const body = response.data || {}
        if (response.statusCode >= 200 && response.statusCode < 300) {
          resolve(body)
          return
        }
        const error = new Error(body.message || '请求失败，请稍后重试')
        error.statusCode = response.statusCode
        error.code = body.code || ''
        reject(error)
      },
      fail(error) {
        reject(new Error(error.errMsg || '网络连接失败'))
      }
    })
  })
}

function refreshSession() {
  if (refreshPromise) return refreshPromise

  const refreshToken = getRefreshToken()
  if (!refreshToken) {
    return Promise.reject(new Error('登录状态已失效，请重新登录'))
  }

  refreshPromise = sendRequest({
    url: '/auth/wechat/refresh',
    method: 'POST',
    data: { refreshToken },
    skipAuthHeader: true
  }).then((response) => {
    if (response.code !== 'SUCCESS' || !response.data) {
      throw new Error(response.message || '登录状态已失效，请重新登录')
    }
    storeAuthSession(response.data)
    return response
  }).finally(() => {
    refreshPromise = null
  })

  return refreshPromise
}

function request(options) {
  const settings = options || {}
  return sendRequest(settings).catch((error) => {
    const isWechatAuthEndpoint = String(settings.url || '').startsWith('/auth/wechat/')
    if (error.statusCode !== 401 || settings.skipAuthRefresh || isWechatAuthEndpoint) {
      throw error
    }

    return refreshSession()
      .then(() => sendRequest(settings))
      .catch((refreshError) => {
        clearAuthSession()
        throw error
      })
  })
}

module.exports = {
  request,
  storeAuthSession,
  clearAuthSession,
  getAccessToken,
  getRefreshToken
}
