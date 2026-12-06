const {
  getAddresses,
  createAddress,
  updateAddress,
  setDefaultAddress,
  deleteAddress
} = require('../../api/address')
const { getAccessToken } = require('../../utils/request')

function emptyForm() {
  return {
    recipientName: '',
    phone: '',
    province: '',
    city: '',
    district: '',
    detailAddress: '',
    postalCode: '',
    isDefault: false
  }
}

Page({
  data: {
    loading: true,
    saving: false,
    error: '',
    addresses: [],
    formVisible: false,
    editingId: null,
    form: emptyForm()
  },

  onShow() {
    this.loadAddresses()
  },

  onPullDownRefresh() {
    this.loadAddresses().finally(() => wx.stopPullDownRefresh())
  },

  async loadAddresses() {
    if (!getAccessToken()) {
      this.setData({ loading: false, error: '请先微信登录后管理收货地址' })
      return
    }
    this.setData({ loading: true, error: '' })
    try {
      const response = await getAddresses()
      if (!response || response.code !== 'SUCCESS') {
        throw new Error((response && response.message) || '收货地址读取失败')
      }
      this.setData({ addresses: response.data || [], loading: false })
    } catch (error) {
      this.setData({
        loading: false,
        error: error.message || '收货地址读取失败，请稍后重试'
      })
    }
  },

  showCreateForm() {
    this.setData({
      formVisible: true,
      editingId: null,
      form: emptyForm(),
      error: ''
    })
  },

  editAddress(event) {
    const id = Number(event.currentTarget.dataset.id)
    const address = this.data.addresses.find((item) => Number(item.id) === id)
    if (!address) return
    this.setData({
      formVisible: true,
      editingId: id,
      form: {
        recipientName: address.recipientName || '',
        phone: address.phone || '',
        province: address.province || '',
        city: address.city || '',
        district: address.district || '',
        detailAddress: address.detailAddress || '',
        postalCode: address.postalCode || '',
        isDefault: Boolean(address.isDefault)
      },
      error: ''
    })
  },

  inputField(event) {
    const field = event.currentTarget.dataset.field
    const form = { ...this.data.form, [field]: event.detail.value }
    this.setData({ form })
  },

  toggleDefault(event) {
    this.setData({
      form: { ...this.data.form, isDefault: Boolean(event.detail.value) }
    })
  },

  cancelForm() {
    this.setData({ formVisible: false, editingId: null, form: emptyForm() })
  },

  validateForm(form) {
    const required = [
      ['recipientName', '请填写收货人'],
      ['phone', '请填写联系电话'],
      ['province', '请填写省份'],
      ['city', '请填写城市'],
      ['district', '请填写区县'],
      ['detailAddress', '请填写详细地址']
    ]
    for (const [field, message] of required) {
      if (!String(form[field] || '').trim()) return message
    }
    if (!/^[0-9+() -]{6,24}$/.test(form.phone)) return '联系电话格式不正确'
    return ''
  },

  async saveAddress() {
    if (this.data.saving) return
    const form = this.data.form
    const validation = this.validateForm(form)
    if (validation) {
      wx.showToast({ title: validation, icon: 'none' })
      return
    }
    this.setData({ saving: true, error: '' })
    try {
      const response = this.data.editingId
        ? await updateAddress(this.data.editingId, form)
        : await createAddress(form)
      if (!response || response.code !== 'SUCCESS') {
        throw new Error((response && response.message) || '保存收货地址失败')
      }
      this.setData({ saving: false, formVisible: false, editingId: null, form: emptyForm() })
      await this.loadAddresses()
      wx.showToast({ title: '地址已保存', icon: 'success' })
    } catch (error) {
      this.setData({
        saving: false,
        error: error.message || '保存收货地址失败'
      })
    }
  },

  async makeDefault(event) {
    const id = Number(event.currentTarget.dataset.id)
    try {
      const response = await setDefaultAddress(id)
      if (!response || response.code !== 'SUCCESS') {
        throw new Error((response && response.message) || '设置默认地址失败')
      }
      await this.loadAddresses()
    } catch (error) {
      this.setData({ error: error.message || '设置默认地址失败' })
    }
  },

  removeAddress(event) {
    const id = Number(event.currentTarget.dataset.id)
    wx.showModal({
      title: '删除收货地址',
      content: '确定删除这条收货地址吗？',
      confirmText: '删除',
      confirmColor: '#c64d42',
      success: async (result) => {
        if (!result.confirm) return
        try {
          const response = await deleteAddress(id)
          if (!response || response.code !== 'SUCCESS') {
            throw new Error((response && response.message) || '删除收货地址失败')
          }
          await this.loadAddresses()
        } catch (error) {
          this.setData({ error: error.message || '删除收货地址失败' })
        }
      }
    })
  }
})
