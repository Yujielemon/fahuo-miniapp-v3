const { getProduct } = require('../../api/product')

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
    quantity: 1
  },

  onLoad(options) {
    if (!options.id) {
      this.setData({ loading: false, error: '缺少商品编号，无法打开商品详情' })
      return
    }
    this.setData({ productId: options.id })
    this.loadProduct(options.id)
  },

  async loadProduct(productId) {
    this.setData({ loading: true, error: '' })
    try {
      const response = await getProduct(productId)
      if (response.code && response.code !== 'SUCCESS') {
        throw new Error(response.message || '商品详情读取失败')
      }

      const product = response.data || response
      const skus = Array.isArray(product.skus) ? product.skus : []
      const colorOptions = uniqueValues(skus, 'colorName')
      const selectedColor = colorOptions[0] || ''
      const sizeOptions = sizesForColor(skus, selectedColor)
      const selectedSize = sizeOptions[0] || ''
      const selectedSku = findSku(skus, selectedColor, selectedSize) || skus[0] || null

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
        loading: false
      })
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
      gallery: buildGallery(this.data.product, selectedSku)
    })
  },

  selectSize(event) {
    const selectedSize = event.currentTarget.dataset.value
    const selectedSku = findSku(this.data.skus, this.data.selectedColor, selectedSize)
    this.setData({
      selectedSize,
      selectedSku,
      extraSpecs: parseExtraSpecs(selectedSku && selectedSku.specificationJson),
      gallery: buildGallery(this.data.product, selectedSku)
    })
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
      gallery: buildGallery(this.data.product, selectedSku)
    })
  },

  changeQuantity(event) {
    const delta = Number(event.currentTarget.dataset.delta) || 0
    this.setData({ quantity: Math.max(1, this.data.quantity + delta) })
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

  addToCart() {
    const item = this.buildSelectedItem()
    if (!item) {
      wx.showToast({ title: '请先选择可用规格', icon: 'none' })
      return
    }

    const cart = wx.getStorageSync('consumerCartDraft') || []
    const existing = cart.find((entry) => String(entry.skuId) === String(item.skuId))
    if (existing) {
      existing.quantity += item.quantity
    } else {
      cart.push(item)
    }
    wx.setStorageSync('consumerCartDraft', cart)
    wx.showToast({ title: '已加入购物车', icon: 'success' })
  },

  buyNow() {
    const item = this.buildSelectedItem()
    if (!item) {
      wx.showToast({ title: '请先选择可用规格', icon: 'none' })
      return
    }
    wx.setStorageSync('consumerCheckoutDraft', item)
    wx.showToast({
      title: '已保存购买选择，确认订单功能随后接入',
      icon: 'none'
    })
  },

  retry() {
    if (this.data.productId) {
      this.loadProduct(this.data.productId)
      return
    }
    wx.navigateBack()
  }
})
