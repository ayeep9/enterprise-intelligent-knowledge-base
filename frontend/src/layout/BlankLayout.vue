<template>
  <div class="blank-layout">
    <router-view />
  </div>
</template>

<script setup lang="ts">
/**
 * 空布局：登录页等不需要侧边栏/顶部栏的页面使用。
 * 只做居中，不做任何装饰性设计。
 */
</script>

<style scoped>
.blank-layout {
  display: flex;
  align-items: center;
  justify-content: center;
  height: 100%;
  background-color: #f5f7fa;
}
</style>
