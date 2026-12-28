<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { http } from '../../api/http'
import type { ApiResponse } from '../../api/types'
import { getErrorMessage } from '../../api/error'
import { useAuthStore } from '../../stores/auth'
import NumberFlow from '@number-flow/vue'
import SpinLoading from '../../components/SpinLoading.vue'

/**
 * 工作台待办概览（V51）。
 * 经营数据在「经营分析」页；这里只展示需要处理的待办计数，
 * 数据来自只读接口 GET /v1/system/dashboard/todos，
 * 后端按模块读权限过滤，无权限项返回 null、不显示卡片。
 */
const auth = useAuthStore()
const router = useRouter()

interface Todos {
  waitingShipment: number | null
  aftersalePending: number | null
  refundManual: number | null
  paymentReview: number | null
  lowStock: number | null
  labelUnknown: number | null
  shareOrderPending: number | null
}

const todos = ref<Todos | null>(null)
const loading = ref(false)
const error = ref('')

const day = (d: Date) => {
  const p = new Intl.DateTimeFormat('en-CA', {
    timeZone: 'Asia/Shanghai',
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
  }).formatToParts(d)
  const v = (t: string) => p.find((x) => x.type === t)?.value || ''
  return v('year') + '-' + v('month') + '-' + v('day')
}

interface TodoCard {
  key: keyof Todos
  label: string
  hint: string
  path: string
  permission: string
  tone: 'info' | 'warning' | 'danger'
}

const cardDefs: TodoCard[] = [
  { key: 'waitingShipment', label: '待发货订单', hint: '已付款未发货（含已打包）', path: '/shipping', permission: 'SHIPPING_READ', tone: 'info' },
  { key: 'aftersalePending', label: '待审核售后', hint: '消费者已申请、待商家审核', path: '/aftersale-cases', permission: 'AFTERSALE_CASE_READ', tone: 'info' },
  { key: 'refundManual', label: '退款异常 / 转人工', hint: '退款异常或重试耗尽需人工处理', path: '/aftersale-cases', permission: 'AFTERSALE_CASE_READ', tone: 'danger' },
  { key: 'paymentReview', label: '付款异常订单', hint: 'PAYMENT_REVIEW 待核实处理', path: '/payment-exceptions', permission: 'PAYMENT_EXCEPTION_READ', tone: 'danger' },
  { key: 'lowStock', label: '库存预警', hint: '可用库存低于预警值的仓库 SKU', path: '/warehouse', permission: 'WAREHOUSE_READ', tone: 'warning' },
  { key: 'labelUnknown', label: '面单结果未知', hint: '电子面单申请结果 UNKNOWN 待核对', path: '/logistics', permission: 'LOGISTICS_READ', tone: 'warning' },
  { key: 'shareOrderPending', label: '分享单待审核', hint: '消费者填金额提交、待商家审核', path: '/share-orders', permission: 'SHARE_ORDER_REVIEW', tone: 'info' },
]

const cards = computed(() =>
  cardDefs
    .filter((c) => auth.hasPermission(c.permission))
    .map((c) => ({ ...c, value: todos.value?.[c.key] ?? null })),
)

const total = computed(() =>
  cards.value.reduce((sum, c) => sum + (c.value ?? 0), 0),
)

async function load() {
  loading.value = true
  error.value = ''
  try {
    const { data } = await http.get<ApiResponse<Todos>>('/v1/system/dashboard/todos')
    if (data.code !== 'SUCCESS') throw new Error(data.message)
    todos.value = data.data
  } catch (e) {
    error.value = getErrorMessage(e)
  } finally {
    loading.value = false
  }
}

onMounted(load)
</script>
<template>
  <div class="todo-dashboard">
    <el-card shadow="never">
      <div class="welcome">
        <div>
          <h2>欢迎回来，{{ auth.user?.displayName || '管理员' }}</h2>
          <span>待办概览 · 北京时间 {{ day(new Date()) }}<template v-if="todos"> · 共 <NumberFlow :value="total" locales="zh-CN" /> 项待处理</template></span>
        </div>
        <div class="actions">
          <el-button class="refresh-button" :loading="loading" @click="load">刷新</el-button>
          <el-tag class="login-tag" effect="light">已登录</el-tag>
        </div>
      </div>
    </el-card>
    <el-alert v-if="error" :title="error" type="error" :closable="false" />
    <el-card v-if="loading && !todos" shadow="never">
      <SpinLoading text="正在读取待办数据" />
    </el-card>
    <el-row v-else :gutter="12">
      <el-col v-for="c in cards" :key="c.key" :xs="12" :sm="8" :xl="6" class="metric">
        <el-card
          shadow="never"
          class="todo-card"
          :class="{ active: (c.value ?? 0) > 0 }"
          @click="router.push(c.path)"
        >
          <div class="hint">{{ c.label }}</div>
          <strong class="value" :class="(c.value ?? 0) > 0 ? `tone-${c.tone}` : 'tone-zero'"><template v-if="c.value === null">—</template><NumberFlow v-else :value="c.value" locales="zh-CN" /></strong>
          <div class="hint">{{ c.hint }}</div>
        </el-card>
      </el-col>
    </el-row>
    <el-card v-if="cards.length === 0" shadow="never">
      <el-empty description="当前账号无待办模块权限，请从左侧菜单进入授权业务模块。" />
    </el-card>
    <div class="hint">点击卡片进入对应列表处理。经营数据（订单、交易额、趋势、排行）见左侧「经营分析」。</div>
  </div>
</template>
<style scoped>
.todo-dashboard { display: flex; flex-direction: column; gap: 16px; }
.welcome { display: flex; align-items: center; justify-content: space-between; gap: 12px; flex-wrap: wrap; }
.welcome h2 { margin: 0 0 8px; font-size: 22px; }
.actions { display: flex; align-items: center; gap: 12px; }
.metric { margin-bottom: 12px; }
.todo-card { cursor: pointer; border: 1px solid var(--border-default); border-radius: 12px; transition: border-color 0.15s, box-shadow 0.15s; }
.todo-card:hover { border-color: #93c5fd; box-shadow: 0 4px 16px rgba(37, 99, 235, 0.08); }
.value { display: block; font-size: 28px; margin: 10px 0; }
.value.tone-zero { color: #64748b; }
.value.tone-info { color: var(--color-primary); }
.value.tone-warning { color: var(--color-warning); }
.value.tone-danger { color: var(--color-danger); }
.hint { color: var(--text-muted); font-size: 12px; line-height: 1.6; }
.refresh-button { background: var(--bg-surface); border: 1px solid #cbd5e1; color: #334155; }
.refresh-button:hover { background: #f8fafc; border-color: #cbd5e1; color: #334155; }
.login-tag { background: var(--color-success-bg); border: none; color: #15803d; }
</style>
