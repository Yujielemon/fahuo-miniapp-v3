import axios, {
  type AxiosError,
  type InternalAxiosRequestConfig,
} from 'axios'

import {
  clearAuthTokens,
  getAccessToken,
  getRefreshToken,
  setAccessToken,
  setRefreshToken,
} from './auth-token'

import type {
  ApiResponse,
  AuthTokenResponse,
} from './types'

const baseURL = import.meta.env.VITE_API_BASE_URL || '/api'

export const http = axios.create({
  baseURL,
  timeout: 15000,
  headers: {
    'Content-Type': 'application/json',
  },
})

// 独立客户端用于刷新 Token，避免触发普通请求的 401 拦截器
const refreshClient = axios.create({
  baseURL,
  timeout: 15000,
  headers: {
    'Content-Type': 'application/json',
  },
})

type RetryConfig = InternalAxiosRequestConfig & {
  _retry?: boolean
}

let refreshPromise: Promise<string> | null = null

function isAuthEndpoint(url?: string): boolean {
  return Boolean(
    url?.includes('/v1/auth/login') ||
    url?.includes('/v1/auth/refresh')
  )
}

function redirectToLogin(): void {
  clearAuthTokens()

  if (typeof window === 'undefined') return

  const base = (import.meta.env.BASE_URL || '/').replace(/\/+$/, '')
  const loginPath = `${base}/login`
  if (window.location.pathname !== loginPath) {
    window.location.replace(loginPath)
  }
}

// 请求自动携带 Access Token；FormData 上传时交由浏览器自动生成 boundary
http.interceptors.request.use((config) => {
  const token = getAccessToken()

  if (token) {
    config.headers.set('Authorization', `Bearer ${token}`)
  }

  if (typeof FormData !== 'undefined' && config.data instanceof FormData) {
    config.headers.delete('Content-Type')
  }

  return config
})

// 自动处理 401 和 Token 刷新
http.interceptors.response.use(
  (response) => response,

  async (error: AxiosError<ApiResponse<unknown>>) => {
    const originalRequest = error.config as RetryConfig | undefined

    if (
      error.response?.status !== 401 ||
      !originalRequest ||
      originalRequest._retry ||
      isAuthEndpoint(originalRequest.url)
    ) {
      return Promise.reject(error)
    }

    const oldRefreshToken = getRefreshToken()

    if (!oldRefreshToken) {
      redirectToLogin()
      return Promise.reject(error)
    }

    originalRequest._retry = true

    try {
      // 多个请求同时过期时，只执行一次刷新
      if (!refreshPromise) {
        refreshPromise = refreshClient
          .post<ApiResponse<AuthTokenResponse>>(
            '/v1/auth/refresh',
            { refreshToken: oldRefreshToken }
          )
          .then(({ data }) => {
            if (
              data.code !== 'SUCCESS' ||
              !data.data?.accessToken ||
              !data.data?.refreshToken
            ) {
              throw new Error(data.message || 'Token 刷新失败')
            }

            const result = data.data

            // 后端采用 Refresh Token 轮换机制
            setAccessToken(result.accessToken)
            setRefreshToken(result.refreshToken)

            window.dispatchEvent(
              new CustomEvent('fahuo:auth-refreshed', {
                detail: result.user,
              })
            )

            return result.accessToken
          })
          .finally(() => {
            refreshPromise = null
          })
      }

      const newToken = await refreshPromise

      originalRequest.headers.set(
        'Authorization',
        `Bearer ${newToken}`
      )

      return http(originalRequest)
    } catch (refreshError) {
      redirectToLogin()
      return Promise.reject(refreshError)
    }
  }
)
