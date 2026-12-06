const { getProduct } = require('../../api/product')
const { quotePrices } = require('../../api/pricing')
const { addCartItem, updateCartSelection } = require('../../api/cart')
const { getAccessToken } = require('../../utils/request')

function uniqueValues(items, key) {
  const values = []
  items.forEach((item) => {
    const value = (item[key] || '').trim()
    if (value && !values.includes(value)) values.push(value)
  })
  return values
}

function sizesForColor(skus, colorName) {
  const matched = colorName
    ? skus.filter((sku) => sku.colorName === colorName)
    : skus
  return uniqueValues(matched, 'sizeName')
}

function findSku(skus, colorName, sizeName) {
  return skus.find((sku) => {
    const colorMatches = !colorName || sku.colorName === colorName
    const sizeMatches = !sizeName || sku.sizeName === sizeName
    return colorMatches && sizeMatches
  }) || null
}

function parseExtraSpecs(raw) {
  if (!raw) return []
  try {
    const value = typeof raw === 'string' ? JSON.parse(raw) : raw
    if (Array.isArray(value)) {
      return value.map((item, index) => ({
        label: item.label || item.name || ('规格' + (index + 1)),
        value: item.value || item.text || ''
      })).filter((item) => item.value !== '')
    }
    if (value && typeof value === 'object') {
      const ignored = ['color', 'colorName', 'size', 'sizeName', '颜色', '尺码']
      return Object.keys(value)
        .filter((key) => !ignored.includes(key))
        .map((key) => ({ label: key, value: String(value[key]) }))
    }
  } catch (error) {
    return []
  }
  return []
}

function buildGallery(product, sku) {
  const urls = []
  if (sku && sku.imageUrl) urls.push(sku.imageUrl)
  if (product && product.coverImage) urls.push(product.coverImage)
  ;((product && product.images) || []).forEach((image) => {
    if (image.imageUrl) urls.push(image.imageUrl)
  })
  return urls.filter((url, index) => urls.indexOf(url) === index)
}

