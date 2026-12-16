import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'

import { http } from '../api/http'
import type { ApiResponse } from '../api/types'
import { useAuthStore } from '../stores/auth'
import type { MenuBadgeKey } from './menu'

/**
 * 左侧菜单待办徽标（V51）。
 *
 * 数据源复用现有经营分析快照接口，不新增后端接口：
 * GET /v1/admin/analytics/dashboard（后端要求 ANALYTICS_READ）。
 * 无 ANALYTICS_READ 权限时不拉取、不显示，避免无权限账号报错。
 * 拉取失败静默：保留旧值，不弹错，菜单照常可用。
 * 挂载拉一次 + 每 60 秒轮询（页面不可见时暂停）+ 路由切换时刷新。
 *
 * 分享单待审核徽标（sharePendingReview）：优先取快照同名字段；
 * 快照未提供时，有 SHARE_ORDER_REVIEW 权限则查分享单列表 total 兜底。
 */
interface AnalyticsSnapshot {
  waitingShipment: number
  pendingRefunds: number
  paymentReview: number
  sharePendingReview?: number
  inventory: { lowStock: number }
}

export type MenuBadges = Record<MenuBadgeKey, number>

const EMPTY: MenuBadges = {
  waitingShipment: 0,
  pendingRefunds: 0,
  paymentReview: 0,
  lowStock: 0,
  sharePendingReview: 0,
}

function todayShanghai(): string {
  const parts = new Intl.DateTimeFormat('en-CA', {
    timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit',
  }).formatToParts(new Date())
  const value = (type: string) => parts.find(p => p.type === type)?.value || ''
  return `${value('year')}-${value('month')}-${value('day')}`
}

export function useMenuBadges() {
  const auth = useAuthStore()
  const route = useRoute()
  const badges = ref<MenuBadges>({ ...EMPTY })
  let timer: number | undefined
  let inFlight = false

  async function refreshSharePending(snapshotValue?: number) {
    if (typeof snapshotValue === 'number') {
      badges.value = { ...badges.value, sharePendingReview: snapshotValue }
      return
    }
    if (!auth.hasPermission('SHARE_ORDER_REVIEW')) return
    try {
      const { data } = await http.get<ApiResponse<{ total: number }>>(
        '/v1/admin/share-orders',
        { params: { status: 'PENDING_REVIEW', page: 1, pageSize: 1 } },
      )
      if (data.code === 'SUCCESS' && data.data) {
        badges.value = { ...badges.value, sharePendingReview: data.data.total || 0 }
      }
    } catch { /* 静默保留旧值 */ }
  }

  async function refresh() {
    if (inFlight) return
    if (!auth.hasPermission('ANALYTICS_READ')) {
      void refreshSharePending()
      return
    }
    inFlight = true
    try {
      const today = todayShanghai()
      const { data } = await http.get<ApiResponse<AnalyticsSnapshot>>(
        '/v1/admin/analytics/dashboard',
        { params: { from: today, to: today } },
      )
      if (data.code !== 'SUCCESS' || !data.data) return
      badges.value = {
        waitingShipment: data.data.waitingShipment || 0,
        pendingRefunds: data.data.pendingRefunds || 0,
        paymentReview: data.data.paymentReview || 0,
        lowStock: data.data.inventory?.lowStock || 0,
        sharePendingReview: badges.value.sharePendingReview,
      }
      void refreshSharePending(data.data.sharePendingReview)
    } catch { /* 静默保留旧值 */ } finally { inFlight = false }
  }

  function tick() {
    if (document.visibilityState === 'visible') void refresh()
  }

  watch(
    () => route.path,
    () => { void refresh() },
  )

  onMounted(() => {
    void refresh()
    timer = window.setInterval(tick, 60_000)
  })

  onBeforeUnmount(() => {
    if (timer !== undefined) window.clearInterval(timer)
  })

  return { badges }
}
