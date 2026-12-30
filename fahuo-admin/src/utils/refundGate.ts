// 退款后履约按钮判定（P1 第二批管理端，v2 按 review 修复）。
// 后端事实（AdminOrderService）：全额售后退款 SUCCESS 后、库存恢复审批前，
// 订单仍是 PAID/PAID/UNFULFILLED；补生成守卫按「任一售后退款行」阻断
// （含 CLOSED/FAILED，资金未退也须人工核实，无自动恢复入口），分享单调价
// 退差（purpose=PRICE_DIFF）不阻断发货/补生成。refundedAmount 只统计成功
// 售后退款（普通 payment_refund SUCCESS + 分享 AFTERSALE SUCCESS），退差不计入。
// purpose 缺失的旧数据按售后处理（与后端守卫口径一致）；仅当 SUCCESS 且
// refundedAmount=0 时才推断为旧退差记录，避免误挡正常可发订单。
export interface RefundLike { status: string; amount?: number; purpose?: string | null }
export type RefundBlockState = 'none' | 'price-diff-only' | 'closed-only' | 'in-flight' | 'partial-success' | 'full-success'

// PENDING 为退款待执行，同样是未终态，必须计入 in-flight。
const IN_FLIGHT = new Set(['CREATING', 'PENDING', 'PROCESSING', 'UNKNOWN', 'ABNORMAL'])

function isPriceDiff(r: RefundLike): boolean {
  return (r.purpose || '').toUpperCase() === 'PRICE_DIFF'
}
function isExplicitAftersale(r: RefundLike): boolean {
  return (r.purpose || '').toUpperCase() === 'AFTERSALE'
}

export function refundBlockState(refunds: RefundLike[] | null | undefined, refundedAmount: number, paidAmount: number): RefundBlockState {
  const rows = refunds ?? []
  // 退差（PRICE_DIFF）任何状态都不阻断；其余（AFTERSALE 及 purpose 缺失）按售后口径。
  const aftersale = rows.filter(r => !isPriceDiff(r))
  if (aftersale.some(r => IN_FLIGHT.has(r.status))) return 'in-flight'
  const succeeded = aftersale.filter(r => r.status === 'SUCCESS')
  if (succeeded.length > 0) {
    if (paidAmount > 0 && refundedAmount >= paidAmount) return 'full-success'
    if (refundedAmount > 0) return 'partial-success'
    // 明确标注售后却未计入 refundedAmount：数据不一致，仍按阻断处理。
    if (succeeded.some(isExplicitAftersale)) return 'partial-success'
    // purpose 缺失的旧 SUCCESS 且售后退款额为 0：推断仅退差价，订单仍可发。
    return 'price-diff-only'
  }
  // 售后退款 CLOSED/FAILED：后端守卫任一退款行即挡，须人工核实，不自动放行。
  if (aftersale.length > 0) return 'closed-only'
  if (rows.length > 0) return 'price-diff-only'
  return 'none'
}

export interface RegenerateDetailLike {
  fulfillmentMode: string
  fulfillmentTaskCount: number
  deductedWarehouseCount: number
  refunds: RefundLike[]
  // 服务端 Detail 新字段：有值时以服务端判定为准，本地推断仅作旧后端兜底。
  regenerateAvailable?: boolean | null
  regenerateBlockReason?: string | null
  order: {
    orderStatus: string; paymentStatus: string; fulfillmentStatus: string
    reviewReason: string | null; paidAmount: number; refundedAmount: number
  }
}

function tasksMissingBase(d: RegenerateDetailLike | null | undefined): boolean {
  return !!d && d.fulfillmentMode === 'MULTI' && d.order.orderStatus === 'PAID' && d.order.paymentStatus === 'PAID'
    && d.order.fulfillmentStatus === 'UNFULFILLED' && !d.order.reviewReason
    && d.fulfillmentTaskCount !== d.deductedWarehouseCount
}

function refundBlocksRegenerate(d: RegenerateDetailLike): boolean {
  const state = refundBlockState(d.refunds, d.order.refundedAmount, d.order.paidAmount)
  return state !== 'none' && state !== 'price-diff-only'
}

/** 多仓任务缺失且可手动补生成：优先服务端 regenerateAvailable，旧后端才本地推断。 */
export function canRegenerateTasks(d: RegenerateDetailLike | null | undefined): boolean {
  if (!d) return false
  if (typeof d.regenerateAvailable === 'boolean') return d.regenerateAvailable
  return tasksMissingBase(d) && !refundBlocksRegenerate(d)
}

/** 任务缺失但被阻断：页面应说明原因，而不是静默隐藏或误导补生成。 */
export function tasksMissingButRefundBlocked(d: RegenerateDetailLike | null | undefined): boolean {
  if (!d || !tasksMissingBase(d)) return false
  if (typeof d.regenerateAvailable === 'boolean') return !d.regenerateAvailable
  return refundBlocksRegenerate(d)
}

/** 服务端给出的补生成阻断原因（有则原样展示，优先于本地通用文案）。 */
export function regenerateBlockReasonText(d: RegenerateDetailLike | null | undefined): string | null {
  const reason = d?.regenerateBlockReason?.trim()
  return reason ? reason : null
}

/** 履约/发货操作只对已付款订单开放；REFUNDED/CLOSED/待核实等只保留历史查看。 */
export function orderOperable(orderStatus: string, paymentStatus: string, fulfillmentBlocked?: boolean): boolean {
  return orderStatus === 'PAID' && paymentStatus === 'PAID' && !fulfillmentBlocked
}

/** 批量发货候选：有退款记录或支付异常的行不进批量，须逐单核实。 */
export function batchShippable(row: { orderStatus: string; hasRefund: boolean; reviewReason: string | null }): boolean {
  return row.orderStatus === 'PAID' && !row.hasRefund && !row.reviewReason
}

const ORDER_STATE_LABELS: Record<string, string> = {
  PENDING_PAYMENT: '待付款', PAID: '已付款', PAYMENT_REVIEW: '支付待核实',
  CLOSED: '已关闭', REFUNDED: '已全额退款', SHIPPED: '已发货', COMPLETED: '已完成',
  UNPAID: '未付款', UNFULFILLED: '未发货', PACKED: '已打包',
  PARTIALLY_SHIPPED: '部分发货', PARTIALLY_SIGNED: '部分签收', SIGNED: '已签收',
}
export function orderStateLabel(status: string): string {
  return ORDER_STATE_LABELS[status] || status
}

const REFUND_STATUS_LABELS: Record<string, string> = {
  CREATING: '创建中', PENDING: '待执行', PROCESSING: '退款处理中', SUCCESS: '退款成功',
  CLOSED: '退款已关闭', FAILED: '退款失败', UNKNOWN: '结果未知', ABNORMAL: '异常待人工',
}
export function refundStatusLabel(status: string): string {
  return REFUND_STATUS_LABELS[status] || status
}

const REFUND_PURPOSE_LABELS: Record<string, string> = {
  AFTERSALE: '售后退款', PRICE_DIFF: '退差退款',
}
export function refundPurposeLabel(purpose: string | null | undefined): string {
  if (!purpose) return '—'
  return REFUND_PURPOSE_LABELS[purpose.toUpperCase()] || purpose
}
