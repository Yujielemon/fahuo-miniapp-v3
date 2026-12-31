// 后台操作反馈判定（Issue #99 C 组，R05/R07/R08）。
//
// 导出统计的后端事实（AdminOrderExportController / OrderExportService）：
// - 成功响应头 X-Export-Order-Count / X-Export-Skipped-Count 为真实导出数与
//   锁后跳过数；X-Export-Skipped 为 id:code 明细，超 1024 字节时改为
//   total=N;CODE=count,...;truncated=1;items=id:code,...（总数与分原因计数
//   仍精确，明细截断）；X-Export-Skipped-Truncated 显式给出是否截断。
// - 按日期/来源导出时，不合格或不在日期内的订单在候选查询阶段就被预先
//   排除，不会出现在跳过名单里；已导出订单未勾选重新导出时同样预先排除，
//   勾选重新导出时可以入选候选（锁后仍复验资格），不能宣称已全部预先
//   排除。跳过名单只含候选入选后锁后复验被跳过的订单（及显式指定 ID 时
//   不存在/不合格的订单）。页面文案必须区分两者，不能宣称所有不合格订单
//   都在响应头里。
// - 操作日志描述限长 255 字，跳过汇总同样截断：日志里只能看到跳过总数与
//   分原因计数汇总及前部部分明细，看不到完整名单；页面不得声称日志里有
//   完整名单。
// - 统计头缺失或不可解析时返回 null（未知），绝不虚报 0。

export interface ExportSkippedItem { orderId: number; code: string }
export interface ExportFeedback {
  batchNo: string | null
  // null = 后端未返回或不可解析，未知；不得当作 0 展示。
  orderCount: number | null
  skippedCount: number | null
  skipped: ExportSkippedItem[]
  reasonCounts: Record<string, number>
  // null = 无法确认明细是否完整（统计缺失）；true = 明细已截断。
  truncated: boolean | null
}

export const EXPORT_SKIP_REASON_LABELS: Record<string, string> = {
  ORDER_NOT_FOUND: '订单不存在或不属于本商户',
  MULTI_WAREHOUSE: '多仓订单不进千牛导出',
  ORDER_NOT_PAID: '订单未处于已付款状态',
  ALREADY_SHIPPED: '订单已发货',
  PAYMENT_REVIEW: '支付待核实',
  PAYMENT_AMOUNT_MISMATCH: '实付与应付金额不符',
  ACTIVE_AFTERSALE: '存在有效售后',
  SHARE_AFTERSALE_REFUND: '分享单售后退款',
  SHARE_PAYMENT_NOT_COVERED: '分享单支付未覆盖应付',
  DUPLICATE_OR_UNCERTAIN_PAYMENT: '重复收款或支付结果未决',
  REFUND_EXISTS: '存在退款',
  RESERVATION_INCOMPLETE: '库存扣减明细不完整',
  ALREADY_EXPORTED: '已导出（未勾选重新导出）',
}

export function exportSkipReasonLabel(code: string): string {
  return EXPORT_SKIP_REASON_LABELS[code] || code
}

function headerValue(headers: Record<string, unknown>, name: string): string | null {
  const raw = headers[name] ?? headers[name.toLowerCase()]
  if (raw === undefined || raw === null) return null
  const value = String(raw).trim()
  return value === '' ? null : value
}

function parseCount(value: string | null): number | null {
  if (value === null || !/^\d+$/.test(value)) return null
  const n = Number(value)
  return Number.isSafeInteger(n) ? n : null
}

function parseItems(value: string): ExportSkippedItem[] {
  const items: ExportSkippedItem[] = []
  for (const pair of value.split(',')) {
    const match = pair.trim().match(/^(\d+):([A-Za-z0-9_]+)$/)
    if (match) items.push({ orderId: Number(match[1]), code: match[2] })
  }
  return items
}

