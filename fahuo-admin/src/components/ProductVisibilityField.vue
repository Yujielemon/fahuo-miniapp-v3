<script setup lang="ts">
import type { ProductVisibility } from '../api/products'

// 商品编辑表单中的可见性选项：公开（进列表/搜索）/ 仅分享（只凭分享卡片进入）。
// 接入方式（views/products/index.vue 编辑表单内一行）：
//   <ProductVisibilityField v-model="productForm.visibility" />
// productForm 带 visibility 回填（api/products.ts 已加字段）；保存时若与原值不同，
// 调 shareLinkApi.setProductVisibility(productId, visibility)（PUT /v1/admin/share-links/product-visibility）。
const model = defineModel<ProductVisibility>({ default: 'PUBLIC' })
</script>

<template>
  <el-form-item label="可见性" prop="visibility">
    <el-radio-group v-model="model">
      <el-radio value="PUBLIC">公开（商品列表/搜索可见）</el-radio>
      <el-radio value="SHARE_ONLY">仅分享（小程序列表不可见，凭分享卡片进入）</el-radio>
    </el-radio-group>
  </el-form-item>
</template>
