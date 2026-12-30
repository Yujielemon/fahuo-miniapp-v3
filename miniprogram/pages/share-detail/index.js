const { getShareOrder, confirmSharePrice, cancelShareOrder } = require('../../api/share-order')
const { getAccessToken, getSessionEpoch } = require('../../utils/request')
const { payload } = require('../../utils/catalog')
const { shareOrderView } = require('../../utils/share-order')
const { payShareOrder, paymentMessage } = require('../../utils/share-payment')

Page({
  data: { order: null, error: '', busy: false },
  onLoad(options) { this.id = options.id },
  onShow() {
    this._visible = true
    return this.refresh()
  },
  onHide() {
    this._visible = false
    this.requestId = (this.requestId || 0) + 1
    this.token = null
    this._epoch = null
    this.setData({ order: null, busy: false })
  },
  onUnload() {
    this._visible = false
    this.requestId = (this.requestId || 0) + 1
    this.token = null
    this._epoch = null
  },
  // A response is current only while the page is visible, it belongs to
  // the latest read, and the session generation is unchanged. Token
  // rotation inside one session keeps the epoch, so a refreshed token is
  // legitimate; logout / account switch bumps the epoch and makes every
  // late response from the old session inert.
  _isVisible() { return this._visible !== false },
  // The displayed order was loaded under this._epoch. Same epoch with a
  // different token string is a same-session rotation: adopt the new
  // token and proceed. A different epoch means the order belongs to a
  // previous account: never submit it under the new one, re-read instead.
  _sessionStillOwnsOrder() {
    if (this._epoch == null || this._epoch !== getSessionEpoch()) return false
    this.token = getAccessToken()
    return !!this.token
  },
  async refresh() {
    if (!this._isVisible()) return
    const epoch = getSessionEpoch()
    const token = getAccessToken()
    this._epoch = epoch
    this.token = token
    const requestId = this.requestId = (this.requestId || 0) + 1
    if (!token) return this.setData({ order: null, error: '请先登录后查看分享单' })
    this.setData({ order: null, error: '' })
    if (!this.id) return this.setData({ order: null, error: '未找到该分享单' })
    try {
      const result = payload(await getShareOrder(this.id))
      if (!this._isVisible() || this.requestId !== requestId) return
      if (getSessionEpoch() !== epoch) {
        // Account switched (or logged out) while reading: discard the old
        // account's order and re-read under the current session.
        if (getAccessToken()) return this.refresh()
        this.token = null
        this._epoch = getSessionEpoch()
        return this.setData({ order: null, error: '请先登录后查看分享单' })
      }
      // Same session: the token may have rotated during the 401 refresh.
      this.token = getAccessToken()
      const order = shareOrderView(result)
      if (!order || String(order.id) !== String(this.id)) {
        return this.setData({ order: null, error: '未找到该分享单' })
      }
      this.setData({ order, error: '' })
    } catch (e) {
      if (!this._isVisible() || this.requestId !== requestId) return
      if (getSessionEpoch() !== epoch) {
        if (e && e.authExpired && !getAccessToken()) {
          // Our own session was definitively cleared; still logged out.
          this.token = null
          this._epoch = getSessionEpoch()
          return this.setData({ order: null, error: '登录状态已失效，请重新登录' })
        }
        // Stale old-session failure: no prompt, re-read under the new
        // session if there is one.
        if (getAccessToken()) return this.refresh()
        this.token = null
        this._epoch = getSessionEpoch()
        return this.setData({ order: null, error: '请先登录后查看分享单' })
      }
      this.token = getAccessToken()
      // 不存在/非本人后端统一 404
      if (e && (e.statusCode === 404 || e.code === 'SHARE_ORDER_NOT_FOUND')) {
        this.setData({ order: null, error: '未找到该分享单' })
      } else if (e && (e.authExpired || e.authTransient)) {
        this.setData({ order: null, error: e.message })
      } else {
        this.setData({ error: '无法读取分享单，请重试' })
      }
    }
  },
  // Explicit re-login entry after a definitive 401 on a write: the write
  // was not replayed; after logging in again the user re-checks the order
  // state here and decides whether to act again.
  promptRelogin(err) {
    if (!err || !err.authExpired) return false
    wx.showModal({
      title: '登录状态已失效',
      content: '操作未自动重试。请重新登录后核对订单状态，再决定是否再次操作。',
      confirmText: '去登录',
      success: r => { if (r.confirm) wx.navigateTo({ url: '/pages/account/index' }) },
    })
    return true
  },
  // Write failures: prompt only for the session that issued the write.
  // authExpired clears that session (epoch bumps, no token left); if a
  // new account has since logged in, the old prompt must not appear.
  _handleWriteError(err, epoch, fallback) {
    if (!this._isVisible()) return
    if (err && err.authExpired && !getAccessToken()
      && (err.sessionEpoch === undefined || err.sessionEpoch === epoch)) {
      this.promptRelogin(err)
      return
    }
    if (getSessionEpoch() !== epoch) return
    wx.showToast({ title: (err && err.message) || fallback, icon: 'none' })
  },
  _finishWrite() {
    if (!this._isVisible()) return Promise.resolve()
    this.setData({ busy: false })
    // Re-read under whatever session is current now (rotated, recovered,
    // cleared or switched); refresh() itself discards stale results.
    return this.refresh()
  },
  // 与订单列表同一套操作：继续付款、确认/拒绝改价、取消；结果以刷新后的
  // 服务器状态为准，操作期间 busy 防重复点击（确认弹窗期间同样占用）。
  async payShare() {
    const order = this.data.order
    if (!order || !order.canPay || this.data.busy) return
    if (!this._sessionStillOwnsOrder()) return this.refresh()
    const epoch = getSessionEpoch()
    this.setData({ busy: true })
    try {
      const status = await payShareOrder(order.id, order.amountDueText, order.status)
      if (this._isVisible() && getSessionEpoch() === epoch) {
        wx.showToast({ title: paymentMessage(status), icon: 'none' })
      }
    } catch (e) {
      this._handleWriteError(e, epoch, '请先核实订单状态')
    } finally {
      await this._finishWrite()
    }
  },
  async confirmPrice(e) {
    const order = this.data.order
    const accept = e.currentTarget.dataset.accept === 'true'
    if (!order || !order.canConfirmPrice || this.data.busy) return
    if (!this._sessionStillOwnsOrder()) return this.refresh()
    const epoch = getSessionEpoch()
    this.setData({ busy: true })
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
    if (!confirmed || !this._isVisible() || getSessionEpoch() !== epoch) {
      if (this._isVisible()) this.setData({ busy: false })
      if (confirmed && this._isVisible() && getSessionEpoch() !== epoch) await this.refresh()
      return
    }
    try {
      const updated = shareOrderView(payload(await (accept
        ? confirmSharePrice(order.id) : cancelShareOrder(order.id))))
      if (accept) {
        if (!updated || String(updated.id) !== String(order.id)
          || updated.amountDueText !== order.amountDueText || !updated.canPay) {
          throw new Error('订单已变化，请重新核对')
        }
        if (!this._isVisible() || getSessionEpoch() !== epoch) return
        const status = await payShareOrder(order.id, updated.amountDueText, updated.status)
        if (this._isVisible() && getSessionEpoch() === epoch) {
          wx.showToast({ title: paymentMessage(status), icon: 'none' })
        }
      } else if (this._isVisible() && getSessionEpoch() === epoch) {
        wx.showToast({ title: '已拒绝改价，已付金额将退回', icon: 'success' })
      }
    } catch (err) {
      this._handleWriteError(err, epoch, '操作失败，请重试')
    } finally {
      await this._finishWrite()
    }
  },
  async cancelShare() {
    const order = this.data.order
    if (!order || !order.canCancel || this.data.busy) return
    if (!this._sessionStillOwnsOrder()) return this.refresh()
    const epoch = getSessionEpoch()
    this.setData({ busy: true })
    const confirmed = await new Promise(resolve => wx.showModal({
      title: '取消分享单',
      content: '确定取消这张分享单吗？已付金额将原路退回。',
      success: r => resolve(!!r.confirm), fail: () => resolve(false),
    }))
    if (!confirmed || !this._isVisible() || getSessionEpoch() !== epoch) {
      if (this._isVisible()) this.setData({ busy: false })
      if (confirmed && this._isVisible() && getSessionEpoch() !== epoch) await this.refresh()
      return
    }
    try {
      payload(await cancelShareOrder(order.id))
      if (this._isVisible() && getSessionEpoch() === epoch) {
        wx.showToast({ title: '已取消', icon: 'success' })
      }
    } catch (err) {
      this._handleWriteError(err, epoch, '取消失败，请重试')
    } finally {
      await this._finishWrite()
    }
  },
  openOrder() {
    if (!this._sessionStillOwnsOrder()) return this.refresh()
    const no = this.data.order && this.data.order.salesOrderNo
    if (no) wx.navigateTo({ url: '/pages/order-detail/index?orderNo=' + encodeURIComponent(no) })
  }
})
