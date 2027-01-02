const { getShareLink, createShareOrder, getShareOrder } = require('../../api/share-order')
const { getAddresses } = require('../../api/address')
const { loginWithWechatCode } = require('../../api/auth')
const { getAccessToken, getSessionEpoch, storeAuthSessionIfEpoch } = require('../../utils/request')
const { payload } = require('../../utils/catalog')
const { validateAmount, linkView, shareOrderView } = require('../../utils/share-order')
const { payShareOrder, paymentMessage } = require('../../utils/share-payment')
const env = require('../../config/env')

const emptyManual = () => ({ recipientName: '', phone: '', province: '', city: '', district: '', detailAddress: '', postalCode: '' })

function loginCode() {
  return new Promise((resolve, reject) => wx.login({
    timeout: 10000,
    success: r => (r && r.code ? resolve(r.code) : reject(Error('微信未返回登录凭证'))),
    fail: e => reject(Error(e.errMsg || '微信登录失败')),
  }))
}

Page({
  data: {
    code: '', loading: true, submitting: false, paying: false, error: '', invalid: false,
    verifyOrderId: null, verifyError: '', verifying: false,
    link: null, submittedOrder: null, displayOrder: null,
    amount: '', amountText: '', quantity: 1, addressExpanded: false, selectedSkuId: null, remark: '',
    addresses: [], selectedAddressId: null, addressSource: 'EXISTING',
    manual: emptyManual(), manualVisible: false,
    merchantWechatId: env.merchantWechatId || '',
  },
  onLoad(options) {
    // A fresh page from a share card is a new entry: drop any pending
    // app-level entry marker for this code so onShow does not reload twice.
    this._consumeShareEntry((options && options.code) || '')
    return this.load((options && options.code) || '')
  },
  // Every new entry (cold load, card re-entry on a reused page, manual
  // reload) gets a fresh sequence number, even for the same code. Async
  // work captures its sequence and code; once a newer entry begins, the
  // old entry's success, error and finally paths must not touch the page.
  _beginEntry(code) {
    const seq = (this._entrySeq || 0) + 1
    this._entrySeq = seq
    this._formEpoch = null
    this._addressChosen = false
    this._refreshOnReturn = false
    this._idempotencyKey = null
    this._importingAddress = false
    this.setData({ code, loading: true, invalid: false, error: '',
      submitting: false, paying: false, verifying: false,
      verifyOrderId: null, verifyError: '', link: null,
      submittedOrder: null, displayOrder: null, selectedSkuId: null,
      amount: '', amountText: '', quantity: 1, addressExpanded: false, remark: '', manual: emptyManual(), manualVisible: false,
      addresses: [], selectedAddressId: null, addressSource: 'EXISTING' })
    return seq
  },
  _isCurrent(seq, code) {
    return seq === (this._entrySeq || 0) && (code === undefined || code === this.data.code)
  },
  _ownsForm(seq, code) {
    if (!this._isCurrent(seq, code)) return false
    if (this._formEpoch == null) this._formEpoch = getSessionEpoch()
    if (this._formEpoch === getSessionEpoch()) return true
    // Never rebind a filled draft or an in-flight write to a new login.
    this._beginEntry(code)
    this.setData({ loading: false, error: '登录状态已变化，请先核对原账号订单，再重新打开链接' })
    return false
  },
  _consumeShareEntry(code) {
    if (typeof getApp !== 'function') return null
    const app = getApp()
    const entry = app && app.globalData && app.globalData.pendingShareEntry
    if (!entry) return null
    if (code && entry.code !== code) return null
    app.globalData.pendingShareEntry = null
    return entry
  },
  onShow() {
    this._hidden = false
    // Hot-start reuse: App.onShow records a pending entry only for a share
    // card scene (see app.js). Payment, address picking and plain
    // foreground returns record nothing, so drafts and the current order
    // survive those; a card re-entry starts a blank form for its code.
    const entry = this._consumeShareEntry('')
    if (entry) {
      this._refreshOnReturn = false
      return this.load(entry.code)
    }
    // The form draft (amount, remark, manual address) and any displayed
    // order belong to the session that loaded them. Logout / account
    // switch bumps the epoch: start a blank entry for the same code
    // instead of letting the new account see or submit the old draft.
    // Same-account token rotation keeps the epoch and the draft.
    if (this._formEpoch != null && this._formEpoch !== getSessionEpoch() && this.data.code) {
      this._refreshOnReturn = false
      return this.load(this.data.code)
    }
    if (this._refreshOnReturn) {
      this._refreshOnReturn = false
      // Returning is not a new purchase. Keep the order locked until verified.
      const id = this.data.verifyOrderId || this.data.displayOrder?.id
      if (!id || this.data.paying || this.data.verifying) return
      this.setData({ verifyOrderId: id, verifyError: '正在核实本单状态…' })
      return this.retryVerify()
    }
  },
  onHide() { this._hidden = true },
  onUnload() { this._entrySeq = (this._entrySeq || 0) + 1 },
  async ensureLogin() {
    if (getAccessToken()) return
    const epoch = getSessionEpoch()
    const session = payload(await loginWithWechatCode(await loginCode()))
    // A delayed auto-login must never overwrite a session established
    // meanwhile, nor resurrect one after logout. If a new session is
    // already present, continue under it; if the user logged out in the
    // meantime, stop instead of silently logging back in.
    if (!storeAuthSessionIfEpoch(session, epoch) && !getAccessToken()) {
      const error = new Error('登录状态已变化，请重试')
      error.sessionChanged = true
      throw error
    }
  },
  // Button handler: the tap event must never be passed as the share code.
  reloadLink() { return this.load() },
  async load(code) {
    // Link reload must never clear an unverified payment into a new form.
    // An explicit code is a new entry and supersedes the old one instead.
    if (code === undefined && this.data.verifyOrderId) return this.retryVerify()
    const seq = this._beginEntry(code === undefined ? this.data.code : code)
    const entryCode = this.data.code
    if (!entryCode) { this.setData({ loading: false, invalid: true }); return }
    try {
      await this.ensureLogin()
      if (!this._isCurrent(seq, entryCode)) return
      this._formEpoch = getSessionEpoch()
      const link = linkView(payload(await getShareLink(entryCode)))
      if (!this._ownsForm(seq, entryCode)) return
      if (!link || !link.valid) { this.setData({ loading: false, invalid: true, link: null }); return }
      const available = link.variants.filter(v => v.available)
      this.setData({ link, loading: false, selectedSkuId: available.length === 1 ? available[0].skuId : null })
      await this.loadAddresses(seq, entryCode)
    } catch (e) {
      if (!this._ownsForm(seq, entryCode)) return
      // 链接不存在/停用/过期后端以 404/410 返回时按失效处理，不暴露商品信息
      if (e && (e.statusCode === 404 || e.statusCode === 410)) this.setData({ loading: false, invalid: true, link: null })
      else this.setData({ loading: false, error: (e && e.message) || '加载失败，请重试' })
    }
  },
  async loadAddresses(seq, code) {
    if (seq === undefined) { seq = this._entrySeq || 0; code = this.data.code }
    try {
      const result = payload(await getAddresses())
      if (!this._ownsForm(seq, code)) return
      const addresses = Array.isArray(result) ? result : (result.items || [])
      if (this._addressChosen) {
        this.setData({ addresses })
        return
      }
      const preferred = addresses.find(a => a.isDefault) || addresses[0]
      this.setData({ addresses, selectedAddressId: preferred ? preferred.id : null, manualVisible: !addresses.length })
    } catch (_) {
      if (this._ownsForm(seq, code) && !this._addressChosen) this.setData({ addresses: [], manualVisible: true })
    }
  },
  inputAmount(e) {
    const amount = String(e.detail.value || '').slice(0, 12)
    this.setData({ amount, amountText: validateAmount(amount).amount || '' })
  },
  inputQuantity(e) {
    if (this.data.submitting || !this.data.link) return
    const raw = e.detail.value
    if (raw === '') { this.setData({ quantity: null }); return '' }
    if (!/^[0-9]{1,3}$/.test(raw)) return String(this.data.quantity || '')
    return this.changeQuantity(e)
  },
  changeQuantity(e) {
    if (this.data.submitting || !this.data.link) return
    const delta = e.currentTarget?.dataset?.delta
    const value = delta != null ? (this.data.quantity || 1) + Number(delta) : Number(e.detail.value)
    const limit = this.data.link.maxQuantity || 1
    const quantity = Number.isInteger(value) ? Math.min(limit, Math.max(1, value)) : this.data.quantity
    this.setData({ quantity })
    return String(quantity)
  },
  toggleAddresses() { this.setData({ addressExpanded: !this.data.addressExpanded }) },
  newOrder() {
    const order = this.data.displayOrder
    if (!order || !['PENDING_REVIEW','PAID','REJECTED','CANCELLED','EXPIRED'].includes(order.status)
        || this.data.paying || this.data.submitting || this.data.verifyOrderId) return
    const seq = this._entrySeq, code = this.data.code
    wx.showModal({
      title: '再下一单', content: '将新建一笔独立订单，原订单仍可在我的订单查看。',
      success: r => {
        if (r.confirm && this._ownsForm(seq, code) && !this.data.paying && !this.data.verifyOrderId)
          this.load(code)
      },
    })
  },
  openShareDetail() {
    const id = this.data.displayOrder?.id
    if (!id || this.data.paying || this.data.verifyOrderId) return
    this._refreshOnReturn = true
    wx.navigateTo({ url: '/pages/share-detail/index?id=' + encodeURIComponent(id) })
  },
  inputRemark(e) { this.setData({ remark: e.detail.value }) },
  selectVariant(e) {
    const option = this.data.link.variants.find(v => String(v.skuId) === String(e.currentTarget.dataset.id))
    if (option && option.available) this.setData({ selectedSkuId: option.skuId })
  },
  inputManual(e) {
    this._addressChosen = true
    const field = e.currentTarget.dataset.field
    this.setData({ ['manual.' + field]: e.detail.value, addressSource: this.data.addressSource === 'WECHAT_IMPORT' ? 'WECHAT_IMPORT' : 'MANUAL' })
  },
  selectAddress(e) { this._addressChosen = true; this.setData({ selectedAddressId: e.currentTarget.dataset.id, addressExpanded: false, addressSource: 'EXISTING', manualVisible: false }) },
  showManual() { this._addressChosen = true; this.setData({ manualVisible: true, addressSource: 'MANUAL' }) },
  importWechatAddress() {
    if (this._importingAddress) return
    if (typeof wx.chooseAddress !== 'function') { wx.showToast({ title: '当前微信版本不支持导入，请手动填写', icon: 'none' }); return }
    this._importingAddress = true
    const seq = this._entrySeq || 0, code = this.data.code
    const done = () => { if (this._isCurrent(seq, code)) this._importingAddress = false }
    const choose = () => { if (!this._ownsForm(seq, code)) { done(); return } wx.chooseAddress({
      success: r => {
        done()
        if (!this._ownsForm(seq, code)) return
        this._addressChosen = true
        this.setData({
          manualVisible: true, addressSource: 'WECHAT_IMPORT',
          manual: {
            recipientName: r.userName || '', phone: r.telNumber || '', province: r.provinceName || '',
            city: r.cityName || '', district: r.countyName || '', detailAddress: r.detailInfo || '', postalCode: r.postalCode || '',
          },
        })
      },
      // 取消选择或导入失败都不覆盖原地址；旧入口的回调不触碰新页面
      fail: () => { done(); if (this._ownsForm(seq, code)) wx.showToast({ title: '未导入地址，可手动填写', icon: 'none' }) },
    }) }
    if (typeof wx.requirePrivacyAuthorize === 'function') {
      wx.requirePrivacyAuthorize({
        success: choose,
        // 拒绝隐私授权立即停止，绝不拉起 chooseAddress，也不改动已有地址
        fail: () => { done(); if (this._ownsForm(seq, code)) wx.showToast({ title: '未同意隐私协议，可手动填写', icon: 'none' }) },
      })
    } else choose()
  },
  validateManual() {
    const m = this.data.manual
    if (!m.recipientName.trim()) return '请填写收货人'
    if (!/^[0-9+() -]{6,24}$/.test(m.phone.trim())) return '请填写正确的联系电话'
    if (!m.province.trim() || !m.city.trim() || !m.district.trim()) return '请填写省 / 市 / 区'
    if (!m.detailAddress.trim()) return '请填写详细地址'
    return ''
  },
  async submit() {
    if (this.data.submitting || this.data.verifyOrderId || this.data.displayOrder || !this.data.link) return
    const seq = this._entrySeq || 0, code = this.data.code
    if (!this._ownsForm(seq, code)) return
    const checked = validateAmount(this.data.amount)
    const variant = this.data.link.variants.find(v => v.available && v.skuId === this.data.selectedSkuId)
    if (!variant) { wx.showToast({ title: '请选择可购买的规格', icon: 'none' }); return }
    if (!checked.ok) { wx.showToast({ title: checked.message, icon: 'none' }); return }
    const quantity = this.data.quantity
    if (!Number.isInteger(quantity) || quantity < 1 || quantity > (this.data.link.maxQuantity || 1)) {
      wx.showToast({ title: '请核对购买数量', icon: 'none' }); return
    }
    const useManual = this.data.manualVisible
    if (!useManual && !this.data.selectedAddressId) {
      wx.showToast({ title: '请先选择收货地址', icon: 'none' }); return
    }
    if (useManual) {
      const message = this.validateManual()
      if (message) { wx.showToast({ title: message, icon: 'none' }); return }
    }
    const address = useManual ? { ...this.data.manual }
      : this.data.addresses.find(a => a.id === this.data.selectedAddressId)
    const remark = this.data.remark.trim()
    const addressSource = this.data.addressSource
    const productName = this.data.link.productName
    this.setData({ submitting: true })
    try {
      if (!address) throw new Error('请选择收货地址')
      const confirmed = await new Promise(resolve => wx.showModal({
        title: '确认分享单',
        content: [productName, variant.label + ' × ' + quantity, '整单预付 ¥' + checked.amount + '，审核后多退少补',
          address.recipientName + ' ' + address.phone,
          address.province + address.city + address.district + address.detailAddress,
          useManual ? '提交后将保存到地址簿' : ''].filter(Boolean).join('\n'),
        confirmText: '确认支付', success: r => resolve(r.confirm), fail: () => resolve(false),
      }))
      // A confirmation for the old entry must never submit to the new link.
      if (!confirmed || !this._ownsForm(seq, code)) return
      await this.ensureLogin()
      if (!this._ownsForm(seq, code)) return
      // 后端契约：地址字段平铺（recipientName/detailAddress 等现有风格），
      // 已有地址同时提交确认快照，服务端在行锁内比对。
      // idempotencyKey 必填，同一次提交重试时复用，重新打开链接后使用新键。
      if (!this._idempotencyKey) this._idempotencyKey = 'share-' + Date.now() + '-' + Math.random().toString(36).slice(2, 10)
      const body = {
        shareCode: code,
        amount: checked.amount, quantity,
        skuId: variant.skuId,
        remark,
        idempotencyKey: this._idempotencyKey,
      }
      if (useManual) Object.assign(body, { ...address, addressSource: addressSource === 'WECHAT_IMPORT' ? 'WECHAT_IMPORT' : 'MANUAL' })
      else {
        body.addressId = address.id
        for (const field of Object.keys(emptyManual())) body[field] = address[field] || ''
      }
      const result = payload(await createShareOrder(body))
      if (!this._ownsForm(seq, code)) return
      const order = shareOrderView(result.order || result)
      this._idempotencyKey = null
      this.setData({ submittedOrder: result.duplicate ? null : order, displayOrder: order })
      if (!order || order.quantity !== quantity) {
        this.setData({ verifyOrderId: order?.id || null, verifyError: '返回数量与确认不符，请在我的订单核对，勿重复付款' })
        return
      }
      if (result.duplicate) {
        wx.showToast({ title: '已返回原单，请核对后操作', icon: 'none' })
        return
      }
      if (order.canPay && order.amountDueText === checked.amount) await this.pay(seq, code)
    } catch (e) {
      if (!this._isCurrent(seq, code)) return
      if (e && e.authExpired && !getAccessToken()) {
        // Expiry also changes the epoch. Clear the draft, but keep the
        // explicit login prompt without replaying the interrupted write.
        this._ownsForm(seq, code)
        const promptSeq = this._entrySeq
        wx.showModal({
          title: '登录状态已失效',
          content: '提交未自动重试。请重新登录后核对订单状态，再决定是否再次提交。',
          confirmText: '去登录',
          success: r => {
            if (r.confirm && this._isCurrent(promptSeq, code) && !getAccessToken())
              wx.navigateTo({ url: '/pages/account/index' })
          },
        })
        return
      }
      if (!this._ownsForm(seq, code)) return
      if (e && (e.code === 'SHARE_ADDRESS_CHANGED' || e.code === 'ADDRESS_NOT_FOUND')) {
        this._addressChosen = true
        this.setData({ selectedAddressId: null, addresses: [], addressExpanded: true, manualVisible: false })
        wx.showModal({ title: '请重新选择地址', content: '原地址已变更或删除，核对地址后再提交。', showCancel: false })
        await this.loadAddresses(seq, code)
        return
      }
      if (e && e.code === 'SHARE_ORDER_REQUEST_CONFLICT') this._idempotencyKey = null
      if (e && e.statusCode === 409) {
        // Keep the filled draft (V7-013): only the link/variants are
        // refreshed; amount, address, remark and the idempotency key
        // survive so the user can adjust and resubmit safely.
        wx.showToast({ title: e.message || '订单状态已变化，已刷新规格，请核对后重新提交', icon: 'none', duration: 2500 })
        await this.refreshLinkPreservingDraft(seq, code)
      }
      else wx.showToast({ title: (e && e.message) || '提交失败，请重试', icon: 'none', duration: 2500 })
    } finally { if (this._ownsForm(seq, code)) this.setData({ submitting: false }) }
  },
  async refreshLinkPreservingDraft(seq, code) {
    try {
      const link = linkView(payload(await getShareLink(code)))
      if (!this._ownsForm(seq, code)) return
      if (!link || !link.valid) { this.setData({ loading: false, invalid: true, link: null }); return }
      const keepSku = link.variants.some(v => v.available && v.skuId === this.data.selectedSkuId)
      this.setData({ link, loading: false, selectedSkuId: keepSku ? this.data.selectedSkuId : null })
      if (!keepSku) wx.showToast({ title: '原规格已不可购买，请重新选择规格', icon: 'none', duration: 2500 })
    } catch (_) {
      if (this._ownsForm(seq, code)) wx.showToast({ title: '刷新规格失败，已保留填写内容，请稍后重试', icon: 'none', duration: 2500 })
    }
  },
  async pay(seq, code) {
    const order = this.data.displayOrder
    if (!order || !order.canPay || this.data.paying || this.data.verifyOrderId) return
    if (seq === undefined) { seq = this._entrySeq || 0; code = this.data.code }
    if (!this._ownsForm(seq, code)) return
    this.setData({ paying: true })
    try {
      const status = await payShareOrder(order.id, order.amountDueText, order.status, () => this._ownsForm(seq, code))
      if (this._ownsForm(seq, code)) wx.showToast({ title: paymentMessage(status), icon: 'none', duration: 2500 })
    } catch (e) {
      if (this._ownsForm(seq, code)) wx.showToast({ title: e.message || '请先核实订单状态', icon: 'none', duration: 2500 })
    }
    if (!this._ownsForm(seq, code)) return
    try {
      const latest = payload(await getShareOrder(order.id))
      if (String(latest.id) !== String(order.id) || (latest.quantity ?? 1) !== this.data.quantity) throw new Error('订单响应不匹配')
      if (!this._ownsForm(seq, code)) return
      this.setData({ displayOrder: shareOrderView(latest), verifyOrderId: null, verifyError: '' })
    } catch (_) {
      if (!this._ownsForm(seq, code)) return
      // Payment result unknown: keep this order id and only re-query it.
      // Never fall back to the link form, which invites a second order
      // and a second payment for the same purchase.
      this.setData({ verifyOrderId: order.id, error: '',
        verifyError: '订单状态待核实，请勿重新下单或再次支付' })
    } finally {
      if (this._ownsForm(seq, code)) this.setData({ paying: false })
    }
  },
  async retryVerify() {
    const id = this.data.verifyOrderId
    if (!id || this.data.verifying) return
    const seq = this._entrySeq || 0, code = this.data.code
    if (!this._ownsForm(seq, code)) return
    this.setData({ verifying: true })
    try {
      await this.ensureLogin()
      if (!this._ownsForm(seq, code)) return
      const latest = payload(await getShareOrder(id))
      if (String(latest.id) !== String(id) || (latest.quantity ?? 1) !== this.data.quantity) throw new Error('订单响应不匹配')
      if (!this._ownsForm(seq, code)) return
      this.setData({ displayOrder: shareOrderView(latest), verifyOrderId: null, verifyError: '' })
    } catch (_) {
      if (this._ownsForm(seq, code)) this.setData({ verifyError: '订单状态待核实，请勿重新下单或再次支付' })
    } finally { if (this._ownsForm(seq, code)) this.setData({ verifying: false }) }
  },
  continuePay() { return this.pay() },
  goMyShareOrders() { this._refreshOnReturn = true; wx.navigateTo({ url: '/pages/orders/index' }) },
  copyMerchantWechat() { if (this.data.merchantWechatId) wx.setClipboardData({ data: this.data.merchantWechatId }) },
  onShareAppMessage() {
    const link = this.data.link
    return {
      title: (link && link.productName) || '商品分享',
      path: '/pages/share-order/index?code=' + encodeURIComponent(this.data.code),
      imageUrl: (link && link.coverImageUrl) || '',
    }
  },
})
