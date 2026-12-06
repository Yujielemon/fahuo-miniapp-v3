const { searchProducts } = require('../../api/product')

Page({
  data: {
    keyword: '',
    loading: false,
    searched: false,
    error: '',
    products: []
  },

  onInput(event) {
    this.setData({ keyword: event.detail.value, error: '' })
  },

  async onSearch() {
    const keyword = (this.data.keyword || '').trim()
    if (!keyword) {
      wx.showToast({ title: '请输入商品编号', icon: 'none' })
      return
    }
    if (this.data.loading) return

    this.setData({ loading: true, error: '', products: [], searched: false })
    try {
      const response = await searchProducts(keyword)
      const payload = response.data || response
      const items = Array.isArray(payload) ? payload : (payload.items || payload.records || [])
      this.setData({ products: items, searched: true })
    } catch (error) {
      this.setData({
        error: error.message || '搜索失败，请稍后重试',
        searched: true
      })
    } finally {
      this.setData({ loading: false })
    }
  },

  openProduct(event) {
    const productId = event.currentTarget.dataset.id
    if (!productId) {
      wx.showToast({ title: '商品详情接口尚未接入', icon: 'none' })
      return
    }
    wx.navigateTo({
      url: '/pages/product/index?id=' + encodeURIComponent(productId)
    })
  }
})
