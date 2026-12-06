<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import type { FormInstance, FormRules } from 'element-plus'
import { getErrorMessage } from '../../api/error'
import { schemeEPriceApi, type CustomerPrice, type CustomerPricePayload } from '../../api/scheme-e-prices'
import { useAuthStore } from '../../stores/auth'

const auth = useAuthStore()
const canManage = computed(() => auth.hasPermission('PRICE_CUSTOMER_MANAGE'))
const loading = ref(false)
const rows = ref<CustomerPrice[]>([])
const filters = reactive<{ customerId?: number; productId?: number; status?: number }>({})
const dialogVisible = ref(false)
const saving = ref(false)
const formRef = ref<FormInstance>()
const editingId = ref<number | null>(null)
const form = reactive<CustomerPricePayload>({
  customerId: 0,
  productId: 0,
  skuId: null,
  price: 0,
  effectiveFrom: null,
  effectiveTo: null,
  status: 0,
})

const rules: FormRules = {
  customerId: [{ required: true, message: '请输入客户ID', trigger: 'blur' }],
  productId: [{ required: true, message: '请输入商品ID', trigger: 'blur' }],
  price: [{ required: true, message: '请输入专属价格', trigger: 'change' }],
}

function errorText(error: unknown): string {
  return getErrorMessage(error)
}

function formatDate(value: string | null): string {
  return value ? value.replace('T', ' ').slice(0, 19) : '不限'
}

function formatPrice(value: number): string {
  return `¥${value.toFixed(2)}`
}

async function load(): Promise<void> {
  loading.value = true
  try {
    rows.value = await schemeEPriceApi.listCustomerPrices({
      customerId: filters.customerId || undefined,
      productId: filters.productId || undefined,
      status: filters.status,
    })
  } catch (error) {
    ElMessage.error(errorText(error))
  } finally {
    loading.value = false
  }
}

function resetForm(): void {
  Object.assign(form, {
    customerId: 0,
    productId: 0,
    skuId: null,
    price: 0,
    effectiveFrom: null,
    effectiveTo: null,
    status: 0,
  })
}

function openCreate(): void {
  editingId.value = null
  resetForm()
  dialogVisible.value = true
}

function openEdit(row: CustomerPrice): void {
  editingId.value = row.id
  Object.assign(form, {
    customerId: row.customerId,
    productId: row.productId,
    skuId: row.skuId,
    price: row.price,
    effectiveFrom: row.effectiveFrom,
    effectiveTo: row.effectiveTo,
    status: row.status,
  })
  dialogVisible.value = true
}

async function save(): Promise<void> {
  if (!formRef.value) return
  try {
    await formRef.value.validate()
  } catch {
    return
  }
  if (form.effectiveFrom && form.effectiveTo && form.effectiveFrom >= form.effectiveTo) {
    ElMessage.warning('失效时间必须晚于生效时间')
    return
  }
  saving.value = true
  try {
    const payload: CustomerPricePayload = {
      ...form,
      skuId: form.skuId || null,
      effectiveFrom: form.effectiveFrom || null,
      effectiveTo: form.effectiveTo || null,
    }
    if (editingId.value) {
      await schemeEPriceApi.updateCustomerPrice(editingId.value, payload)
      ElMessage.success('客户专属价格已更新')
    } else {
      await schemeEPriceApi.createCustomerPrice(payload)
      ElMessage.success('客户专属价格已创建')
    }
    dialogVisible.value = false
    await load()
  } catch (error) {
    ElMessage.error(errorText(error))
  } finally {
    saving.value = false
  }
}

async function toggleStatus(row: CustomerPrice): Promise<void> {
  const next = row.status === 1 ? 0 : 1
  try {
    await ElMessageBox.confirm(
      next === 1 ? '启用这条客户专属价格？' : '停用后，该客户将回落到其他适用价格。',
      next === 1 ? '启用客户专属价格' : '停用客户专属价格',
      { type: 'warning' }
    )
    await schemeEPriceApi.setCustomerPriceStatus(row.id, next)
    ElMessage.success(next === 1 ? '已启用' : '已停用')
    await load()
  } catch (error) {
    if (error !== 'cancel' && error !== 'close') ElMessage.error(errorText(error))
  }
}

const route=useRoute()
onMounted(() => {
  const id=Number(route.query.customerId)
  if(Number.isSafeInteger(id)&&id>0)filters.customerId=id
  void load()
})
</script>

