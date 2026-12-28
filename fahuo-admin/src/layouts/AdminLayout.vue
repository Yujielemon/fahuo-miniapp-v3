<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, type MenuInstance } from 'element-plus'

import { ArrowDown, Bell, Expand, Fold, Search, SwitchButton } from '@element-plus/icons-vue'

import { http } from '../api/http'
import type { ApiResponse } from '../api/types'
import { useAuthStore } from '../stores/auth'
import { useBrandingStore } from '../stores/branding'
import { menuGroups, type MenuGroupConfig, type MenuItemConfig } from './menu'
import { useMenuBadges } from './useMenuBadges'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const branding = useBrandingStore()
const { badges } = useMenuBadges()

// ---------- 折叠状态：localStorage 记忆 + 窄屏自动折叠 ----------
const COLLAPSED_KEY = 'fahuo-admin-sidebar-collapsed'
const narrowQuery =
  typeof window !== 'undefined'
    ? window.matchMedia('(max-width: 768px)')
    : null

function storedCollapsed(): boolean {
  try {
    return window.localStorage.getItem(COLLAPSED_KEY) === '1'
  } catch {
    return false
  }
}

const collapsed = ref(storedCollapsed() || Boolean(narrowQuery?.matches))

function onBreakpointChange(event: MediaQueryListEvent): void {
  // 进入窄屏自动折叠；离开窄屏恢复用户记忆的折叠态。
  // 窄屏内手动展开优先，不被后续 resize 覆盖（仅在跨越断点时调整）。
  collapsed.value = event.matches ? true : storedCollapsed()
}

onMounted(() => {
  narrowQuery?.addEventListener('change', onBreakpointChange)
})

onBeforeUnmount(() => {
  narrowQuery?.removeEventListener('change', onBreakpointChange)
})

function toggleCollapsed(): void {
  collapsed.value = !collapsed.value
  try {
    window.localStorage.setItem(COLLAPSED_KEY, collapsed.value ? '1' : '0')
  } catch {
    // localStorage 不可用时仅本次会话生效
  }
}

// ---------- 菜单解析：标题/权限以路由 meta 为唯一来源 ----------
interface ResolvedItem extends MenuItemConfig {
  title: string
  permission?: string
}

interface ResolvedGroup extends Omit<MenuGroupConfig, 'items'> {
  items: ResolvedItem[]
}

const routeMetaByPath = computed(() => {
  const map = new Map<string, { title?: string; permission?: string }>()
  for (const record of router.getRoutes()) {
    if (record.path && record.meta?.title) {
      map.set(record.path, {
        title: record.meta.title as string,
        permission: record.meta.permission as string | undefined,
      })
    }
  }
  return map
})

const resolvedGroups = computed<ResolvedGroup[]>(() =>
  menuGroups
    .map((group) => ({
      ...group,
      items: group.items.flatMap((item) => {
        const meta = routeMetaByPath.value.get(item.path)
        if (!meta) {
          if (import.meta.env.DEV) {
            console.warn(`[menu] 菜单路径在路由中不存在，已跳过: ${item.path}`)
          }
          return []
        }
        return [{ ...item, title: meta.title || item.path, permission: meta.permission }]
      }),
    }))
    .filter((group) => group.items.length > 0),
)

// 组内任一页面有权限才显示组；无权限页面不渲染，整组为空不渲染组标题。
// 工作台（/dashboard）与系统管理（/system）无权限要求，恒显示（与改造前一致）。
const visibleGroups = computed<ResolvedGroup[]>(() =>
  resolvedGroups.value
    .map((group) => ({
      ...group,
      items: group.items.filter(
        (item) => !item.permission || auth.hasPermission(item.permission),
      ),
    }))
    .filter((group) => group.items.length > 0),
)

function itemBadge(item: ResolvedItem): number {
  return item.badge ? badges.value[item.badge] : 0
}

function groupBadge(group: ResolvedGroup): number {
  return group.items.reduce((sum, item) => sum + itemBadge(item), 0)
}

// ---------- 当前组展开 + 三级面包屑 ----------
const currentGroup = computed(() =>
  resolvedGroups.value.find((group) =>
    group.items.some((item) => item.path === route.path),
  ),
)

const menuRef = ref<MenuInstance>()