Page({
  data: {
    loading: true,
    error: '',
    product: null,
    productId: '',
    skus: [],
    gallery: [],
    colorOptions: [],
    sizeOptions: [],
    selectedColor: '',
    selectedSize: '',
    selectedSku: null,
    extraSpecs: [],
    quantity: 1,
    livestreamActivityId: '',
    priceLoading: false,
    priceQuote: null,
    priceError: '',
    cartSubmitting: false
  },

  onShow() {
    // Returning from login refreshes the visible quote with the authenticated customer identity.
    if (this.data.selectedSku) {
      this.loadPriceQuote(this.data.selectedSku.id, this.data.quantity)
    }
  },

  onLoad(options) {
    if (!options.id) {
      this.setData({ loading: false, error: '缺少商品编号，无法打开商品详情' })
      return
    }
    const rawActivityId = options.livestreamActivityId || ''
    const activityId = Number(rawActivityId)
    this.setData({
      productId: options.id,
      livestreamActivityId: Number.isSafeInteger(activityId) && activityId > 0 ? String(activityId) : ''
    })
    this._requestedSkuId = options.skuId ? String(options.skuId) : ''
    this.loadProduct(options.id)
  },

  async loadProduct(productId) {
    this._priceQuoteSequence = (this._priceQuoteSequence || 0) + 1
    this.setData({ loading: true, error: '', priceLoading: false, priceQuote: null, priceError: '' })
    try {
      const response = await getProduct(productId)
      if (response.code && response.code !== 'SUCCESS') {
        throw new Error(response.message || '商品详情读取失败')
      }

      const product = response.data || response
      const skus = Array.isArray(product.skus) ? product.skus : []
      const colorOptions = uniqueValues(skus, 'colorName')
      const requested = this._requestedSkuId ? skus.find(s => String(s.id) === this._requestedSkuId) : null
      if (this._requestedSkuId && !requested) {
        this.setData({ loading: false, product: null, skus: [], selectedSku: null, priceQuote: null,
          error: '该规格已停用或不属于此商品，请返回重新搜索编号' })
        return
      }
      const selectedColor = requested ? (requested.colorName || '') : (colorOptions[0] || '')
      const sizeOptions = sizesForColor(skus, selectedColor)
      const selectedSize = requested ? (requested.sizeName || '') : (sizeOptions[0] || '')
      const selectedSku = requested || findSku(skus, selectedColor, selectedSize) || skus[0] || null

      this.setData({
        product,
        skus,
        colorOptions,
        selectedColor,
        sizeOptions,
        selectedSize,
        selectedSku,
        extraSpecs: parseExtraSpecs(selectedSku && selectedSku.specificationJson),
        gallery: buildGallery(product, selectedSku),
        loading: false,
        priceQuote: null,
        priceError: ''
      })
      if (selectedSku) {
        this.loadPriceQuote(selectedSku.id, this.data.quantity)
      }
    } catch (error) {
      this.setData({
        loading: false,
        error: error.message || '商品详情读取失败，请稍后重试'
      })
    }
  },

  selectColor(event) {
    const selectedColor = event.currentTarget.dataset.value
    const sizeOptions = sizesForColor(this.data.skus, selectedColor)
    const selectedSize = sizeOptions.includes(this.data.selectedSize)
      ? this.data.selectedSize
      : (sizeOptions[0] || '')
    const selectedSku = findSku(this.data.skus, selectedColor, selectedSize)

    this.setData({
      selectedColor,
      sizeOptions,
      selectedSize,
      selectedSku,
      extraSpecs: parseExtraSpecs(selectedSku && selectedSku.specificationJson),
      gallery: buildGallery(this.data.product, selectedSku),
      priceQuote: null,
      priceError: ''
    })
    this.loadPriceQuote(selectedSku && selectedSku.id, this.data.quantity)
  },

  selectSize(event) {
    const selectedSize = event.currentTarget.dataset.value
    const selectedSku = findSku(this.data.skus, this.data.selectedColor, selectedSize)
    this.setData({
      selectedSize,
      selectedSku,
      extraSpecs: parseExtraSpecs(selectedSku && selectedSku.specificationJson),
      gallery: buildGallery(this.data.product, selectedSku),
      priceQuote: null,
      priceError: ''
    })
    this.loadPriceQuote(selectedSku && selectedSku.id, this.data.quantity)
  },

  selectSku(event) {
    const skuId = String(event.currentTarget.dataset.id)
    const selectedSku = this.data.skus.find((sku) => String(sku.id) === skuId)
    if (!selectedSku) return

    this.setData({
      selectedSku,
      selectedColor: selectedSku.colorName || '',
      selectedSize: selectedSku.sizeName || '',
      sizeOptions: sizesForColor(this.data.skus, selectedSku.colorName || ''),
      extraSpecs: parseExtraSpecs(selectedSku.specificationJson),
      gallery: buildGallery(this.data.product, selectedSku),
      priceQuote: null,
      priceError: ''
    })
    this.loadPriceQuote(selectedSku.id, this.data.quantity)
  },

  changeQuantity(event) {
    const delta = Number(event.currentTarget.dataset.delta) || 0
    const quantity = Math.max(1, this.data.quantity + delta)
    this.setData({ quantity })
    if (this.data.selectedSku) this.loadPriceQuote(this.data.selectedSku.id, quantity)
  },

  async loadPriceQuote(skuId, quantity) {
    const sequence = (this._priceQuoteSequence || 0) + 1
    this._priceQuoteSequence = sequence

    if (!skuId) {
      this.setData({ priceLoading: false, priceQuote: null, priceError: '' })
      return
    }

    this.setData({ priceLoading: true, priceQuote: null, priceError: '' })
    const item = { skuId: Number(skuId), quantity: Number(quantity) }
    if (this.data.livestreamActivityId) {
      item.livestreamActivityId = Number(this.data.livestreamActivityId)
    }

    try {
      const response = await quotePrices([item])
      if (sequence !== this._priceQuoteSequence) return
      if (response.code && response.code !== 'SUCCESS') {
        throw new Error(response.message || '价格试算失败')
      }
      const result = response.data || response
      const line = result.items && result.items[0]
      if (!line) throw new Error('价格服务未返回商品报价')
      const sourceLabels = {
        PRODUCT_BASE: '商品统一价',
        SKU_BASE: '规格价格',
        CUSTOMER_SPECIAL: '客户专属价',
        LIVESTREAM_ACTIVITY: '直播活动价',
        CUSTOMER_AND_LIVESTREAM: '客户专属价与直播活动价'
      }
      this.setData({
        priceQuote: {
          ...line,
          priceSourceLabel: sourceLabels[line.priceSource] || '未配置价格来源'
        },
        priceError: line.priceAvailable ? '' : '当前商品暂未配置有效价格，请联系客服'
      })
    } catch (error) {
      if (sequence !== this._priceQuoteSequence) return
      this.setData({
        priceQuote: null,
        priceError: error.message || '价格试算失败，请稍后重试'
      })
    } finally {
      if (sequence === this._priceQuoteSequence) {
        this.setData({ priceLoading: false })
      }
    }
  },

  onUnload() {
    this._priceQuoteSequence = (this._priceQuoteSequence || 0) + 1
  },

  buildSelectedItem() {
    const product = this.data.product
    const sku = this.data.selectedSku
    if (!product || !sku) return null

    return {
      productId: product.id,
      skuId: sku.id,
      productName: product.productName,
      styleCode: product.styleCode,
      skuCode: sku.skuCode,
      colorName: sku.colorName || '',
      sizeName: sku.sizeName || '',
      imageUrl: sku.imageUrl || product.coverImage || '',
      quantity: this.data.quantity
    }
  },

  async addToCart() {
    const item = this.buildSelectedItem()
    if (!item) {
      wx.showToast({ title: '请先选择可用规格', icon: 'none' })
      return
    }
    if (this.data.cartSubmitting) return
    if (!getAccessToken()) {
      wx.showModal({
        title: '需要微信登录',
        content: '登录后才能使用云端购物车，并同步客户专属价格。',
        confirmText: '去登录',
        success: (result) => {
          if (result.confirm) wx.navigateTo({ url: '/pages/account/index' })
        }
      })
      return
    }
    if (this.data.priceLoading || !this.data.priceQuote || !this.data.priceQuote.priceAvailable) {
      wx.showToast({ title: '请等待有效价格计算完成', icon: 'none' })
      return
    }

    this.setData({ cartSubmitting: true })
    try {
      const response = await addCartItem(
        item.skuId,
        item.quantity,
        this.data.livestreamActivityId || null
      )
      if (!response || response.code !== 'SUCCESS') {
        throw new Error((response && response.message) || '加入购物车失败')
      }
      wx.showToast({ title: '已加入购物车', icon: 'success' })
    } catch (error) {
      if (error.statusCode === 401) {
        wx.showModal({
          title: '登录状态已失效',
          content: '请重新登录后再加入购物车。',
          confirmText: '去登录',
          success: (result) => {
            if (result.confirm) wx.navigateTo({ url: '/pages/account/index' })
          }
        })
      } else {
        wx.showToast({ title: error.message || '加入购物车失败', icon: 'none' })
      }
    } finally {
      this.setData({ cartSubmitting: false })
    }
  },

  async buyNow() {
    const item = this.buildSelectedItem()
    if (!item) {
      wx.showToast({ title: '请先选择可用规格', icon: 'none' })
      return
    }
    if (!getAccessToken()) {
      wx.showModal({
        title: '需要微信登录',
        content: '登录后才能创建订单并使用客户专属价格。',
        confirmText: '去登录',
        success: (result) => {
          if (result.confirm) wx.navigateTo({ url: '/pages/account/index' })
        }
      })
      return
    }
    if (this.data.cartSubmitting) return
    if (this.data.priceLoading || !this.data.priceQuote || !this.data.priceQuote.priceAvailable) {
      wx.showToast({ title: '请等待有效价格计算完成', icon: 'none' })
      return
    }

    this.setData({ cartSubmitting: true })
    try {
      // Buy-now first clears the previous selection, then adds/reselects this SKU.
      await updateCartSelection(false)
      const response = await addCartItem(
        item.skuId,
        item.quantity,
        this.data.livestreamActivityId || null
      )
      if (!response || response.code !== 'SUCCESS') {
        throw new Error((response && response.message) || '准备立即购买失败')
      }
      wx.navigateTo({ url: '/pages/checkout/index' })
    } catch (error) {
      wx.showToast({ title: error.message || '准备立即购买失败', icon: 'none' })
    } finally {
      this.setData({ cartSubmitting: false })
    }
  },

  retry() {
    if (this.data.productId) {
      this.loadProduct(this.data.productId)
      return
    }
    wx.navigateBack()
  }
})
