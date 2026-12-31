<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import type { UploadFile } from 'element-plus'
import { orderExportApi, type ExportFeedback, type OrderExportBatch, type TrackingImportResult } from '../../api/share'
import { exportFeedbackMessage, exportSkipReasonLabel } from '../../utils/exportFeedback'
import { getErrorMessage } from '../../api/error'
import { useAuthStore } from '../../stores/auth'

const auth = useAuthStore()
function todayShanghai(): string {
  const parts = new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit' }).formatToParts(new Date())
  const value = (type: string) => parts.find(p => p.type === type)?.value || ''
  return `${value('year')}-${value('month')}-${value('day')}`
}
const today = todayShanghai()
const form = reactive({ date: today, source: '', format: 'XLSX', reexport: false })
const exporting = ref(false)
const exportResult = ref<ExportFeedback | null>(null)
const exportMessage = ref('')
const importing = ref(false)
const importResult = ref<TrackingImportResult | null>(null)

const history = ref<OrderExportBatch[]>([])
const historyTotal = ref(0)
const historyPage = ref(1)
const historyLoading = ref(false)

async function loadHistory() {
  historyLoading.value = true
  try {
    const result = await orderExportApi.history({ page: historyPage.value, pageSize: 20 })
    history.value = result.items; historyTotal.value = result.total
  } catch (e) { ElMessage.error(getErrorMessage(e)) } finally { historyLoading.value = false }
}
async function doExport() {
  if (!form.date) { ElMessage.warning('请选择日期'); return }
  exporting.value = true
  exportResult.value = null; exportMessage.value = ''
  try {
    const result = await orderExportApi.exportOrders({
      date: form.date,
      source: form.source || undefined,
      format: form.format, reexport: form.reexport,
    })
    exportResult.value = result
    exportMessage.value = exportFeedbackMessage(result, form.reexport)
    if (result.skippedCount === null || result.skippedCount > 0 || result.orderCount === null)
      ElMessage.warning('导出完成，但有订单被跳过或统计未知，请看下方明细')
    else ElMessage.success(`导出完成：实际导出 ${result.orderCount} 单，文件已下载`)
    await loadHistory()
  } catch (e) {
    // 无可导出/下载失败：后端错误信息含跳过原因汇总；刷新历史核对是否已生成批次。
    ElMessage.error(getErrorMessage(e))
    await loadHistory()
  } finally { exporting.value = false }
}
async function onImportFile(file: UploadFile) {
  if (!file.raw) return
  importing.value = true
  importResult.value = null
  try {
    importResult.value = await orderExportApi.importTracking(file.raw)
    ElMessage.success(`单号回填完成：成功 ${importResult.value.succeeded}，失败 ${importResult.value.failed}`)
  } catch (e) { ElMessage.error(getErrorMessage(e)) } finally { importing.value = false }
}
onMounted(loadHistory)
</script>

<template>
  <el-card shadow="never">
    <template #header><strong>订单导出（千牛/菜鸟打单）</strong></template>
    <el-alert title="按付款日导出已付款待发货订单，导入千牛/菜鸟打单后，在下方回填快递单号。已导出订单默认不重复导出，重新导出须勾选并会记录日志。" type="info" :closable="false" />
    <el-form inline style="margin-top: 14px">
      <el-form-item label="日期">
        <el-date-picker v-model="form.date" type="date" value-format="YYYY-MM-DD" placeholder="付款日期" />
      </el-form-item>
      <el-form-item label="来源">
        <el-select v-model="form.source" clearable placeholder="全部来源" style="width: 150px">
          <el-option value="NORMAL" label="普通订单" />
          <el-option value="SHARE" label="分享单" />
        </el-select>
      </el-form-item>
      <el-form-item label="格式">
        <el-select v-model="form.format" style="width: 120px">
          <el-option value="XLSX" label="Excel" />
          <el-option value="CSV" label="CSV" />
        </el-select>
      </el-form-item>
      <el-form-item><el-checkbox v-model="form.reexport">包含已导出（重新导出）</el-checkbox></el-form-item>
      <el-button v-if="auth.hasPermission('ORDER_EXPORT')" type="primary" :loading="exporting" @click="doExport">导出并下载</el-button>
    </el-form>

    <template v-if="exportResult">
      <el-alert
        :title="exportMessage"
        :type="exportResult.skippedCount === 0 && exportResult.orderCount !== null ? 'success' : 'warning'"
        :closable="false" style="margin-top: 12px"
      />
      <el-table v-if="exportResult.skipped.length" :data="exportResult.skipped" style="margin-top: 10px">
        <el-table-column prop="orderId" label="订单ID" width="140" />
        <el-table-column label="跳过原因" min-width="260">
          <template #default="{ row }">{{ exportSkipReasonLabel(row.code) }}（{{ row.code }}）</template>
        </el-table-column>
      </el-table>
      <div v-if="exportResult.truncated" class="el-upload__tip">跳过明细已截断，上表仅为前部部分订单；总数与分原因计数汇总见上方提示。操作日志同样限长，也只能看到汇总与部分明细，看不到完整名单。</div>
    </template>

    <el-divider content-position="left">单号回填</el-divider>
    <el-upload
      v-if="auth.hasPermission('ORDER_EXPORT')"
      :auto-upload="false" :show-file-list="false" accept=".csv,.txt"
      :on-change="onImportFile"
    >
      <el-button :loading="importing">上传回填 CSV（订单编号,快递公司,单号）</el-button>
      <template #tip><div class="el-upload__tip">失败行不整批回滚，失败清单在下方展示。</div></template>
    </el-upload>
    <template v-if="importResult">
      <el-alert
        :title="`回填结果：成功 ${importResult.succeeded} 条，失败 ${importResult.failed} 条`"
        :type="importResult.failed ? 'warning' : 'success'" :closable="false" style="margin-top: 12px"
      />
      <el-table v-if="importResult.results.some(r => !r.success)" :data="importResult.results.filter(r => !r.success)" style="margin-top: 10px">
        <el-table-column prop="line" label="行号" width="90" />
        <el-table-column prop="orderNo" label="订单编号" min-width="200" />
        <el-table-column prop="code" label="错误码" min-width="160" />
        <el-table-column prop="message" label="失败原因" min-width="240" />
      </el-table>
    </template>

    <el-divider content-position="left">导出历史</el-divider>
    <el-table :data="history" v-loading="historyLoading">
      <el-table-column prop="batchNo" label="批次号" min-width="180"><template #default="{ row }">{{ row.batchNo || row.id }}</template></el-table-column>
      <el-table-column prop="filterDate" label="筛选日期" min-width="140" />
      <el-table-column prop="format" label="格式" width="90" />
      <el-table-column prop="orderCount" label="订单数" width="100" />
      <el-table-column prop="source" label="来源" width="120"><template #default="{ row }">{{ row.filterSource === 'SHARE' ? '分享单' : row.filterSource === 'NORMAL' ? '普通订单' : '全部' }}</template></el-table-column>
      <el-table-column prop="createdByName" label="操作人" min-width="120" />
      <el-table-column prop="createdAt" label="导出时间" min-width="170" />
      <el-table-column label="重新导出" width="100"><template #default="{ row }">{{ row.reexport ? '是' : '否' }}</template></el-table-column>
    </el-table>
    <el-pagination v-model:current-page="historyPage" :page-size="20" :total="historyTotal" layout="total,prev,pager,next" @current-change="loadHistory" />
  </el-card>
</template>
