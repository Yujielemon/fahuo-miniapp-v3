import { computed, ref } from 'vue'
import { defineStore } from 'pinia'

import { authApi } from '../api/auth'

import {
  clearAuthTokens,
  getAccessToken,
  getRefreshToken,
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

      if (refreshedUser) {
        user.value = refreshedUser
      }
    })
  }

  async function login(payload: LoginPayload): Promise<void> {
    loading.value = true

    try {
      const result = await authApi.login(payload)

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

    try {
      const result = await authApi.refresh(refreshToken)
      applyAuthResult(result)
    } catch {
      clearAuthTokens()
      user.value = null
    } finally {
      loading.value = false
    }
  }

  async function logout(): Promise<void> {
    const refreshToken = getRefreshToken()

    try {
      if (refreshToken && getAccessToken()) {
        await authApi.logout(refreshToken)
      }
    } catch (error) {
      console.warn('退出登录请求未成功完成', error)
    } finally {
      clearAuthTokens()
      user.value = null
      initialized.value = true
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
