import type { AxiosResponse } from 'axios'
import { http } from './http'

import type {
  ApiResponse,
  AuthTokenResponse,
  LoginPayload,
  UserProfile,
} from './types'

function unwrap<T>(response: AxiosResponse<ApiResponse<T>>): T {
  const result = response.data

  if (result.code !== 'SUCCESS') {
    throw new Error(result.message || '请求失败')
  }

  return result.data
}

export const authApi = {
  async login(payload: LoginPayload): Promise<AuthTokenResponse> {
    const response = await http.post<ApiResponse<AuthTokenResponse>>(
      '/v1/auth/login',
      payload
    )

    return unwrap(response)
  },

  async refresh(refreshToken: string): Promise<AuthTokenResponse> {
    const response = await http.post<ApiResponse<AuthTokenResponse>>(
      '/v1/auth/refresh',
      { refreshToken }
    )

    return unwrap(response)
  },

  async me(): Promise<UserProfile> {
    const response = await http.get<ApiResponse<UserProfile>>(
      '/v1/auth/me'
    )

    return unwrap(response)
  },

  async logout(refreshToken: string): Promise<void> {
    const response = await http.post<ApiResponse<null>>(
      '/v1/auth/logout',
      { refreshToken }
    )

    unwrap(response)
  },
}
