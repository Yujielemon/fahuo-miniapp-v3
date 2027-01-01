const env = require('../config/env')

const ACCESS_TOKEN_KEY = 'fahuo_consumer_access_token'
const REFRESH_TOKEN_KEY = 'fahuo_consumer_refresh_token'

let refreshPromise = null
let sessionEpoch = 0
// Epoch whose session was cleared because the credential was definitively
// invalid, so concurrent waiters of the same refresh still report
// authExpired instead of a generic session change.
let authClearedEpoch = -1

// Token strings poisoned by a clear whose storage removal failed: those
// exact strings stay unusable for this process even if still readable
// from storage. A different stored token is a newer session and wins.
let clearedTokenStrings = null

function poisonClearedTokens() {
  clearedTokenStrings = {
    access: wx.getStorageSync(ACCESS_TOKEN_KEY) || '',
    refresh: wx.getStorageSync(REFRESH_TOKEN_KEY) || '',
  }
}

function getAccessToken() {
  const stored = wx.getStorageSync(ACCESS_TOKEN_KEY) || ''
  if (clearedTokenStrings && stored && stored === clearedTokenStrings.access) return ''
  return stored
}

function getRefreshToken() {
  const stored = wx.getStorageSync(REFRESH_TOKEN_KEY) || ''
  if (clearedTokenStrings && stored && stored === clearedTokenStrings.refresh) return ''
  return stored
}

// Read-only session generation. A same-session token rotation (refresh)
// keeps the epoch, while login (storeAuthSession) and logout/clear bump
// it, so pages can tell legitimate rotation apart from an account switch
// instead of comparing access-token strings.
function getSessionEpoch() {
  return sessionEpoch
}

// The access/refresh pair must never be a mix of two accounts. Storage
// writes are not atomic, so snapshot the old pair first: if either write
// fails, roll back to the snapshot; if the rollback also fails, remove
// both keys and poison the in-memory view so no half-written pair can be
// used. The epoch only advances after a fully successful store.
function writeAuthSession(session) {
  if (!session || !session.accessToken || !session.refreshToken) {
    throw new Error('服务器未返回完整登录凭证')
  }
  const oldAccess = wx.getStorageSync(ACCESS_TOKEN_KEY)
  const oldRefresh = wx.getStorageSync(REFRESH_TOKEN_KEY)
  try {
    wx.setStorageSync(ACCESS_TOKEN_KEY, session.accessToken)
    wx.setStorageSync(REFRESH_TOKEN_KEY, session.refreshToken)
  } catch (writeError) {
    try {
      if (oldAccess) wx.setStorageSync(ACCESS_TOKEN_KEY, oldAccess)
      else wx.removeStorageSync(ACCESS_TOKEN_KEY)
      if (oldRefresh) wx.setStorageSync(REFRESH_TOKEN_KEY, oldRefresh)
      else wx.removeStorageSync(REFRESH_TOKEN_KEY)
    } catch (_) {
      try { wx.removeStorageSync(ACCESS_TOKEN_KEY) } catch (_) {}
      try { wx.removeStorageSync(REFRESH_TOKEN_KEY) } catch (_) {}
      poisonClearedTokens()
    }
    throw writeError
  }
  clearedTokenStrings = null
}

function storeAuthSession(session) {
  writeAuthSession(session)
  sessionEpoch++
  refreshPromise = null
}

// Store only if the session generation is still the one the login was
// started under. A delayed auto-login (share entry) must never overwrite
// a session established meanwhile, nor resurrect one after logout.
// Returns true when stored.
function storeAuthSessionIfEpoch(session, epoch) {
  if (epoch !== sessionEpoch) return false
  storeAuthSession(session)
  return true
}

function clearAuthSession() {
  sessionEpoch++
  refreshPromise = null
  let removalFailed = false
  try { wx.removeStorageSync(ACCESS_TOKEN_KEY) } catch (_) { removalFailed = true }
  try { wx.removeStorageSync(REFRESH_TOKEN_KEY) } catch (_) { removalFailed = true }
  // Only a failed removal needs the in-memory poison; a clean clear
  // leaves nothing behind to resurrect.
  if (removalFailed) poisonClearedTokens()
}

