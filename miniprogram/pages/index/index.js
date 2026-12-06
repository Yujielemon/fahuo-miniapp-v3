Page({
  goSearch() {
    wx.navigateTo({ url: '/pages/search/index' })
  },

  showComingSoon() {
    wx.showToast({
      title: '订单功能正在接入',
      icon: 'none'
    })
  }
})
