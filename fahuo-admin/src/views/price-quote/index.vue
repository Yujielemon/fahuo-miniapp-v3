<script setup lang="ts">
import NumberFlow from '@number-flow/vue'
import { computed, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { getErrorMessage } from '../../api/error'
import { schemeEPriceApi, type SchemeEPriceQuote } from '../../api/scheme-e-prices'
import { useAuthStore } from '../../stores/auth'

const auth = useAuthStore()
const canQuote = computed(() => auth.hasPermission('PRICE_QUOTE'))
const loading = ref(false)
const result = ref<SchemeEPriceQuote | null>(null)
const form = reactive<{
  skuId: number
  customerId?: number
  livestreamActivityId?: number
}>({
  skuId: 0,
})

function errorText(error: unknown): string {
  return getErrorMessage(error)
}

function price(value: number | null): string {
  return value == null ? '未设置/未命中' : `¥${value.toFixed(2)}`
}

async function quote(): Promise<void> {
  if (!form.skuId || form.skuId <= 0) {
    ElMessage.warning('请输入有效的 SKU ID')
    return
  }
  loading.value = true
  result.value = null
  try {
    result.value = await schemeEPriceApi.quote({
      skuId: form.skuId,
      customerId: form.customerId || undefined,
      livestreamActivityId: form.livestreamActivityId || undefined,
    })
  } catch (error) {
    ElMessage.error(errorText(error))
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <div class="price-quote-page">
    <div class="page-heading">
      <div>
        <h2>方案 E 价格试算</h2>
        <p>统一检查商品基础价、SKU 价格、客户专属价和直播活动价的命中情况</p>
      </div>
    </div>

    <el-alert
      title="当客户专属价和直播活动价同时命中时，系统自动取两者较低价；若所有价格来源均未配置，会提示无法计算价格。"
      type="warning"
      :closable="false"
      show-icon
    />

    <el-card shadow="never">
      <el-form :model="form" label-width="130px" class="quote-form">
        <el-form-item label="SKU ID" required>
          <el-input-number v-model="form.skuId" :min="1" :controls="false" style="width: 260px" />
        </el-form-item>
        <el-form-item label="客户 ID">
          <el-input-number v-model="form.customerId" :min="1" :controls="false" clearable style="width: 260px" />
        </el-form-item>
        <el-form-item label="直播活动 ID">
          <el-input-number v-model="form.livestreamActivityId" :min="1" :controls="false" clearable style="width: 260px" />
        </el-form-item>
        <el-form-item>
          <el-button type="primary" :loading="loading" :disabled="!canQuote" @click="quote">开始试算</el-button>
        </el-form-item>
      </el-form>
    </el-card>

    <el-card v-if="result" shadow="never">
      <template #header>
        <div class="result-heading">
          <strong>{{ result.productName }} · {{ result.skuCode }}</strong>
          <el-tag v-if="result.resolutionRequired" type="warning">无法计算价格</el-tag>
          <el-tag v-else type="success">已得到唯一价格</el-tag>
        </div>
      </template>

      <el-descriptions :column="2" border>
        <el-descriptions-item label="商品基础价">{{ price(result.productBasePrice) }}</el-descriptions-item>
        <el-descriptions-item label="SKU 基础价">{{ price(result.skuBasePrice) }}</el-descriptions-item>
        <el-descriptions-item label="继承后基础价">{{ price(result.inheritedBasePrice) }}</el-descriptions-item>
        <el-descriptions-item label="基础价来源">{{ result.basePriceSource }}</el-descriptions-item>
        <el-descriptions-item label="客户专属价">{{ price(result.customerPrice) }}</el-descriptions-item>
        <el-descriptions-item label="直播活动价">{{ price(result.livestreamPrice) }}</el-descriptions-item>
        <el-descriptions-item label="命中客户专属价格ID">{{ result.customerPriceId ?? '—' }}</el-descriptions-item>
        <el-descriptions-item label="命中直播活动明细ID">{{ result.livestreamPriceItemId ?? '—' }}</el-descriptions-item>
        <el-descriptions-item label="价格来源">{{ result.priceSource }}</el-descriptions-item>
        <el-descriptions-item label="试算时间">{{ result.quotedAt.replace('T', ' ').slice(0, 19) }}</el-descriptions-item>
      </el-descriptions>

      <div class="final-price" :class="{ unresolved: result.resolutionRequired }">
        <span>最终试算价格</span>
        <strong><template v-if="result.finalPrice == null">—</template><NumberFlow v-else :value="Number(result.finalPrice)" :format="{ style: 'currency', currency: 'CNY' }" locales="zh-CN" /></strong>
      </div>
      <el-alert
        v-if="result.resolutionRequired"
        :title="result.resolutionReason || '价格规则需要进一步确认'"
        type="warning"
        :closable="false"
        show-icon
      />
    </el-card>
  </div>
</template>

<style scoped lang="scss">
.price-quote-page { display: flex; flex-direction: column; gap: 18px; min-width: 0; }
.page-heading h2 { margin: 0 0 7px; color: #273449; font-size: 22px; }
.page-heading p { margin: 0; color: #8b97a8; font-size: 12px; }
.quote-form { max-width: 620px; }
.result-heading { display: flex; align-items: center; justify-content: space-between; gap: 12px; }
.final-price { display: flex; align-items: center; justify-content: space-between; padding: 20px 4px; margin-top: 14px; color: #344256; }
.final-price strong { font-size: 26px; color: #18864b; }
.final-price.unresolved strong { color: #b7791f; }
</style>
