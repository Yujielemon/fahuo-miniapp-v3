import axios from 'axios'

interface ApiError {
  code?: string
  message?: string
}

export function getErrorMessage(error: unknown): string {
  if (axios.isAxiosError<ApiError>(error)) {
    const backendMessage = error.response?.data?.message
    if (backendMessage) return backendMessage
    const status = error.response?.status
    if (!error.response) return '网络连接失败，请检查网络后重试'
    if (status === 401) return '登录已过期，请重新登录'
    if (status === 403) return '没有权限执行此操作'
    if (status === 404) return '请求的资源不存在'
    if (status && status >= 500) return '服务器异常，请稍后重试'
    return '请求失败，请稍后重试'
  }
  if (error instanceof Error) return error.message
  return '系统异常，请稍后重试'
}
