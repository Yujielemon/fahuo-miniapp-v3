import type { AxiosResponse } from 'axios'
import { http } from './http'
import type { ApiResponse } from './types'

export interface CustomerPrice {
  id: number
  customerId: number
  customerName: string | null
  productId: number
  productName: string
  skuId: number | null
  skuCode: string | null
  price: number
  effectiveFrom: string | null
  effectiveTo: string | null
  status: number
  createdAt: string
  updatedAt: string
}

export interface CustomerPricePayload {
  customerId: number
  productId: number
  skuId: number | null
  price: number
  effectiveFrom: string | null
  effectiveTo: string | null
  status: number
}

export interface LivestreamActivityItem {
  id?: number
  productId: number
  productName?: string
  skuId: number | null
  skuCode?: string | null
  activityPrice: number
}

export interface LivestreamActivity {
  id: number
  activityCode: string
  activityName: string
  startsAt: string
  endsAt: string
  status: number
  itemCount: number
  createdAt: string
  updatedAt: string
}

export interface LivestreamActivityDetail {
  activity: LivestreamActivity
  items: LivestreamActivityItem[]
}

export interface LivestreamActivityPayload {
  activityCode: string
  activityName: string
  startsAt: string
  endsAt: string
  items: Array<{
    productId: number
    skuId: number | null
    activityPrice: number
  }>
}

export interface SchemeEPriceQuote {
  productId: number
  productName: string
  skuId: number
  skuCode: string
  productBasePrice: number | null
  skuBasePrice: number | null
  inheritedBasePrice: number | null
  basePriceSource: string
  customerId: number | null
  customerPriceId: number | null
  customerPrice: number | null
  livestreamActivityId: number | null
  livestreamPriceItemId: number | null
  livestreamPrice: number | null
  finalPrice: number | null
  priceSource: string
  resolutionRequired: boolean
  resolutionReason: string | null
  quotedAt: string
}

function unwrap<T>(response: AxiosResponse<ApiResponse<T>>): T {
  const result = response.data
  if (result.code !== 'SUCCESS') {
    throw new Error(result.message || '请求失败')
  }
  return result.data
}

export const schemeEPriceApi = {
  async listCustomerPrices(params: {
    customerId?: number
    productId?: number
    status?: number
  }): Promise<CustomerPrice[]> {
    const response = await http.get<ApiResponse<CustomerPrice[]>>(
      '/v1/admin/customer-prices',
      { params }
    )
    return unwrap(response)
  },

  async createCustomerPrice(payload: CustomerPricePayload): Promise<number> {
    const response = await http.post<ApiResponse<number>>(
      '/v1/admin/customer-prices',
      payload
    )
    return unwrap(response)
  },

  async updateCustomerPrice(id: number, payload: CustomerPricePayload): Promise<void> {
    const response = await http.put<ApiResponse<void>>(
      `/v1/admin/customer-prices/${id}`,
      payload
    )
    unwrap(response)
  },

  async setCustomerPriceStatus(id: number, status: number): Promise<void> {
    const response = await http.patch<ApiResponse<void>>(
      `/v1/admin/customer-prices/${id}/status`,
      { status }
    )
    unwrap(response)
  },

  async listLivestreamActivities(status?: number): Promise<LivestreamActivity[]> {
    const response = await http.get<ApiResponse<LivestreamActivity[]>>(
      '/v1/admin/live-price-activities',
      { params: status === undefined ? {} : { status } }
    )
    return unwrap(response)
  },

  async getLivestreamActivity(id: number): Promise<LivestreamActivityDetail> {
    const response = await http.get<ApiResponse<LivestreamActivityDetail>>(
      `/v1/admin/live-price-activities/${id}`
    )
    return unwrap(response)
  },

  async createLivestreamActivity(payload: LivestreamActivityPayload): Promise<number> {
    const response = await http.post<ApiResponse<number>>(
      '/v1/admin/live-price-activities',
      payload
    )
    return unwrap(response)
  },

  async updateLivestreamActivity(id: number, payload: LivestreamActivityPayload): Promise<void> {
    const response = await http.put<ApiResponse<void>>(
      `/v1/admin/live-price-activities/${id}`,
      payload
    )
    unwrap(response)
  },

  async setLivestreamActivityStatus(id: number, status: number): Promise<void> {
    const response = await http.patch<ApiResponse<void>>(
      `/v1/admin/live-price-activities/${id}/status`,
      { status }
    )
    unwrap(response)
  },

  async recordShareEvent(payload: {
    eventId: string
    shareId: string
    eventType: 'SHARE_INITIATED' | 'PRODUCT_OPEN'
    shareSource: 'PRODUCT_DETAIL' | 'LIVESTREAM'
    shareChannel: 'FRIEND' | 'TIMELINE' | 'LIVE_ROOM'
    productId: number
    skuId: number | null
    livestreamActivityId: number | null
  }): Promise<{ inserted: boolean; eventType: string }> {
    const response = await http.post<ApiResponse<{ inserted: boolean; eventType: string }>>(
      '/v1/share-events',
      payload
    )
    return unwrap(response)
  },

  async quote(payload: {
    skuId: number
    customerId?: number
    livestreamActivityId?: number
    quotedAt?: string
  }): Promise<SchemeEPriceQuote> {
    const response = await http.post<ApiResponse<SchemeEPriceQuote>>(
      '/v1/admin/pricing/quote',
      payload
    )
    return unwrap(response)
  },
}