// Only an explicit credential rejection ends the session. Network failure,
// timeout, 429 and 5xx say nothing about the refresh token, so the session
// is kept and the user is asked to retry. A plain 403 (permission) is never
// treated as token expiry anywhere in this module.
function isDefinitiveAuthFailure(error) {
  if (!error) return false
  if (error.noRefreshToken) return true
  if (error.statusCode === 401) return true
  return error.code === 'CONSUMER_REFRESH_INVALID' || error.code === 'CUSTOMER_ACCOUNT_DISABLED'
}

function authExpiredError(write, epoch) {
  const error = new Error(write
    ? '登录状态已失效，请重新登录后核对订单状态，再决定是否操作'
    : '登录状态已失效，请重新登录')
  error.statusCode = 401
  error.authExpired = true
  if (epoch !== undefined) error.sessionEpoch = epoch
  return error
}

function authTransientError(cause, epoch) {
  const error = new Error('网络异常，登录状态暂时无法确认，请检查网络后重试')
  error.authTransient = true
  if (epoch !== undefined) error.sessionEpoch = epoch
  if (cause) error.cause = cause
  return error
}

function sessionChangedError(original, epoch) {
  const error = original instanceof Error ? original : new Error('登录状态已变化')
  error.sessionChanged = true
  if (epoch !== undefined) error.sessionEpoch = epoch
  return error
}

function sendRequest(options) {
  const baseUrl = env.apiBaseUrl
  if (!baseUrl) {
    return Promise.reject(new Error('尚未配置 API 地址，请先设置 miniprogram/config/env.js'))
  }

  const header = {
    'Content-Type': 'application/json',
    ...(options.header || {})
  }
  if (!options.skipAuthHeader) {
    const accessToken = getAccessToken()
    if (accessToken) header.Authorization = 'Bearer ' + accessToken
  }

  return new Promise((resolve, reject) => {
    wx.request({
      url: baseUrl.replace(/\/$/, '') + options.url,
      method: options.method || 'GET',
      data: options.data || {},
      header,
      timeout: options.timeout || 15000,
      success(response) {
        const body = response.data || {}
        if (response.statusCode >= 200 && response.statusCode < 300) {
          resolve(body)
          return
        }
        const error = new Error(body.message || '请求失败，请稍后重试')
        error.statusCode = response.statusCode
        error.code = body.code || ''
        reject(error)
      },
      fail(error) {
        const failure = new Error(error.errMsg || '网络连接失败')
        failure.networkFailure = true
        reject(failure)
      }
    })
  })
}

function refreshSession() {
  if (refreshPromise) return refreshPromise

  const refreshToken = getRefreshToken()
  if (!refreshToken) {
    const error = new Error('登录状态已失效，请重新登录')
    error.noRefreshToken = true
    return Promise.reject(error)
  }

  const epoch = sessionEpoch
  const pending = sendRequest({
    url: '/auth/wechat/refresh',
    method: 'POST',
    data: { refreshToken },
    skipAuthHeader: true
  }).then((response) => {
    if (response.code !== 'SUCCESS' || !response.data) {
      const error = new Error(response.message || '登录状态暂时无法确认，请稍后重试')
      error.code = response.code || ''
      throw error
    }
    if (epoch !== sessionEpoch || refreshToken !== getRefreshToken()) {
      throw sessionChangedError(new Error('登录状态已变化'), epoch)
    }
    writeAuthSession(response.data)
    return response
  }).finally(() => {
    if (refreshPromise === pending) refreshPromise = null
  })
  refreshPromise = pending
  return pending
}

function sendUpload(options) {
  const baseUrl = env.apiBaseUrl
  if (!baseUrl) return Promise.reject(new Error('尚未配置 API 地址，请先设置 miniprogram/config/env.js'))
  if (!options.filePath) return Promise.reject(new Error('请选择要上传的图片'))

  const header = { ...(options.header || {}) }
  if (!options.skipAuthHeader) {
    const accessToken = getAccessToken()
    if (accessToken) header.Authorization = 'Bearer ' + accessToken
  }

  return new Promise((resolve, reject) => {
    wx.uploadFile({
      url: baseUrl.replace(/\/$/, '') + options.url,
      filePath: options.filePath,
      name: options.name || 'file',
      formData: options.formData || {},
      header,
      timeout: options.timeout || 30000,
      success(response) {
        let body = response.data || {}
        if (typeof body === 'string') {
          try { body = JSON.parse(body) } catch (_) {
            const error = new Error('服务器返回格式异常')
            error.statusCode = response.statusCode
            reject(error)
            return
          }
        }
        if (response.statusCode >= 200 && response.statusCode < 300) {
          resolve(body)
          return
        }
        const error = new Error(body.message || '文件上传失败，请稍后重试')
        error.statusCode = response.statusCode
        error.code = body.code || ''
        reject(error)
      },
      fail(error) {
        const failure = new Error(error.errMsg || '图片上传失败，请检查网络')
        failure.networkFailure = true
        reject(failure)
      }
    })
  })
}

