<script setup lang="ts">
import { computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import {
  House, Goods, User, Tickets, Van, Box, Wallet,
  DataAnalysis, Setting, SwitchButton,
} from '@element-plus/icons-vue'
import { useAuthStore } from '../stores/auth'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()

const displayName = computed(
  () => auth.user?.displayName || auth.user?.username || '管理员'
)
const pageTitle = computed(() => String(route.meta.title || '工作台'))
const roleLabel = computed(
  () => auth.user?.roles?.join('、') || '暂未分配角色'
)

async function handleLogout(): Promise<void> {
  await auth.logout()
  ElMessage.success('已安全退出')
  await router.replace('/login')
}
</script>

<template>
  <el-container class="admin-shell">
    <el-aside width="224px" class="admin-aside">
      <div class="admin-brand">
        <div class="admin-brand-icon">发</div>
        <span>发货管理系统</span>
      </div>

      <el-menu
        :default-active="route.path"
        :default-openeds="['workspace', 'business', 'fulfillment', 'operations']"
        :collapse-transition="false"
        router
        class="admin-menu"
      >
        <el-sub-menu index="workspace">
          <template #title>
            <el-icon><House /></el-icon>
            <span>工作台</span>
          </template>
          <el-menu-item index="/dashboard">
            <el-icon><House /></el-icon>
            <template #title>经营工作台</template>
          </el-menu-item>
        </el-sub-menu>

        <el-sub-menu index="business">
          <template #title>
            <el-icon><Goods /></el-icon>
            <span>业务管理</span>
          </template>
          <el-menu-item v-if="auth.hasPermission('PRODUCT_READ')" index="/products">
            <el-icon><Goods /></el-icon>
            <template #title>商品管理</template>
          </el-menu-item>
          <el-menu-item index="future-customers" disabled>
            <el-icon><User /></el-icon>
            <template #title>客户管理（待开发）</template>
          </el-menu-item>
          <el-menu-item index="future-orders" disabled>
            <el-icon><Tickets /></el-icon>
            <template #title>订单管理（待开发）</template>
          </el-menu-item>
          <el-menu-item index="future-prices" disabled>
            <el-icon><Wallet /></el-icon>
            <template #title>价格中心（待开发）</template>
          </el-menu-item>
        </el-sub-menu>

        <el-sub-menu index="fulfillment">
          <template #title>
            <el-icon><Van /></el-icon>
            <span>仓储与履约</span>
          </template>
          <el-menu-item index="future-shipping" disabled>
            <el-icon><Van /></el-icon>
            <template #title>发货管理（待开发）</template>
          </el-menu-item>
          <el-menu-item index="future-waybill" disabled>
            <el-icon><Tickets /></el-icon>
            <template #title>电子面单与物流（待开发）</template>
          </el-menu-item>
          <el-menu-item index="future-warehouse" disabled>
            <el-icon><Box /></el-icon>
            <template #title>仓库与库存（待开发）</template>
          </el-menu-item>
          <el-menu-item index="future-purchase" disabled>
            <el-icon><Box /></el-icon>
            <template #title>采购与供应商（待开发）</template>
          </el-menu-item>
        </el-sub-menu>

        <el-sub-menu index="operations">
          <template #title>
            <el-icon><Wallet /></el-icon>
            <span>经营与系统</span>
          </template>
          <el-menu-item index="future-finance" disabled>
            <el-icon><Wallet /></el-icon>
            <template #title>财务与对账（待开发）</template>
          </el-menu-item>
          <el-menu-item index="future-analytics" disabled>
            <el-icon><DataAnalysis /></el-icon>
            <template #title>经营分析（待开发）</template>
          </el-menu-item>
          <el-menu-item index="future-system" disabled>
            <el-icon><Setting /></el-icon>
            <template #title>系统设置（待开发）</template>
          </el-menu-item>
        </el-sub-menu>
      </el-menu>

      <div class="aside-footer">FAHUO V3.0</div>
    </el-aside>

    <el-container class="admin-main">
      <el-header class="admin-header">
        <div class="header-left">
          <el-breadcrumb separator="/">
            <el-breadcrumb-item>商家后台</el-breadcrumb-item>
            <el-breadcrumb-item>{{ pageTitle }}</el-breadcrumb-item>
          </el-breadcrumb>
        </div>

        <div class="header-right">
          <div class="user-info">
            <el-avatar :size="34">{{ displayName.slice(0, 1) }}</el-avatar>
            <div class="user-text">
              <strong>{{ displayName }}</strong>
              <span>{{ roleLabel }}</span>
            </div>
          </div>
          <el-button text type="danger" @click="handleLogout">
            <el-icon><SwitchButton /></el-icon>
            退出登录
          </el-button>
        </div>
      </el-header>

      <el-main class="admin-content">
        <router-view />
      </el-main>

      <el-footer class="admin-footer">
        发货小程序 V3.0 · 商家管理后台
      </el-footer>
    </el-container>
  </el-container>
</template>

<style scoped lang="scss">
.admin-shell { min-height: 100vh; }
.admin-aside {
  display: flex;
  flex-direction: column;
  overflow-x: hidden;
  background: #172b4d;
}
.admin-brand {
  display: flex;
  align-items: center;
  gap: 12px;
  height: 64px;
  padding: 0 20px;
  color: #fff;
  font-size: 16px;
  font-weight: 700;
  white-space: nowrap;
}
.admin-brand-icon {
  display: grid;
  width: 34px;
  height: 34px;
  flex-shrink: 0;
  place-items: center;
  border-radius: 9px;
  background: #3978d4;
}
.admin-menu {
  flex: 1;
  border-right: none;
  background: transparent;
  :deep(.el-sub-menu__title) { color: #d2dced; }
  :deep(.el-sub-menu__title:hover) { color: #fff; background: #294267; }
  :deep(.el-menu-item) { color: #c4d0e2; }
  :deep(.el-menu-item:hover) { color: #fff; background: #294267; }
  :deep(.el-menu-item.is-active) { color: #fff; background: #3166a9; }
  :deep(.el-menu-item.is-disabled) { opacity: .42; }
  :deep(.el-sub-menu .el-menu) { background: #122440; }
}
.aside-footer {
  padding: 20px;
  color: #8da2bf;
  font-size: 11px;
  letter-spacing: 2px;
}
.admin-main { min-width: 0; background: #f4f6fa; }
.admin-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  height: 64px;
  padding: 0 24px;
  background: #fff;
  border-bottom: 1px solid #edf0f5;
}
.header-left, .header-right, .user-info { display: flex; align-items: center; }
.header-right { gap: 22px; }
.user-info { gap: 10px; }
.user-text { display: flex; flex-direction: column; gap: 3px; }
.user-text strong { color: #303b4c; font-size: 13px; }
.user-text span { color: #9aa4b3; font-size: 11px; }
.admin-content { padding: 24px; }
.admin-footer { height: 44px; color: #a0a9b7; font-size: 12px; text-align: center; }
@media (max-width: 768px) {
  .admin-aside { width: 190px !important; }
  .admin-header { padding: 0 12px; }
  .admin-content { padding: 14px; }
  .user-text { display: none; }
  .header-right { gap: 8px; }
}
@media (max-width: 520px) {
  .admin-aside { width: 64px !important; }
  .admin-brand { justify-content: center; padding: 0; }
  .admin-brand > span, .admin-menu :deep(.el-sub-menu__title span),
  .admin-menu :deep(.el-menu-item .el-menu-tooltip__trigger span),
  .aside-footer { display: none; }
  .admin-menu :deep(.el-sub-menu__title), .admin-menu :deep(.el-menu-item) {
    padding-left: 20px !important;
  }
}
</style>
