<script setup lang="ts">
/** SpinKit 加载动画（sk-chase），替代 Element Plus 默认转圈。 */
withDefaults(defineProps<{ text?: string }>(), { text: '正在加载' })
</script>
<template>
  <div class="spin-loading" role="status" :aria-label="text">
    <div class="sk-chase">
      <div class="sk-chase-dot" />
      <div class="sk-chase-dot" />
      <div class="sk-chase-dot" />
      <div class="sk-chase-dot" />
      <div class="sk-chase-dot" />
      <div class="sk-chase-dot" />
    </div>
    <span>{{ text }}</span>
  </div>
</template>
<style scoped>
.spin-loading {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 14px;
  min-height: 100px;
  color: var(--text-muted);
  font-size: 13px;
  --sk-size: 36px;
  --sk-color: var(--color-primary);
}
</style>
