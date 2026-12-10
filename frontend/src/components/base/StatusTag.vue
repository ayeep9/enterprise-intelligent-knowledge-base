<template>
  <el-tag :type="type" :size="size" :effect="effect">{{ text }}</el-tag>
</template>

<script setup lang="ts">
import { computed } from 'vue'

/**
 * 状态标签（基础组件，无业务语义）
 *
 * 只负责"文案 + 颜色"的映射渲染；具体状态如何判定由调用方决定，
 * 因此组件本身可以被文档状态、解析状态、知识库可见性等多处复用。
 */
const props = withDefaults(
  defineProps<{
    text: string
    type?: 'info' | 'warning' | 'success' | 'danger' | 'primary'
    size?: 'large' | 'default' | 'small'
    effect?: 'dark' | 'light' | 'plain'
  }>(),
  { type: 'info', size: 'small', effect: 'light' }
)

const type = computed(() => props.type)
</script>
