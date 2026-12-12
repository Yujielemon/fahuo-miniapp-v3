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
 */

interface AnalyticsSnapshot {
  waitingShipment: number
  pendingRefunds: number
  paymentReview: number
  inventory: { lowStock: number }
}

export type MenuBadges = Record<MenuBadgeKey, number>

const EMPTY: MenuBadges = {
  waitingShipment: 0,
  pendingRefunds: 0,
  paymentReview: 0,
  lowStock: 0,
}

function todayShanghai(): string {
  const parts = new Intl.DateTimeFormat('en-CA', {
    timeZone: 'Asia/Shanghai',
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
  }).formatToParts(new Date())
  const value = (type: string) =>
    parts.find((part) => part.type === type)?.value || ''
  return `${value('year')}-${value('month')}-${value('day')}`
}

export function useMenuBadges() {
  const auth = useAuthStore()
  const route = useRoute()
  const badges = ref<MenuBadges>({ ...EMPTY })
  let timer: number | undefined
  let inFlight = false

  async function refresh(): Promise<void> {
    if (inFlight || !auth.hasPermission('ANALYTICS_READ')) return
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
      }
    } catch {
      // 静默失败：保留旧徽标值，不影响菜单使用
    } finally {
      inFlight = false
    }
  }

  function tick(): void {
    if (document.visibilityState === 'visible') {
      void refresh()
    }
  }

  onMounted(() => {
    void refresh()
    timer = window.setInterval(tick, 60_000)
  })

  onBeforeUnmount(() => {
    if (timer !== undefined) window.clearInterval(timer)
  })

  watch(
    () => route.path,
    () => {
      void refresh()
    },
  )

  return { badges, refresh }
}
