// 分享单（先付款后审核）前端工具：状态文案、金额校验、视图模型。
// 支付网关以整数分传递金额。
const { MAX_PAYABLE, moneyText } = require('./money')
const { stockLevelOf, stockLabel } = require('./stock-level')
const STATUS_LABELS = {
  PENDING_PAYMENT: '待付款',
  PENDING_REVIEW: '已付款，待审核',
  PRICE_CONFIRMING: '改价待确认',
  APPROVED: '已通过，正在生成订单',
  PAID: '已付款，待发货',
  REJECTED: '已驳回',
  EXPIRED: '已过期',
  CANCELLED: '已取消',
}
function validateAmount(value) {
  const text = String(value == null ? '' : value).trim()
  if (!/^\d+(\.\d{1,2})?$/.test(text)) return { ok: false, message: '请输入金额，最多两位小数' }
  const amount = Number(text)
  if (!(amount > 0)) return { ok: false, message: '金额必须大于 0' }
  if (amount > MAX_PAYABLE) return { ok: false, message: '金额超出支付范围' }
  return { ok: true, amount: amount.toFixed(2) }
}
function shareOrderView(raw) {
  if (!raw || typeof raw !== 'object') return null
  const status = raw.status || ''
  const amountApproved = raw.amountApproved != null ? raw.amountApproved : raw.approvedAmount
  const freight = raw.freight != null ? raw.freight : 0
  const payable = raw.payableAmount != null ? Number(raw.payableAmount) : (amountApproved != null ? Number(amountApproved) + Number(freight || 0) : null)
  const converting = status === 'PRICE_CONFIRMING' && !!raw.priceConfirmedAt
    && payable != null && raw.paidAmount != null && Number(raw.paidAmount) >= payable
  // Payment deadline (V7-032): the server field is a local datetime
  // string; compare as local time and never offer payment past it.
  // The server still re-checks on startPayment, this only stops the
  // dead-end button and shows the cutoff. A missing/unparseable
  // deadline keeps the old behaviour (server decides).
  const deadlineRaw = typeof raw.paymentDeadlineAt === 'string' ? raw.paymentDeadlineAt : ''
  const deadlineMs = deadlineRaw ? Date.parse(deadlineRaw.replace(' ', 'T')) : NaN
  const remaining = raw.paymentRemainingSeconds == null ? null : Number(raw.paymentRemainingSeconds)
  const deadlineElapsed = remaining != null && Number.isFinite(remaining) ? remaining <= 0 : (Number.isFinite(deadlineMs) && deadlineMs <= Date.now())
  const paymentDeadlineText = deadlineRaw ? deadlineRaw.replace('T', ' ').slice(0, 16)
    : (remaining != null && Number.isFinite(remaining) && remaining > 0
      ? (() => { const d = new Date(Date.now() + remaining * 1000); const p = n => String(n).padStart(2, '0'); return d.getFullYear() + '-' + p(d.getMonth() + 1) + '-' + p(d.getDate()) + ' ' + p(d.getHours()) + ':' + p(d.getMinutes()) })()
      : '')
  const dueNow = status === 'PENDING_PAYMENT' ? Number(raw.amountInput != null ? raw.amountInput : raw.amount) : payable
  const payableOverLimit = dueNow != null && Number.isFinite(dueNow) && dueNow > MAX_PAYABLE
  return {
    converting,
    id: raw.id,
    quantity: raw.quantity ?? 1,
    shareOrderNo: raw.shareOrderNo || raw.orderNo || (raw.id != null ? String(raw.id) : ''),
    productName: raw.productName || '分享商品',
    coverImageUrl: raw.coverImageUrl || raw.imageUrl || '',
    status,
    statusLabel: converting ? '已付款，正在生成订单' : (deadlineElapsed && status === 'PENDING_PAYMENT' ? '付款时限已到，待核实' : STATUS_LABELS[status] || '状态待核实'),
    amountInputText: moneyText(raw.amountInput != null ? raw.amountInput : raw.amount),
    amountApprovedText: amountApproved != null ? moneyText(amountApproved) : '',
    freightText: moneyText(freight),
    payableText: payable != null && Number.isFinite(payable) ? payable.toFixed(2) : '',
    requestedColor: raw.requestedColor || '',
    requestedSize: raw.requestedSize || '',
    refundAmountText: raw.refundAmount != null && Number(raw.refundAmount) > 0 ? moneyText(raw.refundAmount) : '',
    refundStatus: raw.refundStatus || '',
    refundStatusLabel: raw.refundStatus === 'SUCCESS' ? '已退回'
      : raw.refundStatus === 'PENDING' ? '退款待执行'
      : raw.refundStatus === 'PROCESSING' ? '退款处理中'
      : raw.refundStatus === 'CLOSED' ? '退款关闭，商家处理中'
      : raw.refundStatus === 'ABNORMAL' ? '退款异常，商家处理中'
      : raw.refundStatus ? '退款处理中' : '',
    remark: raw.remark || '',
    reviewRemark: raw.reviewRemark || raw.rejectReason || '',
    salesOrderNo: raw.salesOrderNo || raw.formalOrderNo || '',
    // Formal order state joined by the share-list API (F06); absent on an
    // old backend, where the list must say "unknown" instead of guessing.
    formalCategory: raw.formalCategory || '',
    formalOrderStatus: raw.formalOrderStatus || '',
    formalPaymentStatus: raw.formalPaymentStatus || '',
    formalFulfillmentStatus: raw.formalFulfillmentStatus || '',
    refundAmount: raw.refundAmount != null ? Number(raw.refundAmount) : 0,
    customerCode: raw.customerNo || raw.customerCode || '',
    codeStatus: raw.codeStatus || '',
    createdAtText: typeof raw.createdAt === 'string' ? raw.createdAt.replace('T', ' ').slice(0, 16) : '',
    // Full precision (seconds + fraction) for mixed-list sorting (F07);
    // createdAtText stays minute-precision for display.
    createdAtFull: typeof raw.createdAt === 'string' ? raw.createdAt.replace('T', ' ') : '',
    paidAmountText: raw.paidAmount != null ? moneyText(raw.paidAmount) : '',
    priceConfirmed: !!raw.priceConfirmedAt,
    // 待付金额：预付=自填金额；补差=审核应付-已付
    amountDueText: status === 'PENDING_PAYMENT'
      ? moneyText(raw.amountInput != null ? raw.amountInput : raw.amount)
      : (status === 'PRICE_CONFIRMING' && payable != null && raw.paidAmount != null
        ? Math.max(0, payable - Number(raw.paidAmount)).toFixed(2) : ''),
    paymentDeadlineText,
    deadlineElapsed,
    payableOverLimit,
    canConfirmPrice: status === 'PRICE_CONFIRMING' && !raw.priceConfirmedAt,
    canCancel: status === 'PENDING_PAYMENT' || (status === 'PRICE_CONFIRMING' && !converting),
    canPay: !deadlineElapsed && !payableOverLimit && (status === 'PENDING_PAYMENT'
      || (status === 'PRICE_CONFIRMING' && !!raw.priceConfirmedAt && payable > Number(raw.paidAmount))),
  }
}
function linkView(raw) {
  if (!raw || typeof raw !== 'object') return null
  const status = raw.status || (raw.valid === false ? 'DISABLED' : 'ENABLED')
  const valid = raw.valid != null ? !!raw.valid : status === 'ENABLED' || status === 'ACTIVE'
  return {
    maxQuantity: raw.maxQuantity === 999 ? 999 : 1,
    variants: (Array.isArray(raw.variants) ? raw.variants : []).map(v => ({
      skuId: v.skuId, available: v.available === true && stockLevelOf(v) !== 'SOLD_OUT',
      stockLevel: stockLevelOf(v), stockLabel: stockLabel(stockLevelOf(v)),
      label: [v.colorName, v.sizeName].filter(Boolean).join(' / ') || '默认规格',
    })),
    valid,
    status,
    productName: raw.productName || raw.title || '',
    coverImageUrl: raw.coverImageUrl || raw.imageUrl || '',
    title: raw.title || raw.productName || '',
  }
}
module.exports = { STATUS_LABELS, validateAmount, moneyText, shareOrderView, linkView }
