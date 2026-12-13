import type { AxiosResponse } from 'axios'
import { http } from './http'
import type { ApiResponse } from './types'

export interface PriceRule {
  id: number
  ruleCode: string
  ruleName: string
  ruleType: string
  scopeType: string
  scopeJson: string
  conditionJson: string
  actionJson: string
  priority: number
  stackingPolicy: string
  effectiveFrom: string | null
  effectiveTo: string | null
  version: number
  status: number
  createdAt: string
  updatedAt: string
}

export interface PriceRulePage {
  items: PriceRule[]
  total: number
  page: number
  pageSize: number
}

export interface PriceRulePayload {
  ruleCode: string
  ruleName: string
  ruleType: string
  scopeType: string
  scopeJson: string
  conditionJson: string
  actionJson: string
  priority: number
  stackingPolicy: string
  effectiveFrom: string | null
  effectiveTo: string | null
}

export interface PriceRuleHistory {
  id: number
  ruleVersion: number
  changeType: string
  beforeSnapshot: string | null
  afterSnapshot: string
  operatorId: number | null
  createdAt: string
}

function unwrap<T>(response: AxiosResponse<ApiResponse<T>>): T {
  const result = response.data
  if (result.code !== 'SUCCESS') {
    throw new Error(result.message || '请求失败')
  }
  return result.data
}

export const priceRuleApi = {
  async list(params: {
    q?: string
    ruleType?: string
    status?: number
    page: number
    pageSize: number
  }): Promise<PriceRulePage> {
    const response = await http.get<ApiResponse<PriceRulePage>>(
      '/v1/admin/price-rules',
      { params }
    )
    return unwrap(response)
  },

  async get(id: number): Promise<PriceRule> {
    const response = await http.get<ApiResponse<PriceRule>>(
      `/v1/admin/price-rules/${id}`
    )
    return unwrap(response)
  },

  async create(payload: PriceRulePayload): Promise<number> {
    const response = await http.post<ApiResponse<number>>(
      '/v1/admin/price-rules',
      payload
    )
    return unwrap(response)
  },

  async update(id: number, payload: PriceRulePayload): Promise<void> {
    const response = await http.put<ApiResponse<void>>(
      `/v1/admin/price-rules/${id}`,
      payload
    )
    unwrap(response)
  },

  async setStatus(id: number, status: number): Promise<void> {
    const response = await http.patch<ApiResponse<void>>(
      `/v1/admin/price-rules/${id}/status`,
      { status }
    )
    unwrap(response)
  },

  async history(id: number): Promise<PriceRuleHistory[]> {
    const response = await http.get<ApiResponse<PriceRuleHistory[]>>(
      `/v1/admin/price-rules/${id}/history`
    )
    return unwrap(response)
  },
}
