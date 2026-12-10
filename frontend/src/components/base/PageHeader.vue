<template>
  <div class="page-header">
    <div class="page-header__main">
      <div class="page-header__title">{{ title }}</div>
      <div v-if="description" class="page-header__desc text-muted">{{ description }}</div>
    </div>
    <div class="page-header__actions">
      <slot name="actions" />
    </div>
  </div>
</template>

<script setup lang="ts">
/**
 * 页面标题栏（基础组件，无业务语义）
 * 左标题/说明、右操作区，页面之间保持一致的信息层级。
 */
defineProps<{
  title: string
  description?: string
}>()
</script>

<style scoped>
.page-header {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  margin-bottom: 12px;
}

.page-header__title {
  font-size: 16px;
  font-weight: 600;
}

.page-header__desc {
  margin-top: 4px;
  font-size: 12px;
}

.page-header__actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}
</style>
