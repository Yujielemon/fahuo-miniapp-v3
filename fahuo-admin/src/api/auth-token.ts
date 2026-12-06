const REFRESH_TOKEN_KEY = 'fahuo_admin_refresh_token'

let accessToken: string | null = null

function getStorage(): Storage | null {
  if (typeof window === 'undefined') return null

  try {
    return window.sessionStorage
  } catch {
    return null
  }
}

export function getAccessToken(): string | null {
  return accessToken
}

export function setAccessToken(token: string | null): void {
  accessToken = token
}

export function getRefreshToken(): string | null {
  return getStorage()?.getItem(REFRESH_TOKEN_KEY) ?? null
}

export function setRefreshToken(token: string | null): void {
  const storage = getStorage()
  if (!storage) return

  if (token) {
    storage.setItem(REFRESH_TOKEN_KEY, token)
  } else {
    storage.removeItem(REFRESH_TOKEN_KEY)
  }
}

export function clearAuthTokens(): void {
  accessToken = null
  setRefreshToken(null)
}