watch(
  () => currentGroup.value?.key,
  (key) => {
    // 默认展开当前组（用户定版）；不强制收起其他组，尊重手动展开。
    if (key && !collapsed.value) menuRef.value?.open(key)
  },
)

const pageTitle = computed(() => String(route.meta.title || '工作台'))

const displayName = computed(
  () => auth.user?.displayName || auth.user?.username || '管理员',
)

const roleLabel = computed(
  () => auth.user?.roles?.join('、') || '暂未分配角色',
)

// ---------- 顶栏订单搜索 ----------
const orderSearch = ref('')
const canSearchOrders = computed(() => auth.hasPermission('ORDER_READ'))

function submitOrderSearch(): void {
  const orderNo = orderSearch.value.trim()
  if (!orderNo) return
  void router.push({ path: '/orders', query: { orderNo } })
}

// ---------- 顶栏待处理提示：复用工作台 todos 接口，数字为待办总数 ----------
interface DashboardTodos {
  waitingShipment: number | null
  aftersalePending: number | null
  refundManual: number | null
  paymentReview: number | null
  lowStock: number | null
  labelUnknown: number | null
}

const todoTotal = ref(0)
let todoTimer: number | undefined
let todoInFlight = false

async function refreshTodoTotal(): Promise<void> {
  if (todoInFlight) return
  todoInFlight = true
  try {
    const { data } = await http.get<ApiResponse<DashboardTodos>>(
      '/v1/system/dashboard/todos',
    )
    if (data.code !== 'SUCCESS' || !data.data) return
    todoTotal.value = Object.values(data.data).reduce(
      (sum, value) => sum + (value ?? 0),
      0,
    )
  } catch {
    // 静默失败：保留旧徽标值，不影响顶栏使用
  } finally {
    todoInFlight = false
  }
}

onMounted(() => {
  void branding.loadAuthed()
  void refreshTodoTotal()
  todoTimer = window.setInterval(() => {
    if (document.visibilityState === 'visible') void refreshTodoTotal()
  }, 60_000)
})

onBeforeUnmount(() => {
  if (todoTimer !== undefined) window.clearInterval(todoTimer)
})

watch(
  () => route.path,
  () => {
    void refreshTodoTotal()
  },
)

function openTodos(): void {
  void router.push('/dashboard')
}

function handleUserCommand(command: string): void {
  if (command === 'logout') void handleLogout()
}

async function handleLogout(): Promise<void> {
  await auth.logout()
  ElMessage.success('已安全退出')
  await router.replace('/login')
}
</script>

