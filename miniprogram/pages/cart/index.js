const {
  getCart,
  updateCartItemQuantity,
  updateCartItemSelection,
  updateCartSelection,
  removeCartItem,
  clearCart
} = require('../../api/cart')
const { getAccessToken } = require('../../utils/request')

Page({
  data: {
    loading: true,
    mutating: false,
    error: '',
    loginRequired: false,
    cart: null,
    allSelected: false
  },

  onShow() {
    this.loadCart()
  },

  onPullDownRefresh() {
    this.loadCart().finally(() => wx.stopPullDownRefresh())
  },

  async loadCart() {
    if (!getAccessToken()) {
      this.setData({
        loading: false,
        loginRequired: true,
        cart: null,
        error: ''
      })
      return
    }

    this.setData({ loading: true, error: '', loginRequired: false })
    try {
      const response = await getCart()
      this.applyCartResponse(response)
    } catch (error) {
      this.setData({
        loading: false,
        loginRequired: error.statusCode === 401,
        error: error.message || '购物车读取失败，请稍后重试'
      })
    }
  },

  applyCartResponse(response) {
    if (!response || response.code !== 'SUCCESS' || !response.data) {
      throw new Error((response && response.message) || '购物车数据格式异常')
    }
    const cart = response.data
    this.setData({
      cart,
      allSelected: cart.itemCount > 0 && cart.selectedItemCount === cart.itemCount,
      loading: false,
      mutating: false,
      loginRequired: false,
      error: ''
    })
  },

  async runMutation(action) {
    if (this.data.mutating) return
    this.setData({ mutating: true, error: '' })
    try {
      const response = await action()
      this.applyCartResponse(response)
    } catch (error) {
      this.setData({
        mutating: false,
        loginRequired: error.statusCode === 401,
        error: error.message || '购物车更新失败，请稍后重试'
      })
    }
  },

  changeQuantity(event) {
    const itemId = Number(event.currentTarget.dataset.id)
    const delta = Number(event.currentTarget.dataset.delta) || 0
    const item = (this.data.cart && this.data.cart.items || [])
      .find((entry) => Number(entry.itemId) === itemId)
    if (!item) return
    const quantity = item.quantity + delta
    if (quantity < 1 || quantity > 999) return
    this.runMutation(() => updateCartItemQuantity(itemId, quantity))
  },

  toggleItemSelection(event) {
    const itemId = Number(event.currentTarget.dataset.id)
    const selected = event.currentTarget.dataset.selected === 'true'
    this.runMutation(() => updateCartItemSelection(itemId, selected))
  },

  toggleAllSelection() {
    if (!this.data.cart || !this.data.cart.itemCount) return
    this.runMutation(() => updateCartSelection(!this.data.allSelected))
  },

  removeItem(event) {
    const itemId = Number(event.currentTarget.dataset.id)
    wx.showModal({
      title: '删除商品',
      content: '确定将这件商品从购物车中删除吗？',
      confirmText: '删除',
      confirmColor: '#c64d42',
      success: (result) => {
        if (result.confirm) {
          this.runMutation(() => removeCartItem(itemId))
        }
      }
    })
  },

  confirmClearCart() {
    if (!this.data.cart || !this.data.cart.itemCount) return
    wx.showModal({
      title: '清空购物车',
      content: '确定删除购物车中的全部商品吗？',
      confirmText: '清空',
      confirmColor: '#c64d42',
      success: (result) => {
        if (result.confirm) this.runMutation(() => clearCart())
      }
    })
  },

  goLogin() {
    wx.navigateTo({ url: '/pages/account/index' })
  },

  goSearch() {
    wx.navigateTo({ url: '/pages/search/index' })
  },

  checkout() {
    const cart = this.data.cart
    if (!cart || !cart.selectedItemCount) {
      wx.showToast({ title: '请先选择要购买的商品', icon: 'none' })
      return
    }
    if (!cart.selectedPriceAvailable || cart.pricingStatus !== 'READY') {
      wx.showToast({ title: '部分商品价格暂不可用，请检查商品', icon: 'none' })
      return
    }
    wx.showToast({
      title: '购物车已就绪，订单确认将在下一阶段接入',
      icon: 'none'
    })
  }
})
