import type { AxiosResponse } from 'axios'
import { http } from './http'
import type { ApiResponse } from './types'
import { parseExportFeedback, type ExportFeedback } from '../utils/exportFeedback'

export type { ExportFeedback }

// 接口前缀与现有封装一致：baseURL 已含 /api，此处写 /v1/admin/...
export interface PageResult<T> { items: T[]; total: number; page?: number; pageSize?: number }

export type ShareLinkStatus = 'ENABLED' | 'DISABLED' | 'EXPIRED'
export interface ShareLink {
  id: number
  productId: number
  productName: string
  visibility: string
  shareCode: string
  title: string | null
  imageUrl: string | null
  status: ShareLinkStatus | string
  expireAt: string | null
  sharePath: string
  orderCount: number
  pendingCount: number
  createdAt: string
}
export interface ShareLinkSavePayload {
  productId?: number
  title?: string
  imageUrl?: string
  expireAt?: string | null
  status?: string
  markShareOnly?: boolean
}

export type ShareOrderStatus = 'PENDING_PAYMENT' | 'PENDING_REVIEW' | 'PRICE_CONFIRMING' | 'APPROVED' | 'PAID' | 'REJECTED' | 'EXPIRED' | 'CANCELLED'
export interface ShareOrderSku { skuId: number; skuCode: string; colorName?: string | null; sizeName?: string | null; availableQuantity?: number; referencePrice?: number | null }
export interface ShareOrder {
  quantity: number
  skuId?: number | null
  id: number
  shareOrderNo?: string
  shareLinkId?: number
  productId?: number
  productName: string
  styleCode?: string
  coverImageUrl?: string | null
  customerId?: number
  customerNo?: string
  codeStatus?: string
  customerName?: string
  phone?: string
  amountInput: number
  paidAmount: number | null
  paidAt?: string | null
  amountApproved: number | null
  freight: number | null
  requestedColor?: string | null
  requestedSize?: string | null
  refundAmount?: number | null
  refundStatus?: string | null
  remark: string | null
  addressSource?: string
  address?: { recipientName?: string; phone?: string; recipientPhone?: string; province?: string; city?: string; district?: string; detailAddress?: string } | null
  status: ShareOrderStatus | string
  reviewRemark?: string | null
  reviewerName?: string
  salesOrderNo?: string | null
  skus?: ShareOrderSku[]
  createdAt: string
  reviewedAt?: string | null
}
export interface ShareReviewPayload {
  action: 'APPROVE' | 'REJECT'
  skuId?: number
  amountApproved?: number
  freight?: number
  reviewRemark?: string
}

export interface OrderExportBatch {
  id: number
  batchNo: string
  format: string
  filterDate: string
  filterSource: string | null
  orderCount: number
  reexport: boolean
  createdByName?: string
  createdAt: string
}
export interface TrackingImportResult {
  total: number
  succeeded: number
  failed: number
  results: Array<{ line: number; orderNo: string; success: boolean; code: string; message: string }>
}

function unwrap<T>(response: AxiosResponse<ApiResponse<T>>): T {
  const result = response.data
  if (result.code !== 'SUCCESS') throw new Error(result.message || '请求失败')
  return result.data
}

export const shareLinkApi = {
  async list(params: { productId?: number; status?: string; page: number; pageSize: number }): Promise<PageResult<ShareLink>> {
    return unwrap(await http.get<ApiResponse<PageResult<ShareLink>>>('/v1/admin/share-links', { params }))
  },
  async create(payload: ShareLinkSavePayload): Promise<ShareLink> {
    return unwrap(await http.post<ApiResponse<ShareLink>>('/v1/admin/share-links', payload))
  },
  async update(id: number, payload: Partial<ShareLinkSavePayload>): Promise<ShareLink> {
    return unwrap(await http.put<ApiResponse<ShareLink>>(`/v1/admin/share-links/${id}`, payload))
  },
  // 后端 updateLink 的 expire_at 为整值覆盖，启停时须带回原 expireAt 防误清
  async setStatus(link: ShareLink, status: ShareLinkStatus): Promise<void> {
    unwrap(await http.put<ApiResponse<ShareLink>>(`/v1/admin/share-links/${link.id}`, { status, expireAt: link.expireAt }))
  },
  async setProductVisibility(productId: number, visibility: string): Promise<void> {
    unwrap(await http.put<ApiResponse<void>>('/v1/admin/share-links/product-visibility', { productId, visibility }))
  },
}

