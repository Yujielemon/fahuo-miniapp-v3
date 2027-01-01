// Single money formatting entry (V7-035): every page renders amounts
// with two decimals instead of relying on the database scale, and the
// payable cap matches the payment gateway's integer-cents limit.
const MAX_PAYABLE = 21474836.47
function moneyText(value, fallback) {
  if (value == null || value === '') return fallback === undefined ? '—' : fallback
  const n = Number(value)
  return Number.isFinite(n) ? n.toFixed(2) : (fallback === undefined ? '—' : fallback)
}
function currencySymbol(code) {
  return { CNY: '¥', RMB: '¥', USD: '$', HKD: 'HK$', EUR: '€', JPY: '¥' }[String(code || 'CNY').toUpperCase()] || '¥'
}
function moneyLabel(value, currency) {
  const text = moneyText(value, '')
  return text ? currencySymbol(currency) + text : '待确认'
}
module.exports = { MAX_PAYABLE, moneyText, currencySymbol, moneyLabel }
