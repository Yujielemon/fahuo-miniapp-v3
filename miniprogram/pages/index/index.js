Page({
  goSearch() {
    wx.navigateTo({ url: '/pages/search/index' })
  },

  goCart() {
    wx.navigateTo({ url: '/pages/cart/index' })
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
