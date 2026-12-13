export interface ApiResponse<T> {
  code: string
  message: string
  data: T
  timestamp?: string
}

export interface UserProfile {
  staffId: number
  merchantId: number
  merchantCode: string
  username: string
  displayName: string
  roles: string[]
  permissions: string[]
}

export interface AuthTokenResponse {
  tokenType: string
  accessToken: string
  expiresIn: number
  refreshToken: string
  refreshExpiresIn: number
  user: UserProfile
}

export interface LoginPayload {
  merchantCode: string
  username: string
  password: string
}
