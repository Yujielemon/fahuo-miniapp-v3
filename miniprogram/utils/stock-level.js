// Consumer stock tiers (V7-028): the backend only returns a tier
// (IN_STOCK / LOW_STOCK / SOLD_OUT) plus quantity validation booleans,
// never the exact sellable quantity. Anything missing or unrecognised
// is UNKNOWN and must prompt a retry, never render as sold out.
const LABELS = { IN_STOCK: '有货', LOW_STOCK: '库存紧张', SOLD_OUT: '已售罄', UNKNOWN: '库存待确认' }
function stockLevelOf(row) {
  const level = row && row.stockLevel
  return level === 'IN_STOCK' || level === 'LOW_STOCK' || level === 'SOLD_OUT' ? level : 'UNKNOWN'
}
function stockLabel(level) {
  return LABELS[level] || LABELS.UNKNOWN
}
function isSoldOut(row) {
  return stockLevelOf(row) === 'SOLD_OUT'
}
function isKnown(row) {
  return stockLevelOf(row) !== 'UNKNOWN'
}
// Best tier across variants of one colour/size: any in-stock variant
// makes the option in stock, then low, then all sold out.
function bestLevel(rows) {
  const levels = (rows || []).map(stockLevelOf)
  if (levels.includes('IN_STOCK')) return 'IN_STOCK'
  if (levels.includes('LOW_STOCK')) return 'LOW_STOCK'
  if (levels.length && levels.every(level => level === 'SOLD_OUT')) return 'SOLD_OUT'
  return 'UNKNOWN'
}
module.exports = { LABELS, stockLevelOf, stockLabel, isSoldOut, isKnown, bestLevel }
