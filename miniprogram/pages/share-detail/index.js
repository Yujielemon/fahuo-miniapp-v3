const { getShareOrder, confirmSharePrice, cancelShareOrder } = require('../../api/share-order')
const { getAccessToken } = require('../../utils/request')
const { payload } = require('../../utils/catalog')
const { shareOrderView } = require('../../utils/share-order')
const { payShareOrder, paymentMessage } = require('../../utils/share-payment')

Page({
  data: { order: null, error: '', busy: false },
  onLoad(options) { this.id = options.id },
  onShow() { return this.refresh() },
  onHide() {
    this.token = null
    this.setData({ order: null, busy: false })
  },
  onUnload() { this.token = null },
  async refresh() {
    const token = this.token = getAccessToken()
    if (!token) return this.setData({ order: null, error: '请先登录后查看分享单' })
    this.setData({ order: null, error: '' })
    const requestId = this.requestId = (this.requestId || 0) + 1
    if (!this.id) return this.setData({ order: null, error: '未找到该分享单' })
    try {
      const result = payload(await getShareOrder(this.id))
      if (this.token !== token || this.requestId !== requestId) return
      if (token !== getAccessToken()) throw new Error()
      const order = shareOrderView(result)
      this.setData({ order, error: order ? '' : '未找到该分享单' })
    } catch (e) {
      if (this.token !== token || this.requestId !== requestId) return
      // 不存在/非本人后端统一 404
      if (e && (e.statusCode === 404 || e.code === 'SHARE_ORDER_NOT_FOUND')) this.setData({ order: null, error: '未找到该分享单' })
      else this.setData({ error: '无法读取分享单，请重试' })
    }
  },
  // 与订单列表同一套操作：继续付款、确认/拒绝改价、取消；结果以刷新后的
  // 服务器状态为准，操作期间 busy 防重复点击。
  async payShare() {
    const order = this.data.order
    if (!order || !order.canPay || this.data.busy) return
    if (this.token !== getAccessToken()) return this.refresh()
    this.setData({ busy: true })
    try {
      const status = await payShareOrder(order.id, order.amountDueText, order.status)
      wx.showToast({ title: paymentMessage(status), icon: 'none' })
    } catch (e) {
      wx.showToast({ title: (e && e.message) || '请先核实订单状态', icon: 'none' })
    } finally {
      this.setData({ busy: false })
      await this.refresh()
    }
  },
  async confirmPrice(e) {
    const order = this.data.order
    const accept = e.currentTarget.dataset.accept === 'true'
    if (!order || !order.canConfirmPrice || this.data.busy) return
    if (this.token !== getAccessToken()) return this.refresh()
    const confirmed = await new Promise(resolve => wx.showModal({
      title: accept ? '确认补差付款' : '拒绝改价并取消订单',
      content: accept ? [
        order.productName, order.reviewRemark || '',
        '含运费合计 ¥' + order.payableText + '，已付 ¥' + order.paidAmountText,
        '本次补差 ¥' + order.amountDueText,
      ].filter(Boolean).join('\n') : '取消后已付金额将原路退回。',
      confirmText: accept ? '确认补差' : '拒绝改价',
      success: r => resolve(r.confirm), fail: () => resolve(false),
    }))
    if (!confirmed) return
    this.setData({ busy: true })
    try {
      const updated = shareOrderView(payload(await (accept
        ? confirmSharePrice(order.id) : cancelShareOrder(order.id))))
      if (accept) {
        if (!updated || String(updated.id) !== String(order.id)
          || updated.amountDueText !== order.amountDueText || !updated.canPay) {
          throw new Error('订单已变化，请重新核对')
        }
        const status = await payShareOrder(order.id, updated.amountDueText, updated.status)
        wx.showToast({ title: paymentMessage(status), icon: 'none' })
      } else {
        wx.showToast({ title: '已拒绝改价，已付金额将退回', icon: 'success' })
      }
    } catch (err) {
      wx.showToast({ title: (err && err.message) || '操作失败，请重试', icon: 'none' })
    } finally {
      this.setData({ busy: false })
      await this.refresh()
    }
  },
  async cancelShare() {
    const order = this.data.order
    if (!order || !order.canCancel || this.data.busy) return
    if (this.token !== getAccessToken()) return this.refresh()
    const confirmed = await new Promise(resolve => wx.showModal({
      title: '取消分享单',
      content: '确定取消这张分享单吗？已付金额将原路退回。',
      success: r => resolve(!!r.confirm), fail: () => resolve(false),
    }))
    if (!confirmed) return
    this.setData({ busy: true })
    try {
      payload(await cancelShareOrder(order.id))
      wx.showToast({ title: '已取消', icon: 'success' })
    } catch (err) {
      wx.showToast({ title: (err && err.message) || '取消失败，请重试', icon: 'none' })
    } finally {
      this.setData({ busy: false })
      await this.refresh()
    }
  },
  openOrder() {
    if (this.token !== getAccessToken()) return this.refresh()
    const no = this.data.order && this.data.order.salesOrderNo
    if (no) wx.navigateTo({ url: '/pages/order-detail/index?orderNo=' + encodeURIComponent(no) })
  }
})