export function parseExportFeedback(headers: Record<string, unknown>): ExportFeedback {
  const batchNo = headerValue(headers, 'x-export-batch-no')
  const orderCount = parseCount(headerValue(headers, 'x-export-order-count'))
  let skippedCount = parseCount(headerValue(headers, 'x-export-skipped-count'))
  const skippedHeader = headerValue(headers, 'x-export-skipped')
  const truncatedHeader = headerValue(headers, 'x-export-skipped-truncated')

  let skipped: ExportSkippedItem[] = []
  let reasonCounts: Record<string, number> = {}
  let truncated: boolean | null = null

  if (skippedHeader !== null && skippedHeader.startsWith('total=')) {
    // 截断形态：total=N;CODE=count,...;truncated=1;items=id:code,...
    truncated = true
    for (const segment of skippedHeader.split(';')) {
      if (segment.startsWith('total=')) {
        const total = parseCount(segment.slice('total='.length))
        if (skippedCount === null) skippedCount = total
      } else if (segment.startsWith('items=')) {
        skipped = parseItems(segment.slice('items='.length))
      } else if (segment !== 'truncated=1' && segment.includes('=')) {
        for (const pair of segment.split(',')) {
          const match = pair.trim().match(/^([A-Za-z0-9_]+)=(\d+)$/)
          if (match) reasonCounts[match[1]] = Number(match[2])
        }
      }
    }
  } else if (skippedHeader !== null) {
    skipped = parseItems(skippedHeader)
    for (const item of skipped) reasonCounts[item.code] = (reasonCounts[item.code] || 0) + 1
    // 明细条数与跳过总数对不上时，明细不完整，不得宣称未截断。
    truncated = skippedCount === null ? null : skipped.length !== skippedCount
  } else if (skippedCount === 0) {
    truncated = false
  } else if (skippedCount !== null && skippedCount > 0) {
    // 有跳过数却无明细头：原因未知，明细视为不完整。
    truncated = true
  }

  if (truncatedHeader === '1') truncated = true
  else if (truncatedHeader === '0' && truncated === null) truncated = false

  return { batchNo, orderCount, skippedCount, skipped, reasonCounts, truncated }
}

// 页面提示文案。reexport 仅影响措辞，不改变统计口径。
export function exportFeedbackMessage(feedback: ExportFeedback, reexport = false): string {
  const parts: string[] = []
  if (feedback.orderCount === null) {
    parts.push('导出文件已下载，但后端未返回导出统计，实际导出数未知（请核对导出历史）')
  } else {
    parts.push(`${reexport ? '重新导出' : '导出'}完成：实际导出 ${feedback.orderCount} 单，文件已下载`)
  }
  if (feedback.skippedCount === null) {
    parts.push('锁后跳过数未知（后端未返回统计，不按 0 处理）')
  } else if (feedback.skippedCount > 0) {
    const reasons = Object.entries(feedback.reasonCounts)
      .map(([code, count]) => `${exportSkipReasonLabel(code)}×${count}`)
      .join('、')
    parts.push(`锁后跳过 ${feedback.skippedCount} 单${reasons ? `（${reasons}）` : '（原因明细未返回）'}`)
    if (feedback.truncated) parts.push('跳过明细已截断，仅能看到总数与分原因计数汇总和前部部分明细；操作日志同样限长，也只能看到汇总与部分明细，看不到完整名单')
  } else {
    parts.push('锁后跳过 0 单')
  }
  parts.push(reexport
    ? '注：本次为重新导出，按日期/来源筛选时已导出订单可以入选候选（仍须通过锁后复验）；不合格或不在日期内的订单在候选阶段已被预先排除，不计入上述跳过数'
    : '注：按日期/来源筛选时，不合格、已导出或不在日期内的订单在候选阶段已被预先排除，不计入上述跳过数')
  return parts.join('；')
}

// 自审按钮判定（与后端规则一致，前端只做可见性，后端校验保留）：
// - 财务凭证复核（AdminFinanceCenterService.review）：提交人本人一律不能
//   复核，无角色例外（FINANCE_SELF_REVIEW）。
// - 库存操作复核含账面盘点（AdminWarehouseService.review）：提交人本人
//   不能复核，唯 SUPER_ADMIN 合法例外（控制器 allowSelfReview）。
// - 售后资金审批（AdminAftersaleService.approve）：商家审核人或退货验收人
//   本人不能审批，无角色例外；系统自动审批（actor=0）不经前端。
export interface StaffLike { staffId: number; roles?: string[] }

export function canReviewFinanceVoucher(user: StaffLike | null | undefined, createdBy: number): boolean {
  return !!user && user.staffId !== createdBy
}

export function canReviewInventoryOperation(user: StaffLike | null | undefined, submitterId: number): boolean {
  if (!user) return false
  if (user.staffId !== submitterId) return true
  return (user.roles || []).includes('SUPER_ADMIN')
}

export function canApproveAftersaleFinance(
  user: StaffLike | null | undefined,
  reviewedBy: number | null | undefined,
  inspectedBy: number | null | undefined,
): boolean {
  return !!user && user.staffId !== reviewedBy && user.staffId !== inspectedBy
}
