import type { AxiosResponse } from 'axios'
import { http } from './http'
import type { ApiResponse } from './types'

export type ProductVisibility = 'PUBLIC' | 'SHARE_ONLY'

export interface ProductPage {
  items: ProductListItem[]
  total: number
  page: number
  pageSize: number
}

export interface ProductListItem {
  id: number
  productName: string
  styleCode: string
  categoryId: number | null
  categoryName: string | null
  status: number
  sortOrder: number
  coverImageUrl: string | null
  basePrice: number | null
  visibility: ProductVisibility
  skuCount: number
  activeSkuCount: number
  updatedAt: string
}

export interface ProductSku {
  id: number
  skuCode: string
  colorName: string | null
  sizeName: string | null
  specificationJson: string | null
  imageUrl: string | null
  basePrice: number | null
  status: number
  sortOrder: number
}

export interface ProductImage {
  id: number
  imageUrl: string
  imageType: 'DETAIL' | 'SKU'
  skuId: number | null
  sortOrder: number
}

export interface ProductDetail {
  id: number
  categoryId: number | null
  categoryName: string | null
  productName: string
  styleCode: string
  subtitle: string | null
  description: string | null
  detailContent: string | null
  coverImageUrl: string | null
  basePrice: number | null
  visibility: ProductVisibility
  status: number
  sortOrder: number
  updatedAt: string
  skus: ProductSku[]
  images: ProductImage[]
}

export interface ProductCategory {
  id: number
  parentId: number | null
  categoryName: string
  sortOrder: number
  status: number
}

export interface ProductSavePayload {
  productName: string
  styleCode: string
  categoryId: number | null
  subtitle: string
  description: string
  detailContent: string
  coverImageUrl: string
  visibility?: ProductVisibility
  sortOrder: number
}

export interface SkuSavePayload {
  skuCode: string
  colorName: string
  sizeName: string
  specificationJson: string
  imageUrl: string
  status: number
  sortOrder: number
}

export interface ImageUploadResult {
  url: string
  contentType: string
  sizeBytes: number
}

function unwrap<T>(response: AxiosResponse<ApiResponse<T>>): T {
  const result = response.data
  if (result.code !== 'SUCCESS') {
    throw new Error(result.message || '请求失败')
  }
  return result.data
}

export const productApi = {
  async list(params: {
    q?: string
    status?: number
    categoryId?: number
    page: number
    pageSize: number
  }): Promise<ProductPage> {
    const response = await http.get<ApiResponse<ProductPage>>(
      '/v1/admin/products',
      { params }
    )
    return unwrap(response)
  },

  async get(id: number): Promise<ProductDetail> {
    const response = await http.get<ApiResponse<ProductDetail>>(
      `/v1/admin/products/${id}`
    )
    return unwrap(response)
  },

  async create(payload: ProductSavePayload): Promise<number> {
    const response = await http.post<ApiResponse<number>>(
      '/v1/admin/products',
      payload
    )
    return unwrap(response)
  },

  async update(id: number, payload: ProductSavePayload): Promise<void> {
    const response = await http.put<ApiResponse<void>>(
      `/v1/admin/products/${id}`,
      payload
    )
    unwrap(response)
  },

  async setProductBasePrice(id: number, basePrice: string | null): Promise<void> {
    const response = await http.put<ApiResponse<void>>(
      `/v1/admin/products/${id}/base-price`,
      { basePrice }
    )
    unwrap(response)
  },

  async setSkuBasePrice(skuId: number, basePrice: string | null): Promise<void> {
    const response = await http.put<ApiResponse<void>>(
      `/v1/admin/skus/${skuId}/base-price`,
      { basePrice }
    )
    unwrap(response)
  },

  async publish(id: number): Promise<void> {
    const response = await http.post<ApiResponse<void>>(
      `/v1/admin/products/${id}/publish`
    )
    unwrap(response)
  },

  async unpublish(id: number): Promise<void> {
    const response = await http.post<ApiResponse<void>>(
      `/v1/admin/products/${id}/unpublish`
    )
    unwrap(response)
  },

  async createSku(productId: number, payload: SkuSavePayload): Promise<number> {
    const response = await http.post<ApiResponse<number>>(
      `/v1/admin/products/${productId}/skus`,
      payload
    )
    return unwrap(response)
  },

  async updateSku(skuId: number, payload: SkuSavePayload): Promise<void> {
    const response = await http.put<ApiResponse<void>>(
      `/v1/admin/skus/${skuId}`,
      payload
    )
    unwrap(response)
  },

  // 逻辑删除规格：列表不显示，数据保留，历史订单仍可查
  async deleteSku(skuId: number): Promise<void> {
    const response = await http.delete<ApiResponse<void>>(
      `/v1/admin/skus/${skuId}`
    )
    unwrap(response)
  },

  // 启用/停用规格：后端无单独状态接口，走 PUT 全量更新保留原字段
  async setSkuStatus(sku: ProductSku, status: number): Promise<void> {
    await this.updateSku(sku.id, {
      skuCode: sku.skuCode,
      colorName: sku.colorName || '',
      sizeName: sku.sizeName || '',
      specificationJson: sku.specificationJson || '',
      imageUrl: sku.imageUrl || '',
      status,
      sortOrder: sku.sortOrder ?? 0,
    })
  },

  async replaceImages(
    productId: number,
    images: Array<{
      imageUrl: string
      sortOrder: number
    }>
  ): Promise<void> {
    const response = await http.put<ApiResponse<void>>(
      `/v1/admin/products/${productId}/images`,
      { images }
    )
    unwrap(response)
  },

  async uploadImage(
    file: File,
    usage: 'cover' | 'detail' | 'sku',
    onProgress?: (percent: number) => void
  ): Promise<ImageUploadResult> {
    const formData = new FormData()
    formData.append('file', file)
    formData.append('usage', usage)
    const response = await http.post<ApiResponse<ImageUploadResult>>(
      '/v1/admin/uploads/images',
      formData,
      {
        timeout: 60000,
        headers: { 'Content-Type': 'multipart/form-data' },
        onUploadProgress: (event) => {
          if (onProgress && event.total) {
            onProgress(Math.min(100, Math.round((event.loaded / event.total) * 100)))
          }
        },
      }
    )
    return unwrap(response)
  },

  async categories(): Promise<ProductCategory[]> {
    const response = await http.get<ApiResponse<ProductCategory[]>>(
      '/v1/admin/categories'
    )
    return unwrap(response)
  },

  async createCategory(payload: {
    categoryName: string
    parentId: number | null
    sortOrder: number
    status: number
  }): Promise<number> {
    const response = await http.post<ApiResponse<number>>(
      '/v1/admin/categories',
      payload
    )
    return unwrap(response)
  },
}
