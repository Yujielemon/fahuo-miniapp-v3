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
    amount: '', selectedSkuId: null, remark: '',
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
    this._idempotencyKey = null
    this._importingAddress = false
    this.setData({ code, loading: true, invalid: false, error: '',
      submitting: false, paying: false, verifying: false,
      verifyOrderId: null, verifyError: '', link: null,
      submittedOrder: null, displayOrder: null, selectedSkuId: null,
      amount: '', remark: '', manual: emptyManual(), manualVisible: false,
      addresses: [], selectedAddressId: null, addressSource: 'EXISTING' })
    return seq
  },
  _isCurrent(seq, code) {
    return seq === (this._entrySeq || 0) && (code === undefined || code === this.data.code)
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
      // Returning from my orders must not clear an unverified payment.
      if (this.data.verifyOrderId) return this.retryVerify()
      return this.load()
    }
  },
  onHide() { this._hidden = true },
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
      if (!this._isCurrent(seq, entryCode)) return
      if (!link || !link.valid) { this.setData({ loading: false, invalid: true, link: null }); return }
      this.setData({ link, loading: false })
      await this.loadAddresses(seq, entryCode)
    } catch (e) {
      if (!this._isCurrent(seq, entryCode)) return
      // 链接不存在/停用/过期后端以 404/410 返回时按失效处理，不暴露商品信息
      if (e && (e.statusCode === 404 || e.statusCode === 410)) this.setData({ loading: false, invalid: true, link: null })
      else this.setData({ loading: false, error: (e && e.message) || '加载失败，请重试' })
    }
  },
  async loadAddresses(seq, code) {
    if (seq === undefined) { seq = this._entrySeq || 0; code = this.data.code }
    try {
      const result = payload(await getAddresses())
      if (!this._isCurrent(seq, code)) return
      const addresses = Array.isArray(result) ? result : (result.items || [])
      const preferred = addresses.find(a => a.isDefault) || addresses[0]
      this.setData({ addresses, selectedAddressId: preferred ? preferred.id : null, manualVisible: !addresses.length })
    } catch (_) {
      if (this._isCurrent(seq, code)) this.setData({ addresses: [], manualVisible: true })
    }
  },
  inputAmount(e) { this.setData({ amount: String(e.detail.value || '').slice(0, 12) }) },
  inputRemark(e) { this.setData({ remark: e.detail.value }) },
  selectVariant(e) {
    const option = this.data.link.variants.find(v => String(v.skuId) === String(e.currentTarget.dataset.id))
    if (option && option.available) this.setData({ selectedSkuId: option.skuId })
  },
  inputManual(e) {
    const field = e.currentTarget.dataset.field
    this.setData({ ['manual.' + field]: e.detail.value, addressSource: this.data.addressSource === 'WECHAT_IMPORT' ? 'WECHAT_IMPORT' : 'MANUAL' })
  },
  selectAddress(e) { this.setData({ selectedAddressId: e.currentTarget.dataset.id, addressSource: 'EXISTING', manualVisible: false }) },
  showManual() { this.setData({ manualVisible: true, addressSource: 'MANUAL' }) },
  importWechatAddress() {
    if (this._importingAddress) return
    if (typeof wx.chooseAddress !== 'function') { wx.showToast({ title: '当前微信版本不支持导入，请手动填写', icon: 'none' }); return }
    this._importingAddress = true
    const done = () => { this._importingAddress = false }
    const seq = this._entrySeq || 0, code = this.data.code
    const choose = () => { if (!this._isCurrent(seq, code)) { done(); return } wx.chooseAddress({
      success: r => { done(); if (this._isCurrent(seq, code)) this.setData({
        manualVisible: true, addressSource: 'WECHAT_IMPORT',
        manual: {
          recipientName: r.userName || '', phone: r.telNumber || '', province: r.provinceName || '',
          city: r.cityName || '', district: r.countyName || '', detailAddress: r.detailInfo || '', postalCode: r.postalCode || '',
        },
      }) },
      // 取消选择或导入失败都不覆盖原地址；旧入口的回调不触碰新页面
      fail: () => { done(); if (this._isCurrent(seq, code)) wx.showToast({ title: '未导入地址，可手动填写', icon: 'none' }) },
    }) }
    if (typeof wx.requirePrivacyAuthorize === 'function') {
      wx.requirePrivacyAuthorize({
        success: choose,
        // 拒绝隐私授权立即停止，绝不拉起 chooseAddress，也不改动已有地址
        fail: () => { done(); if (this._isCurrent(seq, code)) wx.showToast({ title: '未同意隐私协议，可手动填写', icon: 'none' }) },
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
    if (this.data.submitting || this.data.verifyOrderId) return
    const seq = this._entrySeq || 0, code = this.data.code
    const checked = validateAmount(this.data.amount)
    const variant = this.data.link.variants.find(v => v.available && v.skuId === this.data.selectedSkuId)
    if (!variant) { wx.showToast({ title: '请选择可购买的规格', icon: 'none' }); return }
    if (!checked.ok) { wx.showToast({ title: checked.message, icon: 'none' }); return }
    const useManual = this.data.manualVisible || !this.data.selectedAddressId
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
        content: [productName, variant.label + ' × 1', '预付 ¥' + checked.amount + '，审核后多退少补',
          address.recipientName + ' ' + address.phone,
          address.province + address.city + address.district + address.detailAddress].join('\n'),
        confirmText: '确认支付', success: r => resolve(r.confirm), fail: () => resolve(false),
      }))
      // A confirmation for the old entry must never submit to the new link.
      if (!confirmed || !this._isCurrent(seq, code)) return
      await this.ensureLogin()
      if (!this._isCurrent(seq, code)) return
      this._formEpoch = getSessionEpoch()
      // 后端契约：地址字段平铺（recipientName/detailAddress 等现有风格），
      // addressSource 仅 WECHAT_IMPORT/MANUAL，已有地址只传 addressId；
      // idempotencyKey 必填，同一次提交重试时复用，重新打开链接后使用新键。
      if (!this._idempotencyKey) this._idempotencyKey = 'share-' + Date.now() + '-' + Math.random().toString(36).slice(2, 10)
      const body = {
        shareCode: code,
        amount: checked.amount,
        skuId: variant.skuId,
        remark,
        idempotencyKey: this._idempotencyKey,
      }
      if (useManual) Object.assign(body, { ...address, addressSource: addressSource === 'WECHAT_IMPORT' ? 'WECHAT_IMPORT' : 'MANUAL' })
      else body.addressId = address.id
      const result = payload(await createShareOrder(body))
      if (!this._isCurrent(seq, code)) return
      const order = shareOrderView(result.order || result)
      this._idempotencyKey = null
      this.setData({ submittedOrder: result.duplicate ? null : order, displayOrder: order })
      if (result.duplicate) {
        wx.showToast({ title: '已返回原单，请核对后操作', icon: 'none' })
        return
      }
      if (order && order.canPay && order.amountDueText === checked.amount) await this.pay(seq, code)
    } catch (e) {
      if (!this._isCurrent(seq, code)) return
      // 同幂等键参数已变：作废旧键，下次提交生成新键，避免一直撞冲突
      if (e && e.code === 'SHARE_ORDER_REQUEST_CONFLICT') this._idempotencyKey = null
      if (e && e.authExpired) {
        // Create was not replayed. Explicit re-login entry; afterwards the
        // user checks existing orders before deciding to submit again
        // (the idempotency key is kept, so a deliberate resubmit is safe).
        wx.showModal({
          title: '登录状态已失效',
          content: '提交未自动重试。请重新登录后核对订单状态，再决定是否再次提交。',
          confirmText: '去登录',
          success: r => { if (r.confirm) wx.navigateTo({ url: '/pages/account/index' }) },
        })
      }
      else if (e && e.statusCode === 409) {
        // Keep the filled draft (V7-013): only the link/variants are
        // refreshed; amount, address, remark and the idempotency key
        // survive so the user can adjust and resubmit safely.
        wx.showToast({ title: e.message || '订单状态已变化，已刷新规格，请核对后重新提交', icon: 'none', duration: 2500 })
        await this.refreshLinkPreservingDraft(seq, code)
      }
      else wx.showToast({ title: (e && e.message) || '提交失败，请重试', icon: 'none', duration: 2500 })
    } finally { if (this._isCurrent(seq, code)) this.setData({ submitting: false }) }
  },
  async refreshLinkPreservingDraft(seq, code) {
    try {
      const link = linkView(payload(await getShareLink(code)))
      if (!this._isCurrent(seq, code)) return
      if (!link || !link.valid) { this.setData({ loading: false, invalid: true, link: null }); return }
      const keepSku = link.variants.some(v => v.available && v.skuId === this.data.selectedSkuId)
      this.setData({ link, loading: false, selectedSkuId: keepSku ? this.data.selectedSkuId : null })
      if (!keepSku) wx.showToast({ title: '原规格已不可购买，请重新选择规格', icon: 'none', duration: 2500 })
    } catch (_) {
      if (this._isCurrent(seq, code)) wx.showToast({ title: '刷新规格失败，已保留填写内容，请稍后重试', icon: 'none', duration: 2500 })
    }
  },
  async pay(seq, code) {
    const order = this.data.displayOrder
    if (!order || !order.canPay || this.data.paying || this.data.verifyOrderId) return
    if (seq === undefined) { seq = this._entrySeq || 0; code = this.data.code }
    this.setData({ paying: true })
    try {
      const status = await payShareOrder(order.id, order.amountDueText, order.status, () => this._isCurrent(seq, code))
      if (this._isCurrent(seq, code)) wx.showToast({ title: paymentMessage(status), icon: 'none', duration: 2500 })
    } catch (e) {
      if (this._isCurrent(seq, code)) wx.showToast({ title: e.message || '请先核实订单状态', icon: 'none', duration: 2500 })
    }
    if (!this._isCurrent(seq, code)) return
    try {
      const latest = payload(await getShareOrder(order.id))
      if (!this._isCurrent(seq, code)) return
      this.setData({ displayOrder: shareOrderView(latest), verifyOrderId: null, verifyError: '' })
    } catch (_) {
      if (!this._isCurrent(seq, code)) return
      // Payment result unknown: keep this order id and only re-query it.
      // Never fall back to the link form, which invites a second order
      // and a second payment for the same purchase.
      this.setData({ verifyOrderId: order.id, error: '',
        verifyError: '订单状态待核实，请勿重新下单或再次支付' })
    } finally {
      if (this._isCurrent(seq, code)) this.setData({ paying: false })
    }
  },
  async retryVerify() {
    const id = this.data.verifyOrderId
    if (!id || this.data.verifying) return
    const seq = this._entrySeq || 0, code = this.data.code
    this.setData({ verifying: true })
    try {
      await this.ensureLogin()
      if (!this._isCurrent(seq, code)) return
      this._formEpoch = getSessionEpoch()
      const latest = payload(await getShareOrder(id))
      if (!this._isCurrent(seq, code)) return
      this.setData({ displayOrder: shareOrderView(latest), verifyOrderId: null, verifyError: '' })
    } catch (_) {
      if (this._isCurrent(seq, code)) this.setData({ verifyError: '订单状态待核实，请勿重新下单或再次支付' })
    } finally { if (this._isCurrent(seq, code)) this.setData({ verifying: false }) }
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
