import {
  createRouter,
  createWebHistory,
} from 'vue-router'

import { useAuthStore } from '../stores/auth'

import AdminLayout from '../layouts/AdminLayout.vue'

const router = createRouter({
  history: createWebHistory(import.meta.env.BASE_URL),

  routes: [
    {
      path: '/login',
      name: 'login',
      component: () => import('../views/login/index.vue'),
      meta: {
        publicOnly: true,
      },
    },

    {
      path: '/',
      component: AdminLayout,
      meta: {
        requiresAuth: true,
      },
      children: [
        {
          path: '',
          redirect: '/dashboard',
        },
        {
          path: 'dashboard',
          name: 'dashboard',
          component: () => import('../views/dashboard/todo.vue'),
          meta: { title: '工作台' },
        },
        {
          path: 'analytics',
          name: 'analytics',
          component: () => import('../views/dashboard/index.vue'),
          meta: { title: '经营分析', permission: 'ANALYTICS_READ' },
        },
        {
          path: 'products',
          name: 'products',
          component: () => import('../views/products/index.vue'),
          meta: { title: '商品管理', permission: 'PRODUCT_READ' },
        },
        {
          path: 'price-center',
          name: 'price-center',
          component: () => import('../views/price-center/index.vue'),
          meta: { title: '商品价格中心', permission: 'PRICE_READ' },
        },
        {
          path: 'customer-prices',
          name: 'customer-prices',
          component: () => import('../views/customer-prices/index.vue'),
          meta: { title: '客户专属价格', permission: 'PRICE_READ' },
        },
        {
          path: 'livestream-prices',
          name: 'livestream-prices',
          component: () => import('../views/livestream-prices/index.vue'),
          meta: { title: '直播活动价格', permission: 'PRICE_READ' },
        },
        {
          path: 'share-analytics',
          name: 'share-analytics',
          component: () => import('../views/share-analytics/index.vue'),
          meta: { title: '商品分享统计', permission: 'PRODUCT_SHARE_READ' },
        },
        {
          path: 'share-links',
          name: 'share-links',
          component: () => import('../views/share-links/index.vue'),
          meta: { title: '分享链接', permission: 'SHARE_LINK_MANAGE' },
        },
        {
          path: 'share-orders',
          name: 'share-orders',
          component: () => import('../views/share-orders/index.vue'),
          meta: { title: '分享单审核', permission: 'SHARE_ORDER_REVIEW' },
        },
        {
          path: 'order-export',
          name: 'order-export',
          component: () => import('../views/order-export/index.vue'),
          meta: { title: '订单导出', permission: 'ORDER_EXPORT' },
        },
        {
          path: 'price-quote',
          name: 'price-quote',
          component: () => import('../views/price-quote/index.vue'),
          meta: { title: '价格试算', permission: 'PRICE_QUOTE' },
        },
        {
          path: 'logistics',
          name: 'logistics',
          component: () => import('../views/logistics/index.vue'),
          meta: { title: '物流及面单打印', permission: 'LOGISTICS_READ' },
        },
        {
          path: 'logistics/accounts',
          name: 'logistics-accounts',
          component: () => import('../views/logistics/accounts.vue'),
          meta: { title: '快递100账号与策略', permission: 'LOGISTICS_READ' },
        },
        {
          path: 'shipping',
          name: 'shipping',
          component: () => import('../views/shipping/index.vue'),
          meta: { title: '发货管理', permission: 'SHIPPING_READ' },
        },
        {
          path: 'fulfillments',
          name: 'fulfillments',
          component: () => import('../views/fulfillment/index.vue'),
          meta: { title: '多仓履约任务', permission: 'SHIPPING_READ' },
        },
        {
          path: 'warehouse',
          name: 'warehouse',
          component: () => import('../views/warehouse/index.vue'),
          meta: { title: '仓库库存', permission: 'WAREHOUSE_READ' },
        },
        {
          path: 'customers',
          name: 'customers',
          component: () => import('../views/customers/index.vue'),
          meta: { title: '客户管理', permission: 'CUSTOMER_READ' },
        },
        {
          path: 'orders',
          name: 'orders',
          component: () => import('../views/orders/index.vue'),
          meta: { title: '订单管理', permission: 'ORDER_READ' },
        },
        {
          path: 'payments',
          name: 'payments',
          component: () => import('../views/payments/index.vue'),
          meta: { title: '支付记录', permission: 'PAYMENT_READ' },
        },
        {
          path: 'reconciliation',
          name: 'reconciliation',
          component: () => import('../views/reconciliation/index.vue'),
          meta: { title: '支付对账中心', permission: 'RECONCILIATION_READ' },
        },
        {
          path: 'aftersale-cases',
          name: 'aftersale-cases',
          component: () => import('../views/aftersale-cases/index.vue'),
          meta: { title: '售后及退款审批', permission: 'AFTERSALE_CASE_READ' },
        },
        {
          path: 'refund-exceptions',
          name: 'refund-exceptions',
          component: () => import('../views/refund-exceptions/index.vue'),
          meta: { title: '异常退款处理', permission: 'REFUND_READ' },
        },
        {
          path: 'aftersale',
          name: 'aftersale',
          component: () => import('../views/aftersale/index.vue'),
          meta: { title: '退款库存恢复', permission: 'AFTERSALE_READ' },
        },
        {
          path: 'purchase',
          name: 'purchase',
          component: () => import('../views/purchase/index.vue'),
          meta: { title: '采购及供应商', permission: 'PURCHASE_READ' },
        },
        {
          path: 'cost-center',
          name: 'cost-center',
          component: () => import('../views/cost-center/index.vue'),
          meta: { title: '成本及订单贡献', permission: 'COST_READ' },
        },
        {
          path: 'finance-center',
          name: 'finance-center',
          component: () => import('../views/finance-center/index.vue'),
          meta: { title: '财务中心', permission: 'FINANCE_READ' },
        },
        {
          path: 'system',
          name: 'system',
          component: () => import('../views/system/index.vue'),
          meta: { title: '系统管理' },
        },
        {
          path: 'payment-exceptions',
          name: 'payment-exceptions',
          component: () => import('../views/payment-exceptions/index.vue'),
          meta: { title: '支付异常处理', permission: 'PAYMENT_EXCEPTION_READ' },
        },
      ],
    },

    {
      path: '/:pathMatch(.*)*',
      redirect: '/dashboard',
    },
  ],
})

// 登录状态及路由权限检查
router.beforeEach(async (to) => {
  const auth = useAuthStore()

  await auth.restoreSession()

  const requiresAuth = to.matched.some(
    (record) => record.meta.requiresAuth
  )

  if (requiresAuth && !auth.isAuthenticated) {
    return {
      name: 'login',
      query: {
        redirect: to.fullPath,
      },
    }
  }

  const requiredPermission = to.meta.permission as string | undefined
  if (requiresAuth && requiredPermission && !auth.hasPermission(requiredPermission)) {
    return { name: 'dashboard' }
  }

  if (to.meta.publicOnly && auth.isAuthenticated) {
    return {
      name: 'dashboard',
    }
  }

  return true
})

export default router
