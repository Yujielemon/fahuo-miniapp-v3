<script setup lang="ts">
import { computed, ref, type Component } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import {
  House, Goods, User, Tickets, Van, Box, Wallet,
  DataAnalysis, Setting, SwitchButton, Search, Bell,
} from '@element-plus/icons-vue'
import { useAuthStore } from '../stores/auth'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const openGroup = ref<string | null>(null)
let closeTimer: ReturnType<typeof setTimeout> | undefined

const displayName = computed(
  () => auth.user?.displayName || auth.user?.username || '管理员'
)
const pageTitle = computed(() => String(route.meta.title || '工作台'))
const roleLabel = computed(
  () => auth.user?.roles?.join('、') || '暂未分配角色'
)

type MenuItem = { label: string; path?: string; icon?: Component; disabled?: boolean; hint?: string }\ntype MenuGroup = { key: string; label: string; icon: Component; items: MenuItem[] }\n\nconst menuGroups = computed<MenuGroup[]>(() => [
  {
    key: 'workspace',
    label: '工作台',
    icon: House,
    items: [{ label: '经营工作台', path: '/dashboard', icon: House }],
  },
  {
    key: 'products',
    label: '商品中心',
    icon: Goods,
    items: [
      ...(auth.hasPermission('PRODUCT_READ')
        ? [{ label: '商品管理', path: '/products', icon: Goods }]
        : []),
    ],
  },
  {
    key: 'customers',
    label: '客户中心',
    icon: User,
    items: [{ label: '客户管理', disabled: true, hint: '待开发' }],
  },
  {
    key: 'orders',
    label: '订单中心',
    icon: Tickets,
    items: [{ label: '订单管理', disabled: true, hint: '待开发' }],
  },
  {
    key: 'shipping',
    label: '发货中心',
    icon: Van,
    items: [{ label: '发货管理', disabled: true, hint: '待开发' }],
  },
  {
    key: 'warehouse',
    label: '仓储中心',
    icon: Box,
    items: [{ label: '仓库与库存', disabled: true, hint: '待开发' }],
  },
  {
    key: 'finance',
    label: '财务中心',
    icon: Wallet,
    items: [{ label: '财务管理', disabled: true, hint: '待开发' }],
  },
  {
    key: 'analytics',
    label: '数据中心',
    icon: DataAnalysis,
    items: [{ label: '经营分析', disabled: true, hint: '待开发' }],
  },
  {
    key: 'system',
    label: '系统管理',
    icon: Setting,
    items: [{ label: '系统设置', disabled: true, hint: '待开发' }],
  },
])

function openMenu(key: string): void {
  if (closeTimer) clearTimeout(closeTimer)
  openGroup.value = key
}
function scheduleClose(): void {
  if (closeTimer) clearTimeout(closeTimer)
  closeTimer = setTimeout(() => {
    openGroup.value = null
  }, 180)
}
function toggleMenu(key: string): void {
  // On desktop, hover opens the menu; clicking must not close it immediately.
  if (typeof window !== 'undefined' && !window.matchMedia('(max-width: 640px)').matches) {
    openGroup.value = key
    return
  }
  openGroup.value = openGroup.value === key ? null : key
}
function groupIsActive(group: MenuGroup): boolean {
  return group.items.some((item: { path?: string }) => item.path === route.path)
}
async function navigate(path?: string): Promise<void> {
  if (!path) return
  openGroup.value = null
  await router.push(path)
}
async function handleLogout(): Promise<void> {
  await auth.logout()
  ElMessage.success('已安全退出')
  await router.replace('/login')
}
</script>

<template>
  <div class="admin-shell">
    <header class="admin-header">
      <div class="brand">
        <div class="brand-icon">发</div>
        <span class="brand-name">发货管理系统</span>
      </div>

      <div class="header-tools">
        <el-button class="search-entry" text aria-label="全局搜索">
          <el-icon><Search /></el-icon>
          <span>搜索功能</span>
          <kbd>⌘ K</kbd>
        </el-button>
        <el-button text circle aria-label="消息通知">
          <el-icon><Bell /></el-icon>
        </el-button>
        <div class="user-info">
          <el-avatar :size="32">{{ displayName.slice(0, 1) }}</el-avatar>
          <div class="user-text">
            <strong>{{ displayName }}</strong>
            <span>{{ roleLabel }}</span>
          </div>
        </div>
        <el-button text type="danger" class="logout-button" @click="handleLogout">
          <el-icon><SwitchButton /></el-icon>
          退出
        </el-button>
      </div>
    </header>

    <nav class="top-navigation" aria-label="后台业务导航">
      <div
        v-for="group in menuGroups"
        :key="group.key"
        class="nav-group"
        :class="{ 'is-open': openGroup === group.key, 'is-active': groupIsActive(group) }"
        @mouseenter="openMenu(group.key)"
        @mouseleave="scheduleClose"
      >
        <button
          class="nav-trigger"
          type="button"
          :aria-expanded="openGroup === group.key"
          @click="toggleMenu(group.key)"
          @focus="openMenu(group.key)"
        >
          <el-icon><component :is="group.icon" /></el-icon>
          <span>{{ group.label }}</span>
          <span class="nav-caret">⌄</span>
        </button>

        <div v-if="openGroup === group.key" class="nav-dropdown">
          <div class="dropdown-heading">{{ group.label }}</div>
          <button
            v-for="item in group.items"
            :key="item.label"
            type="button"
            class="dropdown-item"
            :class="{ 'is-current': item.path === route.path, 'is-disabled': item.disabled }"
            :disabled="item.disabled"
            @click="navigate(item.path)"
          >
            <el-icon v-if="item.icon"><component :is="item.icon" /></el-icon>
            <span>{{ item.label }}</span>
            <small v-if="item.hint">{{ item.hint }}</small>
            <el-icon v-else class="item-arrow"><span>›</span></el-icon>
          </button>
          <div v-if="!group.items.length" class="empty-menu">当前账号暂无可访问功能</div>
        </div>
      </div>
    </nav>

    <main class="admin-main" @click="openGroup = null">
      <div class="page-heading">
        <el-breadcrumb separator="/">
          <el-breadcrumb-item>商家后台</el-breadcrumb-item>
          <el-breadcrumb-item>{{ pageTitle }}</el-breadcrumb-item>
        </el-breadcrumb>
      </div>
      <section class="admin-content">
        <router-view />
      </section>
      <footer class="admin-footer">发货小程序 V3.0 · 商家管理后台</footer>
    </main>
  </div>
