const { getOrder, startWechatPayment, getPaymentStatus, aftersale } = require('../../api/order')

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

const CASE_LABELS = { PENDING:'待商家审核', ACCEPTED:'商家已同意', RETURN_SENT:'已登记退货物流', INSPECTED:'已验收，待财务审批', APPROVED:'退款已批准，待支付平台确认', REJECTED:'申请已驳回', CANCELLED:'已撤销' }
const REFUND_LABELS = { CREATING:'待执行退款', UNKNOWN:'退款结果待核实', PROCESSING:'退款处理中', SUCCESS:'微信退款成功', CLOSED:'退款关闭，需联系商家', ABNORMAL:'退款异常，需联系商家' }
const RETURN_CARRIERS = ['SF','ZTO','YTO','STO','YUNDA','JD','EMS','JT']
const RETURN_NAMES = ['顺丰','中通','圆通','申通','韵达','京东','邮政EMS','极兔']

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
    paying: false,
    aftersaleCase: null,
    aftersaleError: '',
    aftersaleBusy: false,
    aftersaleLoaded: false,
    returnNames: RETURN_NAMES,
    returnIndex: 0,
    returnTracking: ''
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
      await this.loadAftersale()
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

  async loadAftersale() {
    this.setData({ aftersaleLoaded: false, aftersaleError: '' })
    try {
      const r = await aftersale(this.orderNo)
      if (!r || r.code !== 'SUCCESS') throw new Error((r && r.message) || '售后读取失败')
      const c = r.data || null
      if (c) {
        c.statusLabel = CASE_LABELS[c.status] || c.status
        c.refundLabel = REFUND_LABELS[c.refundStatus] || ''
      }
      this.setData({ aftersaleCase: c, aftersaleLoaded: true })
    } catch (e) {
      this.setData({ aftersaleCase: null, aftersaleError: e.message || '售后读取失败' })
    }
  },

  async submitAftersale() {
    if (this.data.aftersaleBusy || !this.data.aftersaleLoaded) return
    this.setData({ aftersaleBusy: true })
    try {
      const r = await new Promise((resolve,reject) => wx.showModal({ title:'整单全额售后申请', editable:true, placeholderText:'请输入售后原因（最多255字）', success:resolve, fail:reject }))
      if (!r.confirm) return
      const reason = (r.content || '').trim()
      if (!reason || reason.length > 255) throw new Error('请填写1至255字原因')
      await this.aftersaleAction('', { reason })
    } catch(e) { wx.showToast({title:e.message || '提交失败，请刷新核实',icon:'none'}) }
    finally { this.setData({ aftersaleBusy:false }) }
  },
  async aftersaleAction(suffix,data) {
    const r = await aftersale(this.orderNo,'POST',data,suffix)
    if (!r || r.code !== 'SUCCESS') throw new Error((r && r.message) || '操作失败')
    await this.loadAftersale()
  },
  async cancelAftersale() {
    const c=this.data.aftersaleCase
    if (!c || this.data.aftersaleBusy) return
    this.setData({aftersaleBusy:true})
    try { await this.aftersaleAction('/'+c.id+'/cancel',{}) }
    catch(e) {wx.showToast({title:e.message||'撤销失败',icon:'none'})}
    finally {this.setData({aftersaleBusy:false})}
  },
  changeReturnCarrier(e) {this.setData({returnIndex:Number(e.detail.value)})},
  changeReturnTracking(e) {this.setData({returnTracking:e.detail.value})},
  async sendReturn() {
    const c=this.data.aftersaleCase
    if(!c || this.data.aftersaleBusy)return
    this.setData({aftersaleBusy:true})
    try {await this.aftersaleAction('/'+c.id+'/return',{carrier:RETURN_CARRIERS[this.data.returnIndex],tracking:this.data.returnTracking.trim()})}
    catch(e){wx.showToast({title:e.message||'登记失败',icon:'none'})}
    finally{this.setData({aftersaleBusy:false})}
  },

  copyTracking() {
    const shipment = this.data.order && this.data.order.shipment
    if (shipment && shipment.trackingNo) wx.setClipboardData({ data: shipment.trackingNo })
  },

  goCart() {
    wx.redirectTo({ url: '/pages/cart/index' })
  }
})
