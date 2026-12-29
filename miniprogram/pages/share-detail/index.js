const { getShareOrder } = require('../../api/share-order')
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
  openOrder() {
    if (this.token !== getAccessToken()) return this.refresh()
    const no = this.data.order && this.data.order.salesOrderNo
    if (no) wx.navigateTo({ url: '/pages/order-detail/index?orderNo=' + encodeURIComponent(no) })
  }
})
