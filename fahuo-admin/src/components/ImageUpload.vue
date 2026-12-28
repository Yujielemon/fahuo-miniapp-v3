<script setup lang="ts">
import { computed, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { productApi } from '../api/products'
import { getErrorMessage } from '../api/error'

const props = withDefaults(defineProps<{
  modelValue: string | string[]
  usage: 'cover' | 'detail' | 'sku'
  multiple?: boolean
  limit?: number
  disabled?: boolean
}>(), {
  multiple: false,
  limit: 30,
  disabled: false,
})

const emit = defineEmits<{
  'update:modelValue': [value: string | string[]]
}>()

const fileInput = ref<HTMLInputElement>()
const uploading = ref(false)
const uploadPercent = ref(0)
const uploadLabel = ref('')

const urls = computed<string[]>(() => {
  if (Array.isArray(props.modelValue)) return props.modelValue
  return props.modelValue ? [props.modelValue] : []
})

function chooseFiles(): void {
  if (!props.disabled && !uploading.value) fileInput.value?.click()
}

async function handleFilesSelected(event: Event): Promise<void> {
  const input = event.target as HTMLInputElement
  const selected = Array.from(input.files || [])
  input.value = ''
  if (selected.length === 0) return

  const files = props.multiple ? selected : selected.slice(0, 1)
  if (props.multiple && urls.value.length + files.length > props.limit) {
    ElMessage.warning(`最多只能上传 ${props.limit} 张图片`)
    return
  }

  const allowedTypes = new Set(['image/jpeg', 'image/png', 'image/webp'])
  for (const file of files) {
    if (!allowedTypes.has(file.type)) {
      ElMessage.warning('仅支持 JPG、PNG、WebP 图片')
      return
    }
    if (file.size > 10 * 1024 * 1024) {
      ElMessage.warning('单张图片不能超过10MB')
      return
    }
  }

  uploading.value = true
  uploadPercent.value = 0
  const uploaded: string[] = []
  const totalBytes = files.reduce((sum, f) => sum + f.size, 0) || 1
  let doneBytes = 0
  try {
    for (let i = 0; i < files.length; i++) {
      const file = files[i]
      uploadLabel.value = files.length > 1 ? `正在上传第 ${i + 1} / ${files.length} 张` : '正在上传'
      const result = await productApi.uploadImage(file, props.usage, (percent) => {
        uploadPercent.value = Math.min(100, Math.round(((doneBytes + (file.size * percent) / 100) / totalBytes) * 100))
      })
      doneBytes += file.size
      uploadPercent.value = Math.round((doneBytes / totalBytes) * 100)
      uploaded.push(result.url)
    }
    uploadPercent.value = 100
    uploadLabel.value = '上传完成'

    if (props.multiple) {
      emit('update:modelValue', [...urls.value, ...uploaded])
    } else {
      emit('update:modelValue', uploaded[0] || '')
    }
    ElMessage.success(uploaded.length === 1 ? '图片上传成功' : `成功上传 ${uploaded.length} 张图片`)
  } catch (error) {
    if (uploaded.length > 0 && props.multiple) {
      emit('update:modelValue', [...urls.value, ...uploaded])
    }
    ElMessage.error(getErrorMessage(error))
  } finally {
    setTimeout(() => { uploading.value = false; uploadPercent.value = 0; uploadLabel.value = '' }, 800)
  }
}

function removeImage(index: number): void {
  if (props.disabled || uploading.value) return
  if (props.multiple) {
    emit('update:modelValue', urls.value.filter((_, itemIndex) => itemIndex !== index))
  } else {
    emit('update:modelValue', '')
  }
}
</script>

<template>
  <div class="image-uploader">
    <input
      ref="fileInput"
      class="file-input"
      type="file"
      accept="image/jpeg,image/png,image/webp"
      :multiple="multiple"
      :disabled="disabled || uploading"
      @change="handleFilesSelected"
    />

    <div class="image-grid">
      <div v-for="(url, index) in urls" :key="url" class="image-item">
        <el-image
          :src="url"
          fit="cover"
          :preview-src-list="urls"
          :initial-index="index"
          preview-teleported
          class="image-preview"
        />
        <el-button
          link
          type="danger"
          size="small"
          :disabled="disabled || uploading"
          @click="removeImage(index)"
        >
          移除
        </el-button>
      </div>

      <button
        v-if="!multiple || urls.length < limit"
        class="upload-trigger"
        type="button"
        :disabled="disabled || uploading"
        @click="chooseFiles"
      >
        <span class="upload-symbol">{{ uploading ? `${uploadPercent}%` : '+' }}</span>
        <span>{{ uploading ? uploadLabel : '选择图片' }}</span>
      </button>
    </div>

    <div v-if="uploading" class="upload-progress">
      <el-progress :percentage="uploadPercent" :status="uploadPercent >= 100 ? 'success' : undefined" />
      <span>{{ uploadLabel }} {{ uploadPercent }}%</span>
    </div>
    <p class="upload-hint">
      {{ multiple ? `最多 ${limit} 张，` : '' }}支持 JPG、PNG、WebP，单张不超过 10MB
    </p>
  </div>
</template>

<style scoped>
.image-uploader {
  width: 100%;
}

.file-input {
  display: none;
}

.image-grid {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-start;
  gap: 12px;
}

.image-item {
  display: flex;
  width: 104px;
  flex-direction: column;
  align-items: center;
  gap: 4px;
}

.image-preview,
.upload-trigger {
  width: 104px;
  height: 104px;
  border: 1px solid #dcdfe6;
  border-radius: 8px;
  background: #f7f8fa;
}

.upload-trigger {
  display: flex;
  cursor: pointer;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 4px;
  color: #606266;
  font: inherit;
  font-size: 12px;
}

.upload-trigger:hover {
  border-color: var(--el-color-primary);
  color: var(--el-color-primary);
}

.upload-trigger:disabled {
  cursor: not-allowed;
  opacity: 0.6;
}

.upload-symbol {
  font-size: 28px;
  line-height: 1;
}

.upload-progress { max-width: 320px; margin-top: 8px; font-size: 12px; color: #606266; }
.upload-hint {
  margin: 7px 0 0;
  color: #909399;
  font-size: 12px;
}
</style>
