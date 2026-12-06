const { getOrder } = require('../../api/order')

const STATUS_LABELS = {
  PENDING_PAYMENT: '待付款',
  CLOSED: '已关闭',
  PAID: '已付款',
  PROCESSING: '处理中',
  SHIPPED: '已发货',
  COMPLETED: '已完成'
}

Page({
  data: {
    loading: true,
    error: '',
    order: null,
    statusLabel: ''
  },

  onLoad(options) {
    this.orderNo = options.orderNo || ''
  },

  onShow() {
    this.loadOrder()
  },

  onPullDownRefresh() {
    this.loadOrder().finally(() => wx.stopPullDownRefresh())
  },

  async loadOrder() {
    if (!this.orderNo) {
      this.setData({ loading: false, error: '缺少订单编号' })
      return
    }
    this.setData({ loading: true, error: '' })
    try {
      const response = await getOrder(this.orderNo)
      if (!response || response.code !== 'SUCCESS' || !response.data) {
        throw new Error((response && response.message) || '读取订单失败')
      }
      this.setData({
        order: response.data,
        statusLabel: STATUS_LABELS[response.data.orderStatus] || response.data.orderStatus,
        loading: false
      })
    } catch (error) {
      this.setData({ loading: false, error: error.message || '读取订单失败' })
    }
  },

  goCart() {
    wx.redirectTo({ url: '/pages/cart/index' })
  }
})
