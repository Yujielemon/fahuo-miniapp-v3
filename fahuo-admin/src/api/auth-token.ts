const REFRESH_TOKEN_KEY = 'fahuo_admin_refresh_token'

let accessToken: string | null = null

// 会话代际：退出登录或重新登录时递增。异步刷新在开始时记下代际，
// 结果晚到时若代际已变，说明会话已被退出/替换，必须丢弃刷新结果，
// 不能把已退出的会话重新写回本地。
let sessionEpoch = 0

export function getSessionEpoch(): number {
  return sessionEpoch
}

export function invalidateAuthSession(): void {
  sessionEpoch += 1
  accessToken = null
  setRefreshToken(null)
}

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
