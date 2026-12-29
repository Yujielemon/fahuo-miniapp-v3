const { getShareLink, createShareOrder, listMyShareOrders } = require('../../api/share-order')
const { getAddresses } = require('../../api/address')
const { loginWithWechatCode } = require('../../api/auth')
const { getAccessToken, storeAuthSession } = require('../../utils/request')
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
    link: null, existingOrder: null, submittedOrder: null, displayOrder: null,
    amount: '', selectedSkuId: null, remark: '',
    addresses: [], selectedAddressId: null, addressSource: 'EXISTING',
    manual: emptyManual(), manualVisible: false,
    merchantWechatId: env.merchantWechatId || '',
  },
  onLoad(options) {
    this.setData({ code: (options && options.code) || '' })
    return this.load()
  },
  onShow() {
    if (this._refreshOnReturn) { this._refreshOnReturn = false; this.load() }
    this._hidden = false
  },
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
      if (this.data.displayOrder && !link.existingOrder) this._idempotencyKey = null
      this.setData({ link, existingOrder: link.existingOrder, displayOrder: link.existingOrder,
        submittedOrder: null, selectedSkuId: null, loading: false })
      if (!link.existingOrder) await this.loadAddresses()
    } catch (e) {
      // 链接不存在/停用/过期后端以 404/410 返回时按失效处理，不暴露商品信息
      if (e && (e.statusCode === 404 || e.statusCode === 410)) this.setData({ loading: false, invalid: true })
      else this.setData({ loading: false, error: (e && e.message) || '加载失败，请重试' })
    }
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
    const choose = () => wx.chooseAddress({
      success: r => { done(); this.setData({
        manualVisible: true, addressSource: 'WECHAT_IMPORT',
        manual: {
          recipientName: r.userName || '', phone: r.telNumber || '', province: r.provinceName || '',
          city: r.cityName || '', district: r.countyName || '', detailAddress: r.detailInfo || '', postalCode: r.postalCode || '',
        },
      }) },
      // 取消选择或导入失败都不覆盖原地址
      fail: () => { done(); wx.showToast({ title: '未导入地址，可手动填写', icon: 'none' }) },
    })
    if (typeof wx.requirePrivacyAuthorize === 'function') {
      wx.requirePrivacyAuthorize({
        success: choose,
        // 拒绝隐私授权立即停止，绝不拉起 chooseAddress，也不改动已有地址
        fail: () => { done(); wx.showToast({ title: '未同意隐私协议，可手动填写', icon: 'none' }) },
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
    if (this.data.submitting) return
    const checked = validateAmount(this.data.amount)
    const variant = this.data.link.variants.find(v => v.available && v.skuId === this.data.selectedSkuId)
    if (!variant) { wx.showToast({ title: '请选择可购买的规格', icon: 'none' }); return }
    if (!checked.ok) { wx.showToast({ title: checked.message, icon: 'none' }); return }
    const useManual = this.data.manualVisible || !this.data.selectedAddressId
    if (useManual) {
      const message = this.validateManual()
      if (message) { wx.showToast({ title: message, icon: 'none' }); return }
    }
    this.setData({ submitting: true })
    try {
      const address = useManual ? this.data.manual : this.data.addresses.find(a => a.id === this.data.selectedAddressId)
      if (!address) throw new Error('请选择收货地址')
      const confirmed = await new Promise(resolve => wx.showModal({
        title: '确认分享单',
        content: [this.data.link.productName, variant.label + ' × 1', '预付 ¥' + checked.amount + '，审核后多退少补',
          address.recipientName + ' ' + address.phone,
          address.province + address.city + address.district + address.detailAddress].join('\n'),
        confirmText: '确认支付', success: r => resolve(r.confirm), fail: () => resolve(false),
      }))
      if (!confirmed) return
      await this.ensureLogin()
      // 后端契约：地址字段平铺（recipientName/detailAddress 等现有风格），
      // addressSource 仅 WECHAT_IMPORT/MANUAL，已有地址只传 addressId；
      // idempotencyKey 必填，同链接已有活单时后端返回 duplicate=true 的原单。
      if (!this._idempotencyKey) this._idempotencyKey = 'share-' + Date.now() + '-' + Math.random().toString(36).slice(2, 10)
      const body = {
        shareCode: this.data.code,
        amount: checked.amount,
        skuId: variant.skuId,
        remark: this.data.remark.trim(),
        idempotencyKey: this._idempotencyKey,
      }
      if (useManual) Object.assign(body, { ...this.data.manual, addressSource: this.data.addressSource === 'WECHAT_IMPORT' ? 'WECHAT_IMPORT' : 'MANUAL' })
      else body.addressId = this.data.selectedAddressId
      const result = payload(await createShareOrder(body))
      const order = shareOrderView(result.order || result)
      this.setData({ submittedOrder: result.duplicate ? null : order, existingOrder: order, displayOrder: order })
      if (result.duplicate) {
        wx.showToast({ title: '已返回原单，请核对后操作', icon: 'none' })
        return
      }
      if (order && order.canPay && order.amountDueText === checked.amount) await this.pay()
    } catch (e) {
      // 同幂等键参数已变：作废旧键，下次提交生成新键，避免一直撞冲突
      if (e && e.code === 'SHARE_ORDER_REQUEST_CONFLICT') this._idempotencyKey = null
      if (e && e.statusCode === 409) { wx.showToast({ title: e.message || '订单状态已变化，请刷新', icon: 'none' }); await this.load() }
      else wx.showToast({ title: (e && e.message) || '提交失败，请重试', icon: 'none', duration: 2500 })
    } finally { this.setData({ submitting: false }) }
  },
  async pay() {
    const order = this.data.displayOrder
    if (!order || !order.canPay || this.data.paying) return
    this.setData({ paying: true })
    try {
      const status = await payShareOrder(order.id, order.amountDueText, order.status)
      wx.showToast({ title: paymentMessage(status), icon: 'none', duration: 2500 })
    } catch (e) {
      wx.showToast({ title: e.message || '请先核实订单状态', icon: 'none', duration: 2500 })
    } finally {
      try {
        const rows = payload(await listMyShareOrders())
        const latest = Array.isArray(rows)
          ? rows.find(row => row && String(row.id) === String(order.id)) : null
        if (latest) this.setData({ displayOrder: shareOrderView(latest) })
        else await this.load()
      } catch (_) {
        this.setData({ error: '订单状态待核实，请刷新后再操作' })
      }
      this.setData({ paying: false })
    }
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