<template>
  <el-container class="admin-shell">
    <el-aside :width="collapsed ? '72px' : '232px'" class="admin-aside">
      <div class="admin-brand">
        <div class="admin-brand-icon"><img v-if="branding.logoUrl" :src="branding.logoUrl" alt="" class="admin-brand-logo" /><span v-else>{{ branding.systemName.slice(0, 1) }}</span></div>
        <span v-if="!collapsed">{{ branding.systemName }}</span>
      </div>

      <el-menu
        ref="menuRef"
        :default-active="route.path"
        :default-openeds="currentGroup ? [currentGroup.key] : []"
        :collapse="collapsed"
        :collapse-transition="false"
        router
        class="admin-menu"
      >
        <el-sub-menu
          v-for="group in visibleGroups"
          :key="group.key"
          :index="group.key"
        >
          <template #title>
            <el-icon><component :is="group.icon" /></el-icon>
            <span class="menu-group-title">{{ group.title }}</span>
            <el-badge
              v-if="!collapsed && groupBadge(group) > 0"
              :key="groupBadge(group)"
              :value="groupBadge(group)"
              :max="99"
              class="menu-badge"
            />
            <span
              v-else-if="collapsed && groupBadge(group) > 0"
              class="menu-badge-dot"
            />
          </template>

          <el-menu-item
            v-for="item in group.items"
            :key="item.path"
            :index="item.path"
          >
            <el-icon><component :is="item.icon" /></el-icon>
            <template #title>
              <span class="menu-item-title">{{ item.title }}</span>
              <el-badge
                v-if="itemBadge(item) > 0"
                :key="itemBadge(item)"
                :value="itemBadge(item)"
                :max="99"
                class="menu-badge"
              />
            </template>
          </el-menu-item>
        </el-sub-menu>
      </el-menu>

      <div v-if="!collapsed" class="aside-footer">FAHUO V3.0</div>
    </el-aside>

    <el-container class="admin-main">
      <el-header class="admin-header">
        <div class="header-left">
          <el-button text @click="toggleCollapsed">
            <el-icon size="20">
              <Expand v-if="collapsed" />
              <Fold v-else />
            </el-icon>
          </el-button>

          <el-breadcrumb separator="/">
            <el-breadcrumb-item>{{ pageTitle }}</el-breadcrumb-item>
          </el-breadcrumb>

          <el-input
            v-if="canSearchOrders"
            v-model="orderSearch"
            class="order-search"
            placeholder="输入订单号搜索"
            clearable
            @keyup.enter="submitOrderSearch"
          >
            <template #prefix>
              <el-icon><Search /></el-icon>
            </template>
          </el-input>
        </div>

        <div class="header-right">
          <el-badge
            :key="todoTotal"
            :value="todoTotal"
            :max="99"
            :hidden="todoTotal <= 0"
            class="todo-badge"
          >
            <el-button
              text
              circle
              :title="todoTotal > 0 ? `待处理事项 ${todoTotal} 项` : '暂无待处理事项'"
              @click="openTodos"
            >
              <el-icon size="20"><Bell /></el-icon>
            </el-button>
          </el-badge>

          <el-dropdown trigger="click" @command="handleUserCommand">
            <div class="user-info user-trigger">
              <el-avatar :size="34">
                {{ displayName.slice(0, 1) }}
              </el-avatar>

              <div class="user-text">
                <strong>{{ displayName }}</strong>
                <span>{{ roleLabel }}</span>
              </div>

              <el-icon class="user-arrow"><ArrowDown /></el-icon>
            </div>

            <template #dropdown>
              <el-dropdown-menu class="user-menu">
                <div class="user-menu-info">
                  <strong>{{ displayName }}</strong>
                  <span>账号：{{ auth.user?.username || '-' }}</span>
                  <span>角色：{{ roleLabel }}</span>
                  <span>商户编码：{{ auth.user?.merchantCode ?? '-' }}</span>
                </div>
                <el-dropdown-item command="logout" divided>
                  <el-icon><SwitchButton /></el-icon>
                  退出登录
                </el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
        </div>
      </el-header>

      <el-main class="admin-content">
        <router-view v-slot="{ Component }">
          <transition name="page-fade" mode="out-in">
            <component :is="Component" :key="route.path" />
          </transition>
        </router-view>
      </el-main>

      <el-footer class="admin-footer">
        发货小程序 V3.0 · 商家管理后台
      </el-footer>
    </el-container>
  </el-container>
</template>

<style scoped lang="scss">
.admin-shell {
  height: 100vh;
  overflow: hidden;
}

.admin-aside {
  display: flex;
  flex-direction: column;
  height: 100vh;
  overflow: hidden;
  background: var(--admin-sidebar);
  transition: width 0.2s;
}

.admin-brand {
  display: flex;
  align-items: center;
  gap: 12px;
  height: 64px;
  flex-shrink: 0;
  padding: 0 20px;
  color: white;
  font-size: 17px;
  font-weight: 700;
  white-space: nowrap;
}

.admin-brand-logo {
  width: 100%;
  height: 100%;
  object-fit: contain;
  border-radius: 9px;
}

.admin-brand-icon {
  display: grid;
  width: 34px;
  height: 34px;
  flex-shrink: 0;
  place-items: center;
  border-radius: 9px;
  background: var(--color-primary);
}