<template>
  <div class="customer-price-page">
    <div class="page-heading">
      <div>
        <h2>客户专属价格</h2>
        <p>同一商品可针对不同客户设置独立价格，也可精确到指定 SKU</p>
      </div>
      <el-button v-if="canManage" type="primary" @click="openCreate">新增客户价格</el-button>
    </div>

    <el-alert
      title="客户专属价按客户身份匹配。若客户专属价与直播活动价同时命中，系统自动比较两者并取较低价。"
      type="warning"
      :closable="false"
      show-icon
    />

    <el-card shadow="never">
      <el-form :inline="true" :model="filters">
        <el-form-item label="客户ID">
          <el-input-number v-model="filters.customerId" :min="1" :controls="false" placeholder="全部客户" />
        </el-form-item>
        <el-form-item label="商品ID">
          <el-input-number v-model="filters.productId" :min="1" :controls="false" placeholder="全部商品" />
        </el-form-item>
        <el-form-item label="状态">
          <el-select v-model="filters.status" clearable placeholder="全部状态" style="width: 130px">
            <el-option label="草稿/停用" :value="0" />
            <el-option label="启用" :value="1" />
          </el-select>
        </el-form-item>
        <el-form-item>
          <el-button type="primary" @click="load">查询</el-button>
          <el-button @click="filters.customerId = undefined; filters.productId = undefined; filters.status = undefined; load()">重置</el-button>
        </el-form-item>
      </el-form>
      <el-table v-loading="loading" :data="rows" row-key="id">
        <el-table-column prop="customerId" label="客户ID" width="100" />
        <el-table-column prop="customerName" label="客户名称" min-width="130" />
        <el-table-column prop="productId" label="商品ID" width="100" />
        <el-table-column prop="productName" label="商品名称" min-width="150" />
        <el-table-column label="适用范围" min-width="140">
          <template #default="{ row }">
            {{ row.skuId ? `指定SKU：${row.skuCode || row.skuId}` : '整款商品' }}
          </template>
        </el-table-column>
        <el-table-column label="专属价格" width="120" align="right">
          <template #default="{ row }">{{ formatPrice(row.price) }}</template>
        </el-table-column>
        <el-table-column label="有效期" min-width="210">
          <template #default="{ row }">
            {{ formatDate(row.effectiveFrom) }} 至 {{ formatDate(row.effectiveTo) }}
          </template>
        </el-table-column>
        <el-table-column label="状态" width="90">
          <template #default="{ row }">
            <el-tag :type="row.status === 1 ? 'success' : 'info'">
              {{ row.status === 1 ? '启用' : '草稿/停用' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column v-if="canManage" label="操作" width="150" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" @click="openEdit(row)">编辑</el-button>
            <el-button link :type="row.status === 1 ? 'warning' : 'success'" @click="toggleStatus(row)">
              {{ row.status === 1 ? '停用' : '启用' }}
            </el-button>
          </template>
        </el-table-column>
        <template #empty><el-empty description="暂无客户专属价格" /></template>
      </el-table>
    </el-card>

    <el-dialog v-model="dialogVisible" :title="editingId ? '编辑客户专属价格' : '新增客户专属价格'" width="620px">
      <el-form ref="formRef" :model="form" :rules="rules" label-width="120px">
        <el-form-item label="客户ID" prop="customerId">
          <el-input-number v-model="form.customerId" :min="1" :controls="false" style="width: 100%" />
        </el-form-item>
        <el-form-item label="商品ID" prop="productId">
          <el-input-number v-model="form.productId" :min="1" :controls="false" style="width: 100%" />
        </el-form-item>
        <el-form-item label="SKU ID">
          <el-input-number v-model="form.skuId" :min="1" :controls="false" clearable style="width: 100%" />
          <div class="field-tip">留空表示整款商品；填写后仅对指定规格生效</div>
        </el-form-item>
        <el-form-item label="专属价格" prop="price">
          <el-input-number v-model="form.price" :min="0" :precision="2" :step="1" style="width: 100%" />
        </el-form-item>
        <el-form-item label="生效时间">
          <el-date-picker v-model="form.effectiveFrom" type="datetime" value-format="YYYY-MM-DDTHH:mm:ss" placeholder="立即生效" style="width: 100%" />
        </el-form-item>
        <el-form-item label="失效时间">
          <el-date-picker v-model="form.effectiveTo" type="datetime" value-format="YYYY-MM-DDTHH:mm:ss" placeholder="长期有效" style="width: 100%" />
        </el-form-item>
        <el-form-item label="初始状态">
          <el-radio-group v-model="form.status">
            <el-radio :value="0">草稿/停用</el-radio>
            <el-radio :value="1">启用</el-radio>
          </el-radio-group>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped lang="scss">
.customer-price-page { display: flex; flex-direction: column; gap: 18px; min-width: 0; }
.page-heading { display: flex; align-items: center; justify-content: space-between; gap: 16px; }
.page-heading h2 { margin: 0 0 7px; color: #273449; font-size: 22px; }
.page-heading p, .field-tip { margin: 0; color: #8b97a8; font-size: 12px; }
.field-tip { margin-top: 5px; }
</style>
