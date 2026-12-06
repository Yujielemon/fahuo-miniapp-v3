const {
  loginWithWechatCode,
  logoutWechatSession,
  getConsumerProfile
} = require('../../api/auth')
const {
  storeAuthSession,
  clearAuthSession,
  getAccessToken,
  getRefreshToken
} = require('../../utils/request')

function getLoginCode() {
  return new Promise((resolve, reject) => {
    wx.login({
      timeout: 10000,
      success(result) {
        if (result && result.code) {
          resolve(result.code)
        } else {
          reject(new Error('微信未返回登录凭证，请重试'))
        }
      },
      fail(error) {
        reject(new Error(error.errMsg || '调用微信登录失败'))
      }
    })
  })
}

Page({
  data: {
    loading: false,
    loggedIn: false,
    profile: null,
    error: ''
  },

  onShow() {
    this.loadProfile()
  },

  async loadProfile() {
    if (!getAccessToken()) {
      this.setData({ loggedIn: false, profile: null, error: '' })
      return
    }

    this.setData({ loading: true, error: '' })
    try {
      const response = await getConsumerProfile()
      if (response.code !== 'SUCCESS') {
        throw new Error(response.message || '读取账户信息失败')
      }
      this.setData({
        loggedIn: true,
        profile: response.data,
        loading: false
      })
    } catch (error) {
      this.setData({
        loggedIn: false,
        profile: null,
        loading: false,
        error: error.message || '登录状态已失效，请重新登录'
      })
    }
  },

  async login() {
    if (this.data.loading) return
    this.setData({ loading: true, error: '' })
    try {
      const code = await getLoginCode()
      const response = await loginWithWechatCode(code)
      if (response.code !== 'SUCCESS' || !response.data) {
        throw new Error(response.message || '微信登录失败')
      }
      storeAuthSession(response.data)
      this.setData({
        loggedIn: true,
        profile: response.data.user,
        loading: false,
        error: ''
      })
      wx.showToast({ title: '登录成功', icon: 'success' })
    } catch (error) {
      this.setData({
        loading: false,
        error: error.message || '微信登录失败，请稍后重试'
      })
    }
  },

  async logout() {
    if (this.data.loading) return
    this.setData({ loading: true, error: '' })
    try {
      // Read the profile first; request.js refreshes an expired access token
      // and rotates the refresh token before we read the latest token below.
      if (getAccessToken()) {
        await getConsumerProfile()
        const refreshToken = getRefreshToken()
        if (refreshToken) await logoutWechatSession(refreshToken)
      }
    } catch (error) {
      // Local logout must still complete if the network is unavailable.
    } finally {
      clearAuthSession()
      this.setData({
        loading: false,
        loggedIn: false,
        profile: null,
        error: ''
      })
      wx.showToast({ title: '已退出登录', icon: 'success' })
    }
  }
})
