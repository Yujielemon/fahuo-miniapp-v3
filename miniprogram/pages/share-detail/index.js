const { listMyShareOrders } = require('../../api/share-order')
const { getAccessToken } = require('../../utils/request')
const { payload } = require('../../utils/catalog')
const { shareOrderView } = require('../../utils/share-order')

Page({
  data: { order: null, error: '' },
  onLoad(options) { this.id = options.id },
  onShow() { return this.refresh() },
  onHide() {
    this.token = null
    this.setData({ order: null })
  },
  onUnload() { this.token = null },
  async refresh() {
    const token = this.token = getAccessToken()
    if (!token) return this.setData({ order: null, error: '请先登录后查看分享单' })
    this.setData({ order: null, error: '' })
    const requestId = this.requestId = (this.requestId || 0) + 1
    try {
      const result = payload(await listMyShareOrders())
      if (this.token !== token || this.requestId !== requestId) return
      if (token !== getAccessToken()) throw new Error()
      const rows = Array.isArray(result) ? result : result.items
      const order = shareOrderView(rows.find(row => String(row.id) === this.id))
      this.setData({ order, error: order ? '' : '未找到该分享单' })
    } catch (_) {
      if (this.token === token && this.requestId === requestId) this.setData({ error: '无法读取分享单，请重试' })
    }
  },
  openOrder() {
    if (this.token !== getAccessToken()) return this.refresh()
    const no = this.data.order && this.data.order.salesOrderNo
    if (no) wx.navigateTo({ url: '/pages/order-detail/index?orderNo=' + encodeURIComponent(no) })
  }
})
