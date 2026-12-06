<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import type { FormInstance, FormRules } from 'element-plus'
import { getErrorMessage } from '../../api/error'
import {
  priceRuleApi,
  type PriceRule,
  type PriceRuleHistory,
  type PriceRulePayload,
} from '../../api/price-rules'

const loading = ref(false)
const rows = ref<PriceRule[]>([])
const total = ref(0)
const page = ref(1)
const pageSize = ref(20)
const filters = reactive({
  q: '',
  ruleType: '',
  status: '' as number | '',
})

const dialogVisible = ref(false)
const saving = ref(false)
const formRef = ref<FormInstance>()
const editingId = ref<number | null>(null)
const form = reactive<PriceRulePayload>({
  ruleCode: '',
  ruleName: '',
  ruleType: '',
  scopeType: '',
  scopeJson: '{}',
  conditionJson: '{}',
  actionJson: '{}',
  priority: 0,
  stackingPolicy: 'UNSPECIFIED',
  effectiveFrom: null,
  effectiveTo: null,
})

const formRules: FormRules = {
  ruleCode: [{ required: true, message: '请输入规则编码', trigger: 'blur' }],
  ruleName: [{ required: true, message: '请输入规则名称', trigger: 'blur' }],
  ruleType: [{ required: true, message: '请输入规则类型编码', trigger: 'blur' }],
  scopeType: [{ required: true, message: '请输入适用范围编码', trigger: 'blur' }],
}

const historyVisible = ref(false)
const historyLoading = ref(false)
const historyRows = ref<PriceRuleHistory[]>([])
const historyRuleName = ref('')

function errorText(error: unknown): string {
  return getErrorMessage(error)
}

function formatDate(value: string | null): string {
  return value ? value.replace('T', ' ').slice(0, 19) : '不限'
}

function formatJson(value: string | null): string {
  if (!value) return '—'
  try {
    return JSON.stringify(JSON.parse(value), null, 2)
  } catch {
    return value
  }
}

async function loadRules(): Promise<void> {
  loading.value = true
  try {
    const result = await priceRuleApi.list({
      q: filters.q.trim() || undefined,
      ruleType: filters.ruleType.trim() || undefined,
      status: filters.status === '' ? undefined : filters.status,
      page: page.value,
      pageSize: pageSize.value,
    })
    rows.value = result.items
    total.value = result.total
  } catch (error) {
    ElMessage.error(errorText(error))
  } finally {
    loading.value = false
  }
}

function search(): void {
  page.value = 1
  void loadRules()
}

function resetFilters(): void {
  filters.q = ''
  filters.ruleType = ''
  filters.status = ''
  page.value = 1
  void loadRules()
}

function resetForm(): void {
  Object.assign(form, {
    ruleCode: '',
    ruleName: '',
    ruleType: '',
    scopeType: '',
    scopeJson: '{}',
    conditionJson: '{}',
    actionJson: '{}',
    priority: 0,
    stackingPolicy: 'EXCLUSIVE',
    effectiveFrom: null,
    effectiveTo: null,
  })
}

function openCreate(): void {
  editingId.value = null
  resetForm()
  dialogVisible.value = true
}

function openEdit(row: PriceRule): void {
  editingId.value = row.id
  Object.assign(form, {
    ruleCode: row.ruleCode,
    ruleName: row.ruleName,
    ruleType: row.ruleType,
    scopeType: row.scopeType,
    scopeJson: row.scopeJson,
    conditionJson: row.conditionJson,
    actionJson: row.actionJson,
    priority: row.priority,
    stackingPolicy: row.stackingPolicy,
    effectiveFrom: row.effectiveFrom,
    effectiveTo: row.effectiveTo,
  })
  dialogVisible.value = true
}

async function saveRule(): Promise<void> {
  if (!formRef.value) return
  try {
    await formRef.value.validate()
  } catch {
    return
  }

  for (const [label, value] of [
    ['适用范围', form.scopeJson],
    ['触发条件', form.conditionJson],
    ['价格动作', form.actionJson],
  ] as const) {
    try {
      JSON.parse(value || '{}')
    } catch {
      ElMessage.warning(`${label}必须是有效的 JSON`)
      return
    }
  }

  saving.value = true
  try {
    const payload: PriceRulePayload = {
      ...form,
      effectiveFrom: form.effectiveFrom || null,
      effectiveTo: form.effectiveTo || null,
      priority: Number(form.priority) || 0,
    }
    if (editingId.value) {
      await priceRuleApi.update(editingId.value, payload)
      ElMessage.success('价格规则已更新')
    } else {
      await priceRuleApi.create(payload)
      ElMessage.success('价格规则已创建，当前为草稿状态')
    }
    dialogVisible.value = false
    await loadRules()
  } catch (error) {
    ElMessage.error(errorText(error))
  } finally {
    saving.value = false
  }
}