// Shared 401 handling for request() and uploadFile().
// - One refresh per session: concurrent 401s share refreshPromise, and a
//   late 401 sent with an already-rotated token retries once with the
//   current token instead of refreshing again.
// - Logout / account switch (epoch change) makes every late response inert:
//   it never clears, overwrites or resends under the new session.
// - skipAuthRefresh writes are never replayed. With recoverSessionOn401 the
//   session alone is recovered (or definitively cleared) and the caller is
//   told to verify state and let the user decide whether to act again.
function handleUnauthorized(settings, epoch, usedToken, send, original) {
  if (epoch !== sessionEpoch) throw sessionChangedError(original, epoch)
  const write = !!settings.skipAuthRefresh
  const currentToken = getAccessToken()
  const rotated = !!usedToken && !!currentToken && currentToken !== usedToken

  const retryOnce = () => {
    const retryToken = getAccessToken()
    return send(settings).catch((error) => {
      if (error.statusCode !== 401) throw error
      if (epoch !== sessionEpoch || getAccessToken() !== retryToken) {
        throw sessionChangedError(error, epoch)
      }
      // A freshly refreshed token rejected again: credential is dead.
      authClearedEpoch = epoch
      clearAuthSession()
      throw authExpiredError(false, epoch)
    })
  }

  if (rotated && !write) return retryOnce()

  if (write) {
    if (!settings.recoverSessionOn401 || !usedToken) throw original
    if (rotated) {
      const error = new Error('登录状态已恢复，请核对订单状态后重新操作')
      error.statusCode = 401
      error.sessionRecovered = true
      error.sessionEpoch = epoch
      throw error
    }
    return refreshSession().then(() => {
      if (epoch !== sessionEpoch) throw sessionChangedError(original, epoch)
      const error = new Error('登录状态已恢复，请核对订单状态后重新操作')
      error.statusCode = 401
      error.sessionRecovered = true
      error.sessionEpoch = epoch
      throw error
    }, (refreshError) => {
      if (epoch !== sessionEpoch && authClearedEpoch !== epoch) {
        throw sessionChangedError(original, epoch)
      }
      if (isDefinitiveAuthFailure(refreshError)) {
        if (epoch === sessionEpoch) {
          authClearedEpoch = epoch
          clearAuthSession()
        }
        throw authExpiredError(true, epoch)
      }
      throw authTransientError(refreshError, epoch)
    })
  }

  return refreshSession().then(() => {
    if (epoch !== sessionEpoch) throw sessionChangedError(original, epoch)
    return retryOnce()
  }, (refreshError) => {
    if (epoch !== sessionEpoch && authClearedEpoch !== epoch) {
      throw sessionChangedError(original, epoch)
    }
    if (isDefinitiveAuthFailure(refreshError)) {
      if (epoch === sessionEpoch) {
        authClearedEpoch = epoch
        clearAuthSession()
      }
      throw authExpiredError(false, epoch)
    }
    throw authTransientError(refreshError, epoch)
  })
}

function withAuthRecovery(settings, send) {
  const epoch = sessionEpoch
  const usedToken = settings.skipAuthHeader ? '' : getAccessToken()
  return send(settings).catch((error) => {
    const isWechatAuthEndpoint = String(settings.url || '').startsWith('/auth/wechat/')
    if (error.statusCode !== 401 || settings.skipAuthHeader || isWechatAuthEndpoint) {
      throw error
    }
    return handleUnauthorized(settings, epoch, usedToken, send, error)
  })
}

function uploadFile(options) {
  return withAuthRecovery(options || {}, sendUpload)
}

function request(options) {
  return withAuthRecovery(options || {}, sendRequest)
}

module.exports = {
  request,
  uploadFile,
  storeAuthSession,
  storeAuthSessionIfEpoch,
  clearAuthSession,
  getAccessToken,
  getRefreshToken,
  getSessionEpoch
}
