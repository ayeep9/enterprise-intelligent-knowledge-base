<template>
  <div class="empty-state">
    <el-empty :description="description" :image-size="80">
      <slot />
    </el-empty>
  </div>
</template>

<script setup lang="ts">
/**
 * 空状态（基础组件，无业务语义）
 * 统一空列表的呈现，并预留操作插槽（如"新建知识库""上传文档"）。
 */
withDefaults(
  defineProps<{
    description?: string
  }>(),
  { description: '暂无数据' }
)
</script>

<style scoped>
.empty-state {
  padding: 8px 0;
}
</style>
