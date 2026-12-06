const { getOrder, startWechatPayment, getPaymentStatus } = require('../../api/order')

const STATUS_LABELS = {
  PENDING_PAYMENT: '待付款',
  PAYMENT_REVIEW: '已付款，待人工核实',
  CLOSED: '已关闭',
  REFUNDED: '已全额退款',
  PAID: '已付款',
  PROCESSING: '处理中',
  SHIPPED: '已发货',
  COMPLETED: '已完成'
}

function requestWechatPayment(params) {
  return new Promise((resolve, reject) => {
    wx.requestPayment({
      timeStamp: params.timeStamp,
      nonceStr: params.nonceStr,
      package: params.package,
      signType: params.signType,
      paySign: params.paySign,
      success: resolve,
      fail: reject
    })
  })
}

Page({
  data: {
    loading: true,
    error: '',
    order: null,
    statusLabel: '',
    paying: false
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
      const shipment = response.data.shipment
      if (shipment && Array.isArray(shipment.tracks)) {
        shipment.tracks = shipment.tracks.map((track, index) => ({
          ...track, key: index, displayTime: new Date(track.time * 1000 + 8 * 3600000).toISOString().slice(0, 19).replace('T', ' ')
        }))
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

  async refreshPaymentStatus() {
    const response = await getPaymentStatus(this.orderNo)
    if (!response || response.code !== 'SUCCESS' || !response.data) {
      throw new Error((response && response.message) || '支付状态读取失败')
    }
    return response.data
  },

  async payNow() {
    if (this.data.paying || !this.orderNo) return
    this.setData({ paying: true, error: '' })
    let cancelled = false
    try {
      const response = await startWechatPayment(this.orderNo)
      if (!response || response.code !== 'SUCCESS' || !response.data) {
        throw new Error((response && response.message) || '发起微信支付失败')
      }

      const payment = response.data
      if (!payment.paymentReady) {
        const status = await this.refreshPaymentStatus()
        await this.loadOrder()
        if (status.paymentStatus === 'PAID') {
          wx.showToast({ title: '订单已付款', icon: 'success' })
        } else {
          wx.showToast({
            title: payment.message || '支付状态正在核实，请稍后刷新',
            icon: 'none'
          })
        }
        return
      }

      try {
        await requestWechatPayment(payment)
      } catch (paymentError) {
        cancelled = !!(paymentError && /cancel/i.test(paymentError.errMsg || ''))
      }

      // requestPayment success/fail is only a client-side signal.
      // Always ask the backend to reconcile with WeChat Pay.
      const status = await this.refreshPaymentStatus()
      await this.loadOrder()

      if (status.orderStatus === 'PAID' && status.paymentStatus === 'PAID') {
        wx.showToast({ title: '付款成功', icon: 'success' })
      } else if (status.orderStatus === 'PAYMENT_REVIEW') {
        wx.showToast({ title: '已收到付款，订单待商家核实', icon: 'none' })
      } else if (status.orderStatus === 'CLOSED') {
        wx.showToast({ title: '订单已关闭', icon: 'none' })
      } else if (cancelled) {
        wx.showToast({ title: '已取消支付', icon: 'none' })
      } else {
        wx.showToast({ title: '支付结果正在确认，请勿重复付款', icon: 'none' })
      }
    } catch (error) {
      this.setData({ error: error.message || '支付请求失败，请稍后重试' })
      wx.showToast({ title: error.message || '支付请求失败', icon: 'none' })
      try {
        await this.refreshPaymentStatus()
        await this.loadOrder()
      } catch (ignored) {
        // The order page remains refreshable when the network is unavailable.
      }
    } finally {
      this.setData({ paying: false })
    }
  },

  copyTracking() {
    const shipment = this.data.order && this.data.order.shipment
    if (shipment && shipment.trackingNo) wx.setClipboardData({ data: shipment.trackingNo })
  },

  goCart() {
    wx.redirectTo({ url: '/pages/cart/index' })
  }
})
