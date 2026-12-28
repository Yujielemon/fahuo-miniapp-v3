<script setup lang="ts">
import { ref } from 'vue'
import { ElMessage } from 'element-plus'
import { compareSize } from '../utils/skuSort'

export interface MatrixRow {
  skuCode: string
  colorName: string
  sizeName: string
  price: string
  specificationJson: string
}

const props = withDefaults(defineProps<{
  styleCode?: string
  basePrice?: string
  existingCodes?: string[]
}>(), { styleCode: '', basePrice: '', existingCodes: () => [] })

const rows = defineModel<MatrixRow[]>({ default: () => [] })

const dim1Name = ref('颜色')
const dim2Name = ref('尺码')
const dim1Input = ref('')
const dim2Input = ref('')
const useDim2 = ref(true)
const batchPrice = ref('')

function parseValues(input: string): string[] {
  return [...new Set(input.split(/[\s,，、/]+/).map((s) => s.trim()).filter(Boolean))]
}

function generate(): void {
  const colors = parseValues(dim1Input.value)
  const sizes = useDim2.value ? [...new Set(parseValues(dim2Input.value).map((v) => v.trim().toUpperCase()))].sort(compareSize) : ['']
  if (!colors.length) { ElMessage.warning(`请先输入${dim1Name.value}，多个值用空格分隔后回车`); return }
  if (useDim2.value && !sizes.filter(Boolean).length) { ElMessage.warning(`请先输入${dim2Name.value}`); return }
  const prefix = (props.styleCode || 'SKU').trim()
  const generated: MatrixRow[] = []
  for (const color of colors) {
    for (const size of sizes) {
      generated.push({
        skuCode: [prefix, color, size].filter(Boolean).join('-'),
        colorName: color,
        sizeName: size,
        price: props.basePrice || '',
        specificationJson: JSON.stringify({ [dim1Name.value]: color, ...(size ? { [dim2Name.value]: size } : {}) }),
      })
    }
  }
  rows.value = generated
  ElMessage.success(`已生成 ${generated.length} 个规格组合`)
}

function applyBatchPrice(): void {
  if (!batchPrice.value.trim()) { ElMessage.warning('请输入批量价格'); return }
  rows.value = rows.value.map((row) => ({ ...row, price: batchPrice.value.trim() }))
}

function removeRow(index: number): void {
  rows.value = rows.value.filter((_, i) => i !== index)
}

function isDuplicate(row: MatrixRow, index: number): boolean {
  return props.existingCodes.includes(row.skuCode)
    || rows.value.some((other, i) => i !== index && other.skuCode === row.skuCode)
}
</script>

<template>
  <div class="sku-matrix">
    <div class="matrix-dims">
      <div class="dim">
        <el-input v-model="dim1Name" class="dim-name" maxlength="16" />
        <el-input v-model="dim1Input" placeholder="如：黑色 白色 红色（空格分隔）" @keyup.enter="generate" />
      </div>
      <div class="dim">
        <el-checkbox v-model="useDim2">第二维度</el-checkbox>
        <el-input v-model="dim2Name" class="dim-name" maxlength="16" :disabled="!useDim2" />
        <el-input v-model="dim2Input" :disabled="!useDim2" placeholder="如：39 40 41 42 或 S M L XL" @keyup.enter="generate" />
      </div>
      <el-button type="primary" plain @click="generate">生成规格组合</el-button>
    </div>
    <p class="matrix-hint">库存不在这里填，规格生成后到「仓储物流 / 库存管理」走入库单据加库存。</p>
    <template v-if="rows.length">
      <div class="matrix-batch">
        <span>共 {{ rows.length }} 个组合</span>
        <el-input v-model="batchPrice" placeholder="批量价格" style="width: 140px" />
        <el-button @click="applyBatchPrice">批量设价</el-button>
      </div>
      <el-table :data="rows" max-height="320" size="small">
        <el-table-column label="规格编号" min-width="200">
          <template #default="{ row, $index }">
            <el-input v-model="row.skuCode" size="small" :class="{ dup: isDuplicate(row, $index) }" />
            <span v-if="isDuplicate(row, $index)" class="dup-tip">编号重复</span>
          </template>
        </el-table-column>
        <el-table-column :label="dim1Name" width="110"><template #default="{ row }">{{ row.colorName }}</template></el-table-column>
        <el-table-column v-if="useDim2" :label="dim2Name" width="90"><template #default="{ row }">{{ row.sizeName }}</template></el-table-column>
        <el-table-column label="价格" width="130">
          <template #default="{ row }"><el-input v-model="row.price" size="small" placeholder="基础价" /></template>
        </el-table-column>
        <el-table-column label="操作" width="70" fixed="right">
          <template #default="{ $index }"><el-button link type="danger" @click="removeRow($index)">删除</el-button></template>
        </el-table-column>
      </el-table>
    </template>
  </div>
</template>

<style scoped>
.sku-matrix { width: 100%; }
.matrix-dims { display: flex; flex-direction: column; gap: 10px; }
.dim { display: flex; align-items: center; gap: 10px; }
.dim-name { width: 90px; flex: 0 0 90px; }
.matrix-hint { margin: 8px 0; color: #909399; font-size: 12px; }
.matrix-batch { display: flex; align-items: center; gap: 10px; margin: 8px 0; font-size: 13px; color: #606266; }
.dup :deep(.el-input__wrapper) { box-shadow: 0 0 0 1px var(--el-color-danger) inset; }
.dup-tip { color: var(--el-color-danger); font-size: 12px; }
</style>
