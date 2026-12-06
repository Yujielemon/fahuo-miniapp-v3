import axios from 'axios'

interface ApiError {
  code?: string
  message?: string
}

export function getErrorMessage(error: unknown): string {
  if (axios.isAxiosError<ApiError>(error)) {
    return (
      error.response?.data?.message ||
      error.message ||
      '网络请求失败'
    )
  }

  if (error instanceof Error) {
    return error.message
  }

  return '系统异常，请稍后重试'
}
