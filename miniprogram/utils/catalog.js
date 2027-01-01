// No customer prices are stored on disk. Only recent search terms are stored locally.
const HISTORY = 'fahuo_product_search_history_v1'
function normalize(v) { return typeof v === 'string' ? v.trim().slice(0, 64) : '' }
function history() {
  try {
    const raw = wx.getStorageSync(HISTORY)
    return Array.isArray(raw) ? raw.map(normalize).filter(Boolean).slice(0, 10) : []
  } catch (_) { return [] }
}
function remember(v) {
  const term = normalize(v)
  if (!term) return history()
  const items = [term, ...history().filter(x => x.toUpperCase() !== term.toUpperCase())].slice(0, 10)
  try { wx.setStorageSync(HISTORY, items) } catch (_) {}
  return items
}
function clearHistory() { try { wx.removeStorageSync(HISTORY) } catch (_) {} }
function payload(response) {
  if (!response || response.code !== 'SUCCESS' || response.data == null) throw new Error(response && response.message || '服务暂不可用，请重试')
  return response.data
}
function productUrl(id, skuId) {
  return '/pages/product/index?id=' + encodeURIComponent(id) + (skuId ? '&skuId=' + encodeURIComponent(skuId) : '')
}
function decorate(item) {
  const sku = item.representativeSku
  return { ...item, specLabel: sku ? [sku.colorName, sku.sizeName].filter(Boolean).join(' / ') || sku.skuCode : '',
    priceLabel: sku ? '报价读取中' : '暂无可选规格', priceReady: false, imageFailed: false,
    displayImage: item.coverImage || (sku && sku.imageUrl) || '',
    fallbackImage: item.coverImage && sku && sku.imageUrl && sku.imageUrl !== item.coverImage ? sku.imageUrl : '' }
}
function applyQuotes(items, lines) {
  const bySku = new Map((Array.isArray(lines) ? lines : []).map(x => [String(x.skuId), x]))
  return items.map(item => {
    const sku = item.representativeSku
    if (!sku) return item
    const line = bySku.get(String(sku.id))
    const valid = line && String(line.productId) === String(item.id) && line.priceAvailable === true &&
      line.unitPrice != null && line.unitPrice !== '' && Number.isFinite(Number(line.unitPrice)) && Number(line.unitPrice) >= 0
    return { ...item, priceReady: !!valid, priceLabel: valid ? '¥' + Number(line.unitPrice).toFixed(2) : '进入详情查询价格' }
  })
}
module.exports = { normalize, history, remember, clearHistory, payload, productUrl, decorate, applyQuotes }