.admin-menu {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  overflow-x: hidden;
  border-right: none;
  background: transparent;
  scrollbar-width: thin;
  scrollbar-color: transparent transparent;

  &:hover {
    scrollbar-color: rgba(148, 163, 184, 0.45) transparent;
  }

  &::-webkit-scrollbar {
    width: 4px;
  }

  &::-webkit-scrollbar-thumb {
    background: transparent;
    border-radius: 4px;
  }

  &:hover::-webkit-scrollbar-thumb {
    background: rgba(148, 163, 184, 0.45);
  }

  &::-webkit-scrollbar-track {
    background: transparent;
  }

  :deep(.el-sub-menu__title),
  :deep(.el-menu-item) {
    color: var(--text-muted);
  }

  // 展开的二级子菜单区域与一级栏形成深浅区分
  :deep(.el-sub-menu .el-menu) {
    background: var(--admin-sidebar-sub);
  }

  :deep(.el-sub-menu__title),
  :deep(.el-menu-item) {
    transition: color 0.18s ease, background-color 0.18s ease, transform 0.18s ease;
  }

  :deep(.el-sub-menu__title:hover),
  :deep(.el-menu-item:hover) {
    color: white;
    background: var(--admin-sidebar-sub);
    transform: translateX(4px);
  }

  :deep(.el-menu-item.is-active) {
    color: white;
    background: var(--color-primary);
    box-shadow: inset 3px 0 0 #3b82f6;
  }

  :deep(.el-menu-item.is-disabled) {
    opacity: 0.4;
  }

  // 折叠态徽标圆点定位到组图标右上角
  :deep(.el-sub-menu__title) {
    position: relative;
  }
}

.menu-group-title,
.menu-item-title {
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.menu-badge {
  display: inline-flex;
  align-items: center;
  align-self: center;
  margin-left: 8px;
  line-height: 1;

  :deep(.el-badge__content) {
    position: static;
    transform: none;
    border: none;
    animation: badge-bounce 0.45s cubic-bezier(0.34, 1.56, 0.64, 1);
  }
}

.menu-badge-dot {
  position: absolute;
  top: 12px;
  right: 14px;
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: var(--color-danger);
}

.aside-footer {
  flex-shrink: 0;
  padding: 20px;
  color: var(--text-muted);
  font-size: 11px;
  letter-spacing: 2px;
}

.admin-main {
  min-width: 0;
  height: 100vh;
  overflow: hidden;
  background: var(--bg-page);
}

.admin-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  height: 64px;
  flex-shrink: 0;
  padding: 0 24px;
  background: var(--bg-surface);
  border-bottom: 1px solid var(--border-default);
}

.header-left,
.header-right,
.user-info {
  display: flex;
  align-items: center;
}

.header-left {
  gap: 20px;
  min-width: 0;
}

.header-right {
  gap: 22px;
}

.order-search {
  width: 240px;

  :deep(.el-input__wrapper.is-focus) {
    box-shadow: 0 0 0 1px var(--color-primary) inset;
  }
}

.user-info {
  gap: 10px;
}

.user-trigger {
  cursor: pointer;
  outline: none;
}

.user-arrow {
  color: var(--text-muted);
  font-size: 12px;
}

.user-menu-info {
  display: flex;
  flex-direction: column;
  gap: 4px;
  min-width: 180px;
  padding: 8px 16px 4px;

  strong {
    color: var(--text-primary);
    font-size: 14px;
  }

  span {
    color: var(--text-muted);
    font-size: 12px;
  }
}

.user-text {
  display: flex;
  flex-direction: column;
  gap: 3px;

  strong {
    color: var(--text-primary);
    font-size: 13px;
  }

  span {
    color: var(--text-muted);
    font-size: 11px;
  }
}

.admin-content {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 24px;
}

.admin-footer {
  height: 44px;
  flex-shrink: 0;
  color: var(--text-muted);
  font-size: 12px;
  text-align: center;
}

@media (max-width: 768px) {
  .admin-header {
    padding: 0 12px;
  }

  .admin-content {
    padding: 14px;
  }

  .user-text,
  .header-left :deep(.el-breadcrumb),
  .order-search {
    display: none;
  }

  .header-right {
    gap: 8px;
  }

  .admin-aside {
    max-width: 72px;
  }
}
</style>

<style>
/* 待办角标数字变化弹跳（key 变化重挂时播放） */
@keyframes badge-bounce {
  0% { scale: 0.4; }
  55% { scale: 1.35; }
  100% { scale: 1; }
}
.todo-badge .el-badge__content {
  animation: badge-bounce 0.45s cubic-bezier(0.34, 1.56, 0.64, 1);
}
@media (prefers-reduced-motion: reduce) {
  .todo-badge .el-badge__content { animation: none; }
}
</style>