async function toggleStatus(row: PriceRule): Promise<void> {
  const enabling = row.status !== 1
  try {
    await ElMessageBox.confirm(
      enabling
        ? '启用后仅保存规则启用状态。当前版本尚未接入正式订单计价引擎，不会改变订单成交价；请先确认规则类型、条件和动作已按方案 E 核对。'
        : '停用后该规则将不再参与后续规则匹配。确定停用吗？',
      enabling ? '确认启用价格规则' : '确认停用价格规则',
      { type: 'warning', confirmButtonText: '确认', cancelButtonText: '取消' }
    )
    await priceRuleApi.setStatus(row.id, enabling ? 1 : 0)
    ElMessage.success(enabling ? '价格规则已启用' : '价格规则已停用')
    await loadRules()
  } catch (error) {
    if (error !== 'cancel' && error !== 'close') {
      ElMessage.error(errorText(error))
    }
  }
}

async function openHistory(row: PriceRule): Promise<void> {
  historyRuleName.value = row.ruleName
  historyVisible.value = true
  historyLoading.value = true
  try {
    historyRows.value = await priceRuleApi.history(row.id)
  } catch (error) {
    ElMessage.error(errorText(error))
  } finally {
    historyLoading.value = false
  }
}

onMounted(() => {
  void loadRules()
})
</script>