</template>

<style scoped lang="scss">
.admin-shell {
  min-height: 100vh;
  background: #f4f6fa;
}
.admin-header {
  height: 64px;
  padding: 0 28px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 20px;
  background: #fff;
  border-bottom: 1px solid #edf0f5;
}
.brand, .header-tools, .user-info {
  display: flex;
  align-items: center;
}
.brand { gap: 12px; min-width: 220px; }
.brand-icon {
  display: grid;
  width: 36px;
  height: 36px;
  place-items: center;
  border-radius: 10px;
  color: white;
  font-size: 17px;
  font-weight: 700;
  background: #2868c7;
}
.brand-name { color: #1f2d3d; font-size: 16px; font-weight: 700; white-space: nowrap; }
.header-tools { gap: 14px; }
.search-entry { color: #7b8798; gap: 8px; }
.search-entry kbd { padding: 2px 5px; border: 1px solid #e6eaf0; border-radius: 4px; font-size: 10px; }
.user-info { gap: 9px; padding-left: 8px; }
.user-text { display: flex; flex-direction: column; gap: 3px; }
.user-text strong { color: #303b4c; font-size: 12px; }
.user-text span { color: #9aa4b3; font-size: 10px; }
.top-navigation {
  position: relative;
  z-index: 20;
  min-height: 54px;
  padding: 0 24px;
  display: flex;
  align-items: stretch;
  gap: 4px;
  background: #fff;
  border-bottom: 1px solid #e9edf3;
  box-shadow: 0 2px 8px rgb(26 48 82 / 3%);
}
.nav-group { position: relative; display: flex; align-items: stretch; }
.nav-trigger {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 0 15px;
  border: 0;
  border-bottom: 2px solid transparent;
  color: #536174;
  background: transparent;
  font: inherit;
  font-size: 13px;
  white-space: nowrap;
  cursor: pointer;
  transition: color .15s, background .15s, border-color .15s;
}
.nav-trigger:hover, .nav-group.is-open .nav-trigger {
  color: #2466bd;
  background: #f5f8fd;
}
.nav-group.is-active .nav-trigger { color: #2466bd; border-bottom-color: #3478d4; font-weight: 600; }
.nav-caret { color: #9aa5b4; font-size: 14px; }
.nav-dropdown {
  position: absolute;
  top: calc(100% - 1px);
  left: 0;
  min-width: 228px;
  padding: 12px;
  border: 1px solid #e8edf4;
  border-radius: 0 0 10px 10px;
  background: #fff;
  box-shadow: 0 12px 28px rgb(26 48 82 / 14%);
  animation: dropdown-in .16s ease-out;
}
.dropdown-heading { padding: 5px 10px 10px; color: #9aa5b4; font-size: 11px; letter-spacing: .08em; }
.dropdown-item {
  width: 100%;
  min-height: 40px;
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 0 10px;
  border: 0;
  border-radius: 6px;
  color: #46556a;
  background: transparent;
  text-align: left;
  font: inherit;
  font-size: 13px;
  cursor: pointer;
}
.dropdown-item:hover:not(:disabled), .dropdown-item.is-current { color: #2466bd; background: #f0f5fc; }
.dropdown-item small { margin-left: auto; color: #aab3c0; font-size: 10px; }
.dropdown-item.is-disabled { color: #aab3c0; cursor: not-allowed; }
.item-arrow { margin-left: auto; color: #aab3c0; }
.empty-menu { padding: 12px 10px; color: #9aa5b4; font-size: 12px; }
.admin-main { min-width: 0; }
.page-heading { padding: 18px 28px 0; }
.admin-content { min-height: calc(100vh - 172px); padding: 20px 28px 28px; }
.admin-footer { padding: 8px 20px 18px; color: #a0a9b7; font-size: 11px; text-align: center; }
@keyframes dropdown-in {
  from { opacity: 0; transform: translateY(-6px); }
  to { opacity: 1; transform: translateY(0); }
}
@media (max-width: 900px) {
  .top-navigation { overflow-x: auto; padding: 0 12px; }
  .nav-trigger { padding: 0 11px; }
}
@media (max-width: 640px) {
  .admin-header { height: 58px; padding: 0 12px; }
  .brand { min-width: 0; }
  .brand-name { font-size: 13px; }
  .header-tools { gap: 4px; }
  .search-entry, .user-text, .logout-button { display: none; }
  .top-navigation { min-height: 48px; }
  .nav-group { position: static; }
  .nav-dropdown { position: fixed; top: 106px; left: 10px; right: 10px; min-width: 0; border-radius: 10px; }
  .nav-trigger { gap: 5px; padding: 0 9px; font-size: 12px; }
  .admin-content { padding: 14px 12px 22px; }
  .page-heading { padding: 14px 12px 0; }
}
</style>
