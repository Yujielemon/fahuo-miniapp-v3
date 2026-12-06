const env = require('../config/env')

function request(options) {
  const baseUrl = env.apiBaseUrl

  if (!baseUrl) {
    return Promise.reject(new Error('尚未配置 API 地址，请先设置 miniprogram/config/env.js'))
  }

  return new Promise((resolve, reject) => {
    wx.request({
      url: baseUrl.replace(/\/$/, '') + options.url,
      method: options.method || 'GET',
      data: options.data || {},
      header: {
        'Content-Type': 'application/json',
        ...(options.header || {})
      },
      timeout: options.timeout || 15000,
      success(response) {
        const body = response.data || {}
        if (response.statusCode >= 200 && response.statusCode < 300) {
          resolve(body)
          return
        }
        reject(new Error(body.message || '请求失败，请稍后重试'))
      },
      fail(error) {
        reject(new Error(error.errMsg || '网络连接失败'))
      }
    })
  })
}

module.exports = { request }
