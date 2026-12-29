import type { Component } from 'vue'

import {
  Avatar,
  Box,
  Coin,
  CreditCard,
  DataAnalysis,
  DataLine,
  DocumentChecked,
  Download,
  Goods,
  House,
  Key,
  Link,
  List,
  Money,
  Odometer,
  OfficeBuilding,
  PieChart,
  PriceTag,
  Printer,
  Promotion,
  Refresh,
  RefreshLeft,
  Setting,
  Share,
  Shop,
  ShoppingCart,
  Stamp,
  Tickets,
  Tools,
  User,
  Van,
  VideoCamera,
  Wallet,
  Warning,
} from '@element-plus/icons-vue'

/**
 * 左侧工具栏菜单配置（V51 整合）。
 * 菜单项标题与权限取自路由 meta（AdminLayout 按 path 解析），此处只配分组/顺序/图标/徽标。
 */
export type MenuBadgeKey =
  | 'waitingShipment'
  | 'pendingRefunds'
  | 'paymentReview'
  | 'lowStock'
  | 'sharePendingReview'

export interface MenuItemConfig {
  path: string
  icon: Component
  badge?: MenuBadgeKey
}

export interface MenuGroupConfig {
  key: string
  title: string
  icon: Component
  items: MenuItemConfig[]
}

export const menuGroups: MenuGroupConfig[] = [
  {
    key: 'workspace',
    title: '工作台',
    icon: House,
    items: [
      { path: '/dashboard', icon: Odometer },
      { path: '/analytics', icon: DataAnalysis },
    ],
  },
  {
    key: 'orders-customers',
    title: '订单与客户',
    icon: Tickets,
    items: [
      { path: '/orders', icon: List },
      { path: '/share-orders', icon: DocumentChecked, badge: 'sharePendingReview' },
      { path: '/order-export', icon: Download },
      { path: '/customers', icon: Avatar },
    ],
  },
  {
    key: 'products-prices',
    title: '商品与价格',
    icon: Goods,
    items: [
      { path: '/products', icon: Shop },
      { path: '/share-links', icon: Link },
      { path: '/price-center', icon: PriceTag },
      { path: '/customer-prices', icon: User },
      { path: '/livestream-prices', icon: VideoCamera },
      { path: '/price-quote', icon: Coin },
      { path: '/share-analytics', icon: Share },
    ],
  },
  {
    key: 'warehouse-logistics',
    title: '仓储物流',
    icon: Van,
    items: [
      { path: '/shipping', icon: Promotion, badge: 'waitingShipment' },
      { path: '/fulfillments', icon: Box },
      { path: '/logistics', icon: Printer },
      { path: '/logistics/accounts', icon: Key },
      { path: '/warehouse', icon: OfficeBuilding, badge: 'lowStock' },
      { path: '/purchase', icon: ShoppingCart },
    ],
  },
  {
    key: 'aftersale',
    title: '售后',
    icon: RefreshLeft,
    items: [
      { path: '/aftersale-cases', icon: Stamp, badge: 'pendingRefunds' },
      { path: '/refund-exceptions', icon: Warning },
      { path: '/aftersale', icon: Refresh },
    ],
  },
  {
    key: 'finance',
    title: '财务',
    icon: Wallet,
    items: [
      { path: '/payments', icon: Money },
      { path: '/reconciliation', icon: DataLine },
      { path: '/payment-exceptions', icon: Warning, badge: 'paymentReview' },
      { path: '/cost-center', icon: PieChart },
      { path: '/finance-center', icon: CreditCard },
    ],
  },
  {
    key: 'system',
    title: '系统',
    icon: Setting,
    items: [{ path: '/system', icon: Tools }],
  },
]
