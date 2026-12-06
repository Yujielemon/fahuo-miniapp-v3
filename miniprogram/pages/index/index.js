Page({
  goSearch() {
    wx.navigateTo({ url: '/pages/search/index' })
  },

  goAccount() {
    wx.navigateTo({ url: '/pages/account/index' })
  },

  showComingSoon() {
    wx.showToast({
      title: '订单功能正在接入',
      icon: 'none'
    })
  }
})
