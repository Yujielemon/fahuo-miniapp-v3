const { getShareLink, createShareOrder, listMyShareOrders } = require('../../api/share-order')
const { getAddresses } = require('../../api/address')
const { loginWithWechatCode } = require('../../api/auth')
const { getAccessToken, storeAuthSession } = require('../../utils/request')
const { payload } = require('../../utils/catalog')
const { validateAmount, linkView, shareOrderView } = require('../../utils/share-order')
const { payShareOrder } = require('../../utils/share-payment')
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
    link: null, existingOrder: null, submittedOrder: null, displayOrder: null,
    amount: '', requestedColor: '', requestedSize: '', remark: '',
    addresses: [], selectedAddressId: null, addressSource: 'EXISTING',
    manual: emptyManual(), manualVisible: false,
    merchantWechatId: env.merchantWechatId || '',
  },
  onLoad(options) {
    this.setData({ code: (options && options.code) || '' })
    return this.load()
  },
  onShow() { this._hidden = false },
  onHide() { this._hidden = true },
  async ensureLogin() {
    if (getAccessToken()) return
    const session = payload(await loginWithWechatCode(await loginCode()))
    storeAuthSession(session)
  },
  async load() {
    if (!this.data.code) { this.setData({ loading: false, invalid: true }); return }
    this.setData({ loading: true, error: '' })
    try {
      await this.ensureLogin()
      const link = linkView(payload(await getShareLink(this.data.code)))
      if (!link || !link.valid) { this.setData({ loading: false, invalid: true, link: null }); return }
      this.setData({ link, existingOrder: link.existingOrder, displayOrder: link.existingOrder || null, loading: false })
      await Promise.all([this.loadAddresses(), this.loadExisting()])
    } catch (e) {
      // 链接不存在/停用/过期后端以 404/410 返回时按失效处理，不暴露商品信息
      if (e && (e.statusCode === 404 || e.statusCode === 410)) this.setData({ loading: false, invalid: true })
      else this.setData({ loading: false, error: (e && e.message) || '加载失败，请重试' })
    }
  },
  async loadExisting() {
    // 落地接口不回已有单：从我的分享单里找同商品的活单提示原单（Q6）
    try {
      const rows = payload(await listMyShareOrders())
      const live = (Array.isArray(rows) ? rows : []).map(shareOrderView).filter(Boolean)
        .find(o => ['PENDING_PAYMENT', 'PENDING_REVIEW', 'PRICE_CONFIRMING', 'APPROVED'].includes(o.status) && o.productName === this.data.link.productName)
      if (live) this.setData({ existingOrder: live, displayOrder: this.data.submittedOrder || live })
    } catch (_) {}
  },
  async loadAddresses() {
    try {
      const result = payload(await getAddresses())
      const addresses = Array.isArray(result) ? result : (result.items || [])
      const preferred = addresses.find(a => a.isDefault) || addresses[0]
      this.setData({ addresses, selectedAddressId: preferred ? preferred.id : null, manualVisible: !addresses.length })
    } catch (_) { this.setData({ addresses: [], manualVisible: true }) }
  },
  inputAmount(e) { this.setData({ amount: e.detail.value }) },
  inputRemark(e) { this.setData({ remark: e.detail.value }) },
  inputColor(e) { this.setData({ requestedColor: e.detail.value }) },
  inputSize(e) { this.setData({ requestedSize: e.detail.value }) },
  inputManual(e) {
    const field = e.currentTarget.dataset.field
    this.setData({ ['manual.' + field]: e.detail.value, addressSource: this.data.addressSource === 'WECHAT_IMPORT' ? 'WECHAT_IMPORT' : 'MANUAL' })
  },
  selectAddress(e) { this.setData({ selectedAddressId: e.currentTarget.dataset.id, addressSource: 'EXISTING', manualVisible: false }) },
  showManual() { this.setData({ manualVisible: true, addressSource: 'MANUAL' }) },
  importWechatAddress() {
    if (typeof wx.chooseAddress !== 'function') { wx.showToast({ title: '当前微信版本不支持导入，请手动填写', icon: 'none' }); return }
    const choose = () => wx.chooseAddress({
      success: r => this.setData({
        manualVisible: true, addressSource: 'WECHAT_IMPORT',
        manual: {
          recipientName: r.userName || '', phone: r.telNumber || '', province: r.provinceName || '',
          city: r.cityName || '', district: r.countyName || '', detailAddress: r.detailInfo || '', postalCode: r.postalCode || '',
        },
      }),
      fail: () => wx.showToast({ title: '未导入地址，可手动填写', icon: 'none' }),
    })
    if (typeof wx.requirePrivacyAuthorize === 'function') wx.requirePrivacyAuthorize({ success: choose, fail: choose })
    else choose()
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
    if (this.data.submitting) return
    const checked = validateAmount(this.data.amount)
    if (!this.data.requestedColor.trim()) { wx.showToast({ title: '请填写颜色', icon: 'none' }); return }
    if (!this.data.requestedSize.trim()) { wx.showToast({ title: '请填写尺码', icon: 'none' }); return }
    if (!checked.ok) { wx.showToast({ title: checked.message, icon: 'none' }); return }
    const useManual = this.data.manualVisible || !this.data.selectedAddressId
    if (useManual) {
      const message = this.validateManual()
      if (message) { wx.showToast({ title: message, icon: 'none' }); return }
    }
    this.setData({ submitting: true })
    try {
      await this.ensureLogin()
      // 后端契约：地址字段平铺（recipientName/detailAddress 等现有风格），
      // addressSource 仅 WECHAT_IMPORT/MANUAL，已有地址只传 addressId；
      // idempotencyKey 必填，同链接已有活单时后端返回 duplicate=true 的原单。
      if (!this._idempotencyKey) this._idempotencyKey = 'share-' + Date.now() + '-' + Math.random().toString(36).slice(2, 10)
      const body = {
        shareCode: this.data.code,
        amount: checked.amount,
        requestedColor: this.data.requestedColor.trim(),
        requestedSize: this.data.requestedSize.trim(),
        remark: this.data.remark.trim(),
        idempotencyKey: this._idempotencyKey,
      }
      if (useManual) Object.assign(body, { ...this.data.manual, addressSource: this.data.addressSource === 'WECHAT_IMPORT' ? 'WECHAT_IMPORT' : 'MANUAL' })
      else body.addressId = this.data.selectedAddressId
      const result = payload(await createShareOrder(body))
      const order = shareOrderView(result.order || result)
      this.setData({ submittedOrder: order, existingOrder: order, displayOrder: order })
      // 先付款后审核：提交后直接拉起支付，付款成功才进入待审核；
      // 未付/取消保持待付款，可在下方或「我的订单」继续付款。
      if (order && order.canPay) await this.pay(order.id)
      else if (result.duplicate) wx.showToast({ title: '已有进行中的分享单', icon: 'none' })
    } catch (e) {
      if (e && e.statusCode === 409) { wx.showToast({ title: '已有进行中的分享单', icon: 'none' }); await this.load() }
      else wx.showToast({ title: (e && e.message) || '提交失败，请重试', icon: 'none', duration: 2500 })
    } finally { this.setData({ submitting: false }) }
  },
  async pay(id) {
    const orderId = id || (this.data.displayOrder && this.data.displayOrder.id)
    if (!orderId || this.data.paying) return
    this.setData({ paying: true })
    try {
      const status = await payShareOrder(orderId)
      await this.loadExisting()
      const order = this.data.existingOrder
      if (order) this.setData({ submittedOrder: order, displayOrder: order })
      if (status && status.status === 'PENDING_REVIEW')
        wx.showToast({ title: '付款成功，等待商家审核', icon: 'success' })
      else if (status && status.status === 'PAID')
        wx.showToast({ title: '付款成功，等待发货', icon: 'success' })
      else
        wx.showToast({ title: '尚未付款，可继续付款', icon: 'none' })
    } catch (e) {
      wx.showToast({ title: (e && e.message) || '支付未完成，可继续付款', icon: 'none', duration: 2500 })
    } finally { this.setData({ paying: false }) }
  },
  continuePay() { return this.pay() },
  goMyShareOrders() { wx.navigateTo({ url: '/pages/orders/index' }) },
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
