import { computed, ref } from 'vue'
import { defineStore } from 'pinia'

import { authApi } from '../api/auth'

import {
  clearAuthTokens,
  getAccessToken,
  getRefreshToken,
  getSessionEpoch,
  invalidateAuthSession,
  setAccessToken,
  setRefreshToken,
} from '../api/auth-token'

import type {
  LoginPayload,
  UserProfile,
} from '../api/types'

export const useAuthStore = defineStore('auth', () => {
  const user = ref<UserProfile | null>(null)
  const loading = ref(false)
  const initialized = ref(false)

  const isAuthenticated = computed(
    () => Boolean(user.value && getAccessToken())
  )

  function applyAuthResult(result: {
    accessToken: string
    refreshToken: string
    user: UserProfile
  }): void {
    setAccessToken(result.accessToken)
    setRefreshToken(result.refreshToken)
    user.value = result.user
  }

  // 接收 Axios 自动刷新后的最新用户资料
  if (typeof window !== 'undefined') {
    window.addEventListener('fahuo:auth-refreshed', (event) => {
      const refreshedUser = (
        event as CustomEvent<UserProfile>
      ).detail

      // 退出后晚到的刷新事件不能把用户资料写回
      if (refreshedUser && getAccessToken()) {
        user.value = refreshedUser
      }
    })
  }

  async function login(payload: LoginPayload): Promise<void> {
    loading.value = true
    // 新登录作废旧会话的在途刷新
    invalidateAuthSession()
    const epoch = getSessionEpoch()

    try {
      const result = await authApi.login(payload)

      if (epoch !== getSessionEpoch()) return
      applyAuthResult(result)
      initialized.value = true
    } finally {
      loading.value = false
    }
  }

  // 浏览器刷新后使用 Refresh Token 恢复登录状态
  async function restoreSession(): Promise<void> {
    if (initialized.value) return

    initialized.value = true

    const refreshToken = getRefreshToken()

    if (!refreshToken) {
      clearAuthTokens()
      user.value = null
      return
    }

    loading.value = true
    const epoch = getSessionEpoch()

    try {
      const result = await authApi.refresh(refreshToken)
      // 恢复期间已退出/重新登录，晚到的刷新结果丢弃
      if (epoch !== getSessionEpoch()) return
      applyAuthResult(result)
    } catch {
      if (epoch !== getSessionEpoch()) return
      clearAuthTokens()
      user.value = null
    } finally {
      loading.value = false
    }
  }

  async function logout(): Promise<void> {
    const refreshToken = getRefreshToken()

    // 先作废本地会话代际并清空令牌：在途刷新的晚到结果会被丢弃，
    // 退出请求也不再携带可能已过期的 accessToken。
    // 服务端凭 refreshToken 注销整个会话族（含并发刷新产生的后继令牌），
    // 因此 accessToken 已过期时退出同样有效，且不影响其他设备。
    invalidateAuthSession()
    user.value = null
    initialized.value = true

    if (!refreshToken) return

    try {
      await authApi.logout(refreshToken)
    } catch (error) {
      // 网络抖动时重试一次，尽量确保服务端会话族被注销
      try {
        await authApi.logout(refreshToken)
      } catch {
        console.warn('退出登录请求未成功完成', error)
      }
    }
  }

  function hasPermission(permission: string): boolean {
    return user.value?.permissions.includes(permission) ?? false
  }

  function hasAnyPermission(permissions: string[]): boolean {
    return permissions.some(hasPermission)
  }

  return {
    user,
    loading,
    initialized,
    isAuthenticated,
    login,
    logout,
    restoreSession,
    hasPermission,
    hasAnyPermission,
  }
})
