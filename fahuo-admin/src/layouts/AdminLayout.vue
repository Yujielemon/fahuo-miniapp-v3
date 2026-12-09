<script setup lang="ts">
import { computed, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'

import {
  House,
  Goods,
  User,
  Tickets,
  Van,
  Box,
  Wallet,
  DataAnalysis,
  Setting,
  Fold,
  Expand,
  SwitchButton,
} from '@element-plus/icons-vue'

import { useAuthStore } from '../stores/auth'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()

const collapsed = ref(false)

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
    <el-aside
      :width="collapsed ? '72px' : '232px'"
      class="admin-aside"
    >
      <div class="admin-brand">
        <div class="admin-brand-icon">发</div>
        <span v-if="!collapsed">发货管理系统</span>
      </div>

      <el-menu
        :default-active="route.path"
        :collapse="collapsed"
        :collapse-transition="false"
        router
        class="admin-menu"
      >
        <el-menu-item index="/dashboard">
          <el-icon><House /></el-icon>
          <template #title>工作台</template>
        </el-menu-item>

        <el-menu-item v-if="auth.hasPermission('PRODUCT_READ')" index="/products">
          <el-icon><Goods /></el-icon>
          <template #title>商品管理</template>
        </el-menu-item>

        <el-menu-item v-if="auth.hasPermission('PRICE_READ')" index="/price-center">
          <el-icon><Wallet /></el-icon>
          <template #title>商品价格中心</template>
        </el-menu-item>

        <el-menu-item v-if="auth.hasPermission('PRICE_READ')" index="/customer-prices">
          <el-icon><User /></el-icon>
          <template #title>客户专属价格</template>
        </el-menu-item>

        <el-menu-item v-if="auth.hasPermission('PRICE_READ')" index="/livestream-prices">
          <el-icon><Tickets /></el-icon>
          <template #title>直播活动价格</template>
        </el-menu-item>

        <el-menu-item v-if="auth.hasPermission('PRODUCT_SHARE_READ')" index="/share-analytics">
          <el-icon><DataAnalysis /></el-icon>
          <template #title>商品分享统计</template>
        </el-menu-item>

        <el-menu-item v-if="auth.hasPermission('PRICE_QUOTE')" index="/price-quote">
          <el-icon><Wallet /></el-icon>
          <template #title>价格试算</template>
        </el-menu-item>

        <el-menu-item v-if="auth.hasPermission('CUSTOMER_READ')" index="/customers">
          <el-icon><User /></el-icon>
          <template #title>客户管理</template>
        </el-menu-item>

        <el-menu-item v-if="auth.hasPermission('ORDER_READ')" index="/orders">
          <el-icon><Tickets /></el-icon>
          <template #title>订单管理</template>
        </el-menu-item>

        <el-menu-item v-if="auth.hasPermission('LOGISTICS_READ')" index="/logistics">
          <el-icon><Van /></el-icon>
          <template #title>物流及面单打印</template>
        </el-menu-item>
        <el-menu-item v-if="auth.hasPermission('LOGISTICS_READ')" index="/logistics/accounts">
          <el-icon><Setting /></el-icon>
          <template #title>快递100账号与策略</template>
        </el-menu-item>
        <el-menu-item v-if="auth.hasPermission('SHIPPING_READ')" index="/shipping">
          <el-icon><Van /></el-icon>
          <template #title>发货管理</template>
        </el-menu-item>
        <el-menu-item v-if="auth.hasPermission('SHIPPING_READ')" index="/fulfillments">
          <el-icon><Box /></el-icon>
          <template #title>多仓履约任务</template>
        </el-menu-item>

        <el-menu-item v-if="auth.hasPermission('PURCHASE_READ')" index="/purchase">
          <el-icon><Box /></el-icon>
          <template #title>采购及供应商</template>
        </el-menu-item>
        <el-menu-item v-if="auth.hasPermission('WAREHOUSE_READ')" index="/warehouse">
          <el-icon><Box /></el-icon>
          <template #title>仓库库存</template>
        </el-menu-item>

        <el-menu-item v-if="auth.hasPermission('PAYMENT_READ')" index="/payments">
          <el-icon><Wallet /></el-icon>
          <template #title>支付记录</template>
        </el-menu-item>

        <el-menu-item v-if="auth.hasPermission('RECONCILIATION_READ')" index="/reconciliation">
          <el-icon><Wallet /></el-icon>
          <template #title>支付对账中心</template>
        </el-menu-item>

        <el-menu-item v-if="auth.hasPermission('PAYMENT_EXCEPTION_READ')" index="/payment-exceptions">
          <el-icon><Wallet /></el-icon>
          <template #title>支付异常处理</template>
        </el-menu-item>

        <el-menu-item v-if="auth.hasPermission('COST_READ')" index="/cost-center">
          <el-icon><Wallet /></el-icon>
          <template #title>成本及订单贡献</template>
        </el-menu-item>
        <el-menu-item v-if="auth.hasPermission('FINANCE_READ')" index="/finance-center">
          <el-icon><Wallet /></el-icon>
          <template #title>财务中心</template>
        </el-menu-item>
        <el-menu-item v-if="auth.hasPermission('AFTERSALE_CASE_READ')" index="/aftersale-cases">
          <el-icon><Tickets /></el-icon>
          <template #title>售后及退款审批</template>
        </el-menu-item>
        <el-menu-item v-if="auth.hasPermission('AFTERSALE_READ')" index="/aftersale">
          <el-icon><Tickets /></el-icon>
          <template #title>退款库存恢复</template>
        </el-menu-item>

        <el-menu-item v-if="auth.hasPermission('ANALYTICS_READ')" index="/analytics">
          <el-icon><DataAnalysis /></el-icon>
          <template #title>经营分析</template>
        </el-menu-item>

        <el-menu-item index="/system">
          <el-icon><Setting /></el-icon>
          <template #title>系统管理</template>
        </el-menu-item>
      </el-menu>

      <div v-if="!collapsed" class="aside-footer">
        FAHUO V3.0
      </div>
    </el-aside>

    <el-container class="admin-main">
      <el-header class="admin-header">
        <div class="header-left">
          <el-button text @click="collapsed = !collapsed">
            <el-icon size="20">
              <Expand v-if="collapsed" />
              <Fold v-else />
            </el-icon>
          </el-button>

          <el-breadcrumb separator="/">
            <el-breadcrumb-item>商家后台</el-breadcrumb-item>
            <el-breadcrumb-item>{{ pageTitle }}</el-breadcrumb-item>
          </el-breadcrumb>
        </div>

        <div class="header-right">
          <div class="user-info">
            <el-avatar :size="34">
              {{ displayName.slice(0, 1) }}
            </el-avatar>

            <div class="user-text">
              <strong>{{ displayName }}</strong>
              <span>{{ roleLabel }}</span>
            </div>
          </div>

          <el-button
            text
            type="danger"
            @click="handleLogout"
          >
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
.admin-shell {
  min-height: 100vh;
}

.admin-aside {
  display: flex;
  flex-direction: column;
  overflow-x: hidden;
  background: #172b4d;
  transition: width 0.2s;
}

.admin-brand {
  display: flex;
  align-items: center;
  gap: 12px;
  height: 64px;
  padding: 0 20px;
  color: white;
  font-size: 17px;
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

  :deep(.el-menu-item) {
    color: #c4d0e2;
  }

  :deep(.el-menu-item:hover) {
    color: white;
    background: #294267;
  }

  :deep(.el-menu-item.is-active) {
    color: white;
    background: #3166a9;
  }

  :deep(.el-menu-item.is-disabled) {
    opacity: 0.4;
  }
}

.aside-footer {
  padding: 20px;
  color: #8da2bf;
  font-size: 11px;
  letter-spacing: 2px;
}

.admin-main {
  min-width: 0;
  background: #f4f6fa;
}

.admin-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  height: 64px;
  padding: 0 24px;
  background: white;
  border-bottom: 1px solid #edf0f5;
}

.header-left,
.header-right,
.user-info {
  display: flex;
  align-items: center;
}

.header-left {
  gap: 20px;
}

.header-right {
  gap: 22px;
}

.user-info {
  gap: 10px;
}

.user-text {
  display: flex;
  flex-direction: column;
  gap: 3px;

  strong {
    color: #303b4c;
    font-size: 13px;
  }

  span {
    color: #9aa4b3;
    font-size: 11px;
  }
}

.admin-content {
  padding: 24px;
}

.admin-footer {
  height: 44px;
  color: #a0a9b7;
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
  .header-left :deep(.el-breadcrumb) {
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