export const shareOrderApi = {
  async list(params: { status?: string; page: number; pageSize: number }): Promise<PageResult<ShareOrder>> {
    return unwrap(await http.get<ApiResponse<PageResult<ShareOrder>>>('/v1/admin/share-orders', { params }))
  },
  async get(id: number): Promise<ShareOrder> {
    const [detail, skus] = await Promise.all([
      http.get<ApiResponse<ShareOrder>>(`/v1/admin/share-orders/${id}`).then(unwrap),
      http.get<ApiResponse<ShareOrderSku[]>>(`/v1/admin/share-orders/${id}/sku-options`).then(unwrap).catch(() => [] as ShareOrderSku[]),
    ])
    return { ...detail, skus }
  },
  async review(id: number, payload: ShareReviewPayload): Promise<ShareOrder> {
    return unwrap(await http.post<ApiResponse<ShareOrder>>(`/v1/admin/share-orders/${id}/review`, payload))
  },
}

export const orderExportApi = {
  // 导出文件：后端直接返回文件流时触发下载；返回 JSON（含 downloadUrl）时打开链接。
  // 返回响应头里的真实导出/跳过统计（缺失为 null，未知不虚报 0），页面据此反馈。
  async exportOrders(payload: { date: string; source?: string; format?: string; orderIds?: number[]; reexport?: boolean }): Promise<ExportFeedback> {
    const response = await http.post('/v1/admin/orders/export', payload, { responseType: 'blob', timeout: 60000 })
    const contentType = String(response.headers['content-type'] || '')
    if (contentType.includes('application/json')) {
      const text = await (response.data as Blob).text()
      const parsed = JSON.parse(text) as ApiResponse<{ downloadUrl?: string; fileName?: string }>
      if (parsed.code !== 'SUCCESS') throw new Error(parsed.message || '导出失败')
      if (parsed.data?.downloadUrl) {
        const opened = window.open(parsed.data.downloadUrl, '_blank')
        if (!opened) throw new Error('导出已生成但浏览器拦截了下载窗口，请核对导出历史后重试')
        return parseExportFeedback(response.headers as Record<string, unknown>)
      }
      throw new Error('导出已生成，请在导出历史中下载')
    }
    const disposition = String(response.headers['content-disposition'] || '')
    const match = disposition.match(/filename\*?=(?:UTF-8'')?"?([^";]+)"?/i)
    const fileName = match ? decodeURIComponent(match[1]) : `orders-export-${payload.date}.xlsx`
    if (!(response.data as Blob).size) throw new Error('导出文件为空，下载失败，请核对导出历史后重试')
    const url = URL.createObjectURL(response.data as Blob)
    const a = document.createElement('a')
    a.href = url; a.download = fileName
    document.body.appendChild(a); a.click(); a.remove()
    setTimeout(() => URL.revokeObjectURL(url), 1000)
    return parseExportFeedback(response.headers as Record<string, unknown>)
  },
  async history(params: { page: number; pageSize: number }): Promise<PageResult<OrderExportBatch>> {
    return unwrap(await http.get<ApiResponse<PageResult<OrderExportBatch>>>('/v1/admin/orders/export/batches', { params }))
  },
  // 后端回填收 CSV 文本（订单编号,快递公司,单号）或 JSON 行；前端读文件文本上传
  async importTracking(file: File): Promise<TrackingImportResult> {
    const text = await file.text()
    return unwrap(await http.post<ApiResponse<TrackingImportResult>>(
      '/v1/admin/orders/export/import-tracking/csv', text,
      { timeout: 60000, headers: { 'Content-Type': 'text/csv' } },
    ))
  },
}

export const shareOrderStatusLabels: Record<string, string> = {
  PENDING_PAYMENT: '待付款', PENDING_REVIEW: '已付款待审核', PRICE_CONFIRMING: '改价待确认补差',
  APPROVED: '已通过待付款（存量）', PAID: '已付款待发货', REJECTED: '已驳回', EXPIRED: '已过期', CANCELLED: '已取消',
}
export function shareMiniappPath(shareCode: string): string {
  return `/pages/share-order/index?code=${shareCode}`
}
