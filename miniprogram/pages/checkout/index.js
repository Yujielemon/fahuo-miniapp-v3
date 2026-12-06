const { getOrderConfirmation, createOrder } = require('../../api/order')
const { getAccessToken } = require('../../utils/request')

const BLOCKING_MESSAGES = {
  CART_EMPTY: '请先在购物车选择商品',
  SKU_UNAVAILABLE: '存在已下架或停用的商品规格',
  PRICE_UNAVAILABLE: '部分商品没有有效价格，请联系商家',
  ORDER_STOCK_NOT_ENOUGH: '当前没有一个仓库能够满足全部商品库存',
  ADDRESS_REQUIRED: '请先添加并选择收货地址',
  SHIPPING_FEE_NOT_CONFIGURED: '商家尚未配置正式运费规则，暂不能提交订单'
}

function createIdempotencyKey() {
  return 'mini-' + Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 14)
}

Page({
  data: {
    loading: true,
    submitting: false,
    error: '',
    confirmation: null,
    selectedAddressId: null,
    remark: '',
    blockingMessages: []
  },

  onLoad(options) {
    if (options && options.addressId) {
      this.setData({ selectedAddressId: Number(options.addressId) })
    }
  },

  onShow() {
    this.loadConfirmation()
  },

  onPullDownRefresh() {
    this.loadConfirmation().finally(() => wx.stopPullDownRefresh())
  },

  async loadConfirmation() {
    if (!getAccessToken()) {
      this.setData({ loading: false, error: '请先微信登录后确认订单' })
      return
    }
    this.setData({ loading: true, error: '' })
    try {
      const response = await getOrderConfirmation(this.data.selectedAddressId)
      if (!response || response.code !== 'SUCCESS' || !response.data) {
        throw new Error((response && response.message) || '订单确认信息读取失败')
      }
      const confirmation = response.data
      const selectedAddressId = confirmation.selectedAddress
        ? confirmation.selectedAddress.id
        : null
      this.setData({
        confirmation,
        selectedAddressId,
        blockingMessages: (confirmation.blockingReasons || [])
          .map((code) => BLOCKING_MESSAGES[code] || code),
        loading: false
      })
    } catch (error) {
      this.setData({
        loading: false,
        error: error.message || '订单确认信息读取失败，请稍后重试'
      })
    }
  },

  selectAddress(event) {
    const addressId = Number(event.currentTarget.dataset.id)
    this._idempotencyKey = null
    this.setData({ selectedAddressId: addressId, confirmation: null })
    this.loadConfirmation()
  },

  manageAddresses() {
    wx.navigateTo({ url: '/pages/address/index' })
  },

  inputRemark(event) {
    this.setData({ remark: event.detail.value })
  },

  async submitOrder() {
    const confirmation = this.data.confirmation
    if (this.data.submitting) return
    if (!confirmation || !confirmation.canCreateOrder) {
      wx.showToast({ title: '请先处理订单确认页中的提示', icon: 'none' })
      return
    }
    if (!this.data.selectedAddressId) {
      wx.showToast({ title: '请选择收货地址', icon: 'none' })
      return
    }

    if (!this._idempotencyKey) this._idempotencyKey = createIdempotencyKey()
    this.setData({ submitting: true, error: '' })
    try {
      const response = await createOrder({
        addressId: this.data.selectedAddressId,
        idempotencyKey: this._idempotencyKey,
        remark: this.data.remark
      })
      if (!response || response.code !== 'SUCCESS' || !response.data) {
        throw new Error((response && response.message) || '创建订单失败')
      }
      this._idempotencyKey = null
      wx.redirectTo({
        url: '/pages/order-detail/index?orderNo=' + encodeURIComponent(response.data.orderNo)
      })
    } catch (error) {
      this.setData({
        submitting: false,
        error: error.message || '创建订单失败，请稍后重试'
      })
      wx.showToast({ title: error.message || '创建订单失败', icon: 'none' })
    }
  }
})
