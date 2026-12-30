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

  // 在途任务登记（P0-10）：同一会话的并发恢复只发一次请求、所有调用方
  // 等同一 Promise；登录进行中时恢复等待登录结果再决定，不提前按未登录
  // 处理。任务以会话代际+刷新凭证标识，退出/重新登录后旧任务不再被复用，
  // 其晚到结果与 finally 也不能覆盖或重置新会话的状态。
  // 注意与 http.ts 的 401 自动刷新互不等待：那边走独立 refreshClient，
  // 这里等的是 authApi 调用本身，不存在相互等待的环。
  let restoreTask: {
    epoch: number
    refreshToken: string
    promise: Promise<void>
  } | null = null
  let loginTask: {
    epoch: number
    promise: Promise<void>
  } | null = null

  // loading 只由最后开始的操作持有：旧任务 finally 不得清掉新操作的
  // loading（恢复/登录交错时），登出则直接接管并清掉。
  let loadingOwner = 0
  let operationSeq = 0

  // 会话失效信号（P0-10 复审）：退出/重新登录使旧任务作废时，仅清空
  // 登记引用唤不醒已经在 await 旧任务的导航，它们仍会被旧请求阻塞。
  // 因此每次会话代际变化都广播一次信号，等待方被唤醒后重新判断
  // 当前会话（已退出→跳登录、新登录→等新登录），不再等旧请求。
  // 信号在新状态完全就绪（新登录已登记/退出状态已落定）后才发出，
  // 等待方醒来看到的必然是新会话。
  function createSessionChangeSignal(): {
    promise: Promise<void>
    resolve: () => void
  } {
    let resolve!: () => void
    const promise = new Promise<void>((res) => {
      resolve = res
    })
    return { promise, resolve }
  }
  let sessionChangeSignal = createSessionChangeSignal()

  function signalSessionChange(): void {
    const signal = sessionChangeSignal
    sessionChangeSignal = createSessionChangeSignal()
    signal.resolve()
  }

  // 等当前代际的任务完成，或等会话失效信号先到（旧任务被退出/新登录
  // 取代）。调用方醒来后必须重新判断当前会话，不能直接用旧结果。
  // 任务失败不在此抛错：登录失败由登录调用方处理，恢复失败已在任务内收尾。
  async function waitTaskOrSessionChange(
    taskPromise: Promise<void>
  ): Promise<void> {
    const signal = sessionChangeSignal.promise
    await Promise.race([taskPromise.catch(() => undefined), signal])
  }

  // 经函数读取，避免 TS 按闭包创建时的流程把 loginTask 窄化为 null
  function currentLoginTask() {
    return loginTask
  }

  function beginLoading(): number {
    const id = ++operationSeq
    loadingOwner = id
    loading.value = true
    return id
  }

  function endLoading(id: number): void {
    if (loadingOwner !== id) return
    loadingOwner = 0
    loading.value = false
  }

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
    const operation = beginLoading()
    // 新登录作废旧会话的在途刷新/登录
    invalidateAuthSession()
    const epoch = getSessionEpoch()
    // 解除旧恢复登记：旧任务的 finally 以条目身份比对，
    // 不会清掉之后登记的新任务
    restoreTask = null

    // 登记条目先建好，闭包 finally 以条目身份比对，不清掉更新的任务
    const entry: { epoch: number; promise: Promise<void> } = {
      epoch,
      promise: Promise.resolve(),
    }
    const task = (async (): Promise<void> => {
      try {
        const result = await authApi.login(payload)

        if (epoch !== getSessionEpoch()) return
        applyAuthResult(result)
        initialized.value = true
      } finally {
        endLoading(operation)
        if (loginTask === entry) loginTask = null
      }
    })()
    entry.promise = task
    loginTask = entry
    // 新登录已登记后再广播失效：等旧恢复/旧登录的导航被唤醒，
    // 重新判断后改为等待本次登录，不被旧请求阻塞
    signalSessionChange()
    return task
  }

  // 浏览器刷新后使用 Refresh Token 恢复登录状态
  // 循环重新判断当前会话：只等待当前代际的登录/恢复任务；等待期间
  // 会话失效（退出/重新登录）则被信号唤醒，按新会话重新决定，
  // 不被旧请求的成败或完成时机阻塞。
  async function restoreSession(): Promise<void> {
    for (;;) {
      const epoch = getSessionEpoch()

      // 当前代际登录进行中：等登录结果出来再决定。登录不等待恢复，
      // 无死环。旧代际的登录登记已被退出/新登录解除，绝不等待；
      // 登录失败后刷新凭证已被作废，下面的无凭证分支会正常收尾。
      const pendingLogin = currentLoginTask()
      if (pendingLogin && pendingLogin.epoch === epoch) {
        await waitTaskOrSessionChange(pendingLogin.promise)
        continue
      }

      if (initialized.value) return

      const refreshToken = getRefreshToken()

      if (!refreshToken) {
        clearAuthTokens()
        user.value = null
        initialized.value = true
        return
      }

      // 同一会话已有恢复在途：所有调用方等同一任务，
      // 不重复发请求，也不提前按未登录决定路由
      if (
        !restoreTask ||
        restoreTask.epoch !== epoch ||
        restoreTask.refreshToken !== refreshToken
      ) {
        const operation = beginLoading()
        const entry: {
          epoch: number
          refreshToken: string
          promise: Promise<void>
        } = { epoch, refreshToken, promise: Promise.resolve() }
        const task = (async (): Promise<void> => {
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
            // 只有仍是当前会话时才标记初始化完成；被退出取代时登出
            // 已标记，被新登录取代时等登录结果标记，旧 finally 不得
            // 提前置位，也不再替等待方等待新登录（等待方已被失效
            // 信号唤醒并自行重新判断）
            if (epoch === getSessionEpoch()) {
              initialized.value = true
            }
            endLoading(operation)
            if (restoreTask === entry) restoreTask = null
          }
        })()
        entry.promise = task
        restoreTask = entry
      }

      await waitTaskOrSessionChange(restoreTask.promise)
      // 任务完成且仍是当前会话：下一轮命中 initialized 返回；
      // 会话已失效：下一轮按新会话（退出/新登录）重新判断
    }
  }

  async function logout(): Promise<void> {
    const refreshToken = getRefreshToken()

    // 先作废本地会话代际并清空令牌：在途刷新的晚到结果会被丢弃，
    // 退出请求也不再携带可能已过期的 accessToken。
    // 服务端凭 refreshToken 注销整个会话族（含并发刷新产生的后继令牌），
    // 因此 accessToken 已过期时退出同样有效，且不影响其他设备。
    invalidateAuthSession()
    // 解除旧登录/恢复登记：退出后的新导航不得再等待旧任务；
    // 旧任务 finally 以条目身份比对，不会清掉之后的新登记
    loginTask = null
    restoreTask = null
    user.value = null
    initialized.value = true
    // 登出接管 loading：在途恢复/登录的 finally 不得再改它，
    // 也不让登录按钮的 loading 被在途恢复挂住
    loadingOwner = 0
    loading.value = false
    // 退出状态落定后广播失效：已在等待旧登录/旧恢复的导航立即被
    // 唤醒并按已退出重新判断，不等旧请求、也不等服务端注销返回
    signalSessionChange()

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