<template>
  <div class="price-center-page">
    <div class="page-heading">
      <div>
        <h2>商品价格中心</h2>
        <p>统一维护价格规则配置、适用条件、规则版本和操作历史</p>
      </div>
      <el-button type="primary" @click="openCreate">新增价格规则</el-button>
    </div>

    <el-alert
      title="当前页面提供通用规则配置与版本管理。具体规则类型、优先级及互斥/叠加语义以方案 E 原始规则清单为准；规则语义未核对前，不应将新建规则用于正式订单计价。"
      type="warning"
      :closable="false"
      show-icon
    />

    <el-card shadow="never" class="filter-card">
      <el-form :inline="true" :model="filters" @submit.prevent="search">
        <el-form-item label="规则搜索">
          <el-input
            v-model="filters.q"
            clearable
            placeholder="规则名称 / 规则编码"
            style="width: 240px"
            @keyup.enter="search"
          />
        </el-form-item>
        <el-form-item label="规则类型">
          <el-input
            v-model="filters.ruleType"
            clearable
            placeholder="规则类型编码"
            style="width: 180px"
          />
        </el-form-item>
        <el-form-item label="状态">
          <el-select v-model="filters.status" clearable placeholder="全部状态" style="width: 130px">
            <el-option label="草稿/停用" :value="0" />
            <el-option label="启用" :value="1" />
          </el-select>
        </el-form-item>
        <el-form-item>
          <el-button type="primary" @click="search">查询</el-button>
          <el-button @click="resetFilters">重置</el-button>
        </el-form-item>
      </el-form>
    </el-card>

    <el-card shadow="never" class="table-card">
      <div class="table-summary">
        <strong>价格规则列表</strong>
        <span>共 {{ total }} 条规则</span>
      </div>
      <el-table v-loading="loading" :data="rows" row-key="id">
        <el-table-column prop="ruleCode" label="规则编码" min-width="130" />
        <el-table-column prop="ruleName" label="规则名称" min-width="150" />
        <el-table-column prop="ruleType" label="规则类型" min-width="130" />
        <el-table-column prop="scopeType" label="适用范围" min-width="120" />
        <el-table-column prop="priority" label="优先级" width="90" align="center" />
        <el-table-column prop="stackingPolicy" label="叠加策略" width="110" />
        <el-table-column label="生效时间" min-width="190">
          <template #default="{ row }">
            {{ formatDate(row.effectiveFrom) }} 至 {{ formatDate(row.effectiveTo) }}
          </template>
        </el-table-column>
        <el-table-column label="版本" width="80" align="center">
          <template #default="{ row }">V{{ row.version }}</template>
        </el-table-column>
        <el-table-column label="状态" width="100" align="center">
          <template #default="{ row }">
            <el-tag :type="row.status === 1 ? 'success' : 'info'">
              {{ row.status === 1 ? '启用' : '草稿/停用' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作" fixed="right" width="230">
          <template #default="{ row }">
            <el-button link type="primary" @click="openEdit(row)">编辑</el-button>
            <el-button link type="primary" @click="openHistory(row)">历史</el-button>
            <el-button
              link
              :type="row.status === 1 ? 'warning' : 'success'"
              @click="toggleStatus(row)"
            >
              {{ row.status === 1 ? '停用' : '启用' }}
            </el-button>
          </template>
        </el-table-column>
        <template #empty><el-empty description="暂无价格规则" /></template>
      </el-table>
      <div class="pagination-wrap">
        <el-pagination
          v-model:current-page="page"
          v-model:page-size="pageSize"
          :total="total"
          :page-sizes="[10, 20, 50, 100]"
          layout="total, sizes, prev, pager, next, jumper"
          @current-change="loadRules"
          @size-change="search"
        />
      </div>
    </el-card>

    <el-dialog
      v-model="dialogVisible"
      :title="editingId ? '编辑价格规则' : '新增价格规则'"
      width="860px"
      top="4vh"
      destroy-on-close
    >
      <el-form ref="formRef" :model="form" :rules="formRules" label-width="120px">
        <el-row :gutter="18">
          <el-col :xs="24" :sm="12">
            <el-form-item label="规则编码" prop="ruleCode">
              <el-input v-model="form.ruleCode" maxlength="64" />
            </el-form-item>
          </el-col>
          <el-col :xs="24" :sm="12">
            <el-form-item label="规则名称" prop="ruleName">
              <el-input v-model="form.ruleName" maxlength="128" />
            </el-form-item>
          </el-col>
          <el-col :xs="24" :sm="12">
            <el-form-item label="规则类型编码" prop="ruleType">
              <el-input v-model="form.ruleType" maxlength="32" placeholder="按方案 E 已确认编码填写" />
            </el-form-item>
          </el-col>
          <el-col :xs="24" :sm="12">
            <el-form-item label="适用范围编码" prop="scopeType">
              <el-input v-model="form.scopeType" maxlength="32" placeholder="按方案 E 已确认范围填写" />
            </el-form-item>
          </el-col>
          <el-col :xs="24" :sm="12">
            <el-form-item label="优先级">
              <el-input-number v-model="form.priority" :min="-100000" :max="100000" />
            </el-form-item>
          </el-col>
          <el-col :xs="24" :sm="12">
            <el-form-item label="叠加策略编码">
              <el-input v-model="form.stackingPolicy" maxlength="24" />
            </el-form-item>
          </el-col>
          <el-col :xs="24" :sm="12">
            <el-form-item label="生效时间">
              <el-date-picker
                v-model="form.effectiveFrom"
                type="datetime"
                value-format="YYYY-MM-DDTHH:mm:ss"
                placeholder="立即生效"
                style="width: 100%"
              />
            </el-form-item>
          </el-col>
          <el-col :xs="24" :sm="12">
            <el-form-item label="失效时间">
              <el-date-picker
                v-model="form.effectiveTo"
                type="datetime"
                value-format="YYYY-MM-DDTHH:mm:ss"
                placeholder="长期有效"
                style="width: 100%"
              />
            </el-form-item>
          </el-col>
          <el-col :span="24">
            <el-form-item label="适用范围 JSON">
              <el-input v-model="form.scopeJson" type="textarea" :rows="3" />
            </el-form-item>
          </el-col>
          <el-col :span="24">
            <el-form-item label="触发条件 JSON">
              <el-input v-model="form.conditionJson" type="textarea" :rows="3" />
            </el-form-item>
          </el-col>
          <el-col :span="24">
            <el-form-item label="价格动作 JSON">
              <el-input v-model="form.actionJson" type="textarea" :rows="3" />
            </el-form-item>
          </el-col>
        </el-row>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="saveRule">保存规则</el-button>
      </template>
    </el-dialog>

    <el-drawer
      v-model="historyVisible"
      :title="'价格规则历史 · ' + historyRuleName"
      size="min(960px, 96vw)"
    >
      <el-table v-loading="historyLoading" :data="historyRows" row-key="id">
        <el-table-column prop="ruleVersion" label="版本" width="80">
          <template #default="{ row }">V{{ row.ruleVersion }}</template>
        </el-table-column>
        <el-table-column prop="changeType" label="变更类型" width="110" />
        <el-table-column prop="operatorId" label="操作人ID" width="110" />
        <el-table-column label="变更时间" min-width="170">
          <template #default="{ row }">{{ formatDate(row.createdAt) }}</template>
        </el-table-column>
        <el-table-column label="变更前快照" min-width="280">
          <template #default="{ row }">
            <pre class="snapshot">{{ formatJson(row.beforeSnapshot) }}</pre>
          </template>
        </el-table-column>
        <el-table-column label="变更后快照" min-width="280">
          <template #default="{ row }">
            <pre class="snapshot">{{ formatJson(row.afterSnapshot) }}</pre>
          </template>
        </el-table-column>
      </el-table>
    </el-drawer>
  </div>
</template>

<style scoped lang="scss">
.price-center-page {
  display: flex;
  flex-direction: column;
  gap: 18px;
  min-width: 0;
}

.page-heading,
.table-summary {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
}

.page-heading {
  h2 {
    margin: 0 0 7px;
    color: #273449;
    font-size: 22px;
  }

  p {
    margin: 0;
    color: #8b97a8;
    font-size: 13px;
  }
}

.filter-card,
.table-card {
  border: none;
  border-radius: 10px;
}

.table-summary {
  margin-bottom: 16px;

  span {
    color: #8b97a8;
    font-size: 13px;
  }
}

.pagination-wrap {
  display: flex;
  justify-content: flex-end;
  padding-top: 18px;
}

.snapshot {
  max-height: 240px;
  overflow: auto;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  font-size: 11px;
}
</style>
