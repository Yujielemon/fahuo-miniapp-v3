import axios, {
  type AxiosError,
  type InternalAxiosRequestConfig,
} from 'axios'

import {
  clearAuthTokens,
  getAccessToken,
  getRefreshToken,
  getSessionEpoch,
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
let refreshPromiseEpoch = -1
let refreshPromiseToken: string | null = null

function isAuthEndpoint(url?: string): boolean {
  // logout 绝不能走 401 自动刷新：刷新会签发后继令牌，
  // 再拿旧请求体（旧 refreshToken）配新 accessToken 重放退出，
  // 后继令牌会留在服务端继续有效。退出凭 refreshToken 本身注销整个会话族。
  return Boolean(
    url?.includes('/v1/auth/login') ||
    url?.includes('/v1/auth/refresh') ||
    url?.includes('/v1/auth/logout')
  )
}

function redirectToLogin(epoch?: number): void {
  // 旧会话的刷新失败晚到时，若用户已重新登录（代际已变），不能清掉新会话
  if (epoch !== undefined && epoch !== getSessionEpoch()) return
  clearAuthTokens()

  if (
    typeof window !== 'undefined' &&
    window.location.pathname !== '/login'
  ) {
    window.location.replace('/login')
  }
}


// 下载类请求（responseType blob）出错时，后端业务错误 JSON 被包成 Blob，
// 解析回对象，前端才能显示中文 message 而不是 axios 英文原文。
async function normalizeBlobError(error: AxiosError): Promise<void> {
  const data = error.response?.data as unknown
  try {
    if (data instanceof Blob) {
      error.response!.data = JSON.parse(await data.text())
    } else if (data instanceof ArrayBuffer) {
      error.response!.data = JSON.parse(new TextDecoder().decode(data))
    }
  } catch { /* 非 JSON 错误体保持原样 */ }
}

// 请求自动携带 Access Token
http.interceptors.request.use((config) => {
  const token = getAccessToken()

  if (token) {
    config.headers.set('Authorization', `Bearer ${token}`)
  }

  return config
})

// 自动处理 401 和 Token 刷新
http.interceptors.response.use(
  (response) => response,

  async (error: AxiosError<ApiResponse<unknown>>) => {
    await normalizeBlobError(error as AxiosError)
    const originalRequest = error.config as RetryConfig | undefined

    if (
      error.response?.status !== 401 ||
      !originalRequest ||
      originalRequest._retry ||
      isAuthEndpoint(originalRequest.url)
    ) {
      return Promise.reject(error)
    }

    const epoch = getSessionEpoch()
    const failedAuthorization = originalRequest.headers?.get?.('Authorization')
    const failedAccessToken =
      typeof failedAuthorization === 'string'
        ? failedAuthorization.replace(/^Bearer\s+/i, '')
        : undefined
    const currentAccessToken = getAccessToken()

    // 并发 401：本请求发出后已有其他请求完成刷新，直接用新令牌重发，
    // 不再拿后继 refreshToken 做无意义的二次轮换
    if (
      currentAccessToken &&
      failedAccessToken &&
      currentAccessToken !== failedAccessToken
    ) {
      originalRequest._retry = true
      originalRequest.headers.set(
        'Authorization',
        `Bearer ${currentAccessToken}`
      )
      return http(originalRequest)
    }

    const oldRefreshToken = getRefreshToken()

    if (!oldRefreshToken) {
      redirectToLogin(epoch)
      return Promise.reject(error)
    }

    originalRequest._retry = true

    try {
      // 多个请求同时过期时，只执行一次刷新；但退出/重新登录后
      // 旧会话的在途刷新不能被新会话复用
      if (
        !refreshPromise ||
        refreshPromiseEpoch !== epoch ||
        refreshPromiseToken !== oldRefreshToken
      ) {
        refreshPromiseEpoch = epoch
        refreshPromiseToken = oldRefreshToken
        const promise: Promise<string> = refreshClient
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

            // 刷新期间已退出登录或重新登录：丢弃晚到的刷新结果，
            // 不把后继令牌写回本地（服务端由退出注销整个会话族兜底）
            if (epoch !== getSessionEpoch()) {
              throw new Error('会话已退出，丢弃晚到的刷新结果')
            }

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
            if (refreshPromise === promise) {
              refreshPromise = null
              refreshPromiseToken = null
            }
          })
        refreshPromise = promise
      }

      const newToken = await refreshPromise

      originalRequest.headers.set(
        'Authorization',
        `Bearer ${newToken}`
      )

      if (epoch !== getSessionEpoch()) {
        return Promise.reject(error)
      }

      return http(originalRequest)
    } catch (refreshError) {
      redirectToLogin(epoch)
      return Promise.reject(refreshError)
    }
  }
)
