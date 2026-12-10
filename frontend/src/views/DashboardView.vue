<template>
  <div>
    <!-- 项目概览 -->
    <el-card class="card-gap" shadow="never">
      <template #header>
        <span class="card-title">项目概览</span>
      </template>
      <el-descriptions :column="2" border>
        <el-descriptions-item label="项目名称">企业智能知识库系统</el-descriptions-item>
        <!-- [改动1] 删除「当前阶段」行（该字段与实际阶段容易不一致，且需求要求移除） -->
        <el-descriptions-item label="后端框架">Spring Boot 3.5 + JDK 17</el-descriptions-item>
        <el-descriptions-item label="前端框架">Vue 3 + TypeScript + Element Plus</el-descriptions-item>
        <el-descriptions-item label="向量库">Milvus（已接入）</el-descriptions-item>
        <el-descriptions-item label="对象存储">MinIO（已接入）</el-descriptions-item>
        <el-descriptions-item label="缓存 / 会话">Redis（已接入）</el-descriptions-item>
        <el-descriptions-item label="Agent">ReAct + 3 个工具（已接入）</el-descriptions-item>
      </el-descriptions>
    </el-card>

    <!-- 连通性自检：本阶段的验收入口 -->
    <el-card shadow="never">
      <template #header>
        <span class="card-title">前后端连通性自检</span>
      </template>

      <el-space wrap>
        <el-button type="primary" :loading="loading" @click="handleCheck">
          <el-icon><Connection /></el-icon>
          <span>检测后端连通性</span>
        </el-button>
        <span v-if="appStore.lastCheckTime" class="text-muted">
          最近检测：{{ appStore.lastCheckTime }}
        </span>
      </el-space>

      <el-alert
        v-if="checked"
        class="result-alert"
        :type="appStore.backendOnline ? 'success' : 'error'"
        :title="appStore.backendOnline ? '后端连通正常' : '后端连通失败'"
        :description="
          appStore.backendOnline
            ? '前端 → Vite 代理 → 后端 Controller → 统一响应体 链路已打通'
            : '请确认后端已在 8080 端口启动（mvn spring-boot:run）'
        "
        show-icon
        :closable="false"
      />

      <el-descriptions v-if="appStore.backendOnline && appStore.backendInfo" :column="2" border class="result-detail">
        <el-descriptions-item label="应用名">{{ appStore.backendInfo.application }}</el-descriptions-item>
        <el-descriptions-item label="版本">{{ appStore.backendInfo.version }}</el-descriptions-item>
        <!-- [改动2] 删除「服务端阶段」行（后端返回的 stage 与前端阶段口径不一致，需求要求移除） -->
        <el-descriptions-item label="服务端时间">{{ appStore.backendInfo.serverTime }}</el-descriptions-item>
        <el-descriptions-item label="traceId" :span="2">
          <span class="text-mono">{{ appStore.lastTraceId || '-' }}</span>
        </el-descriptions-item>
      </el-descriptions>
    </el-card>
  </div>
</template>

<script setup lang="ts">
// [改动3] 新增 onMounted / onUnmounted：挂载自动拉取 + 定时刷新 + 离开时清理
import { onMounted, onUnmounted, ref } from 'vue'
import { useAppStore } from '@/stores/app'

/**
 * 首页：项目概览 + 后端连通性自检
 *
 * 页面挂载即调用后端 /api/health/ping，验证「前端 → 后端 → 统一响应体 → traceId」整条链路，
 * 拿到服务端时间后每 30 秒静默刷新一次；离开页面时清理定时器，避免定时器与内存泄漏。
 * 排查"页面看起来不对"时，先看这里的连通性信息。
 *
 * 注：页头「后端已连通」由布局组件（BasicLayout）挂载时探测，两者互不影响；
 * 本页不再依赖布局的探测结果，自己保证「打开页面就有服务端时间」。
 */
const appStore = useAppStore()

/** [改动3] 自动刷新间隔：30 秒 */
const AUTO_REFRESH_INTERVAL = 30_000

const loading = ref(false)
const checked = ref(false)

/** [改动3] 自动刷新定时器句柄（onUnmounted 清理） */
let refreshTimer: ReturnType<typeof setInterval> | undefined

async function handleCheck(): Promise<void> {
  loading.value = true
  try {
    await appStore.checkBackend()
    checked.value = true
  } finally {
    loading.value = false
  }
}

/**
 * [改动3] 静默刷新：只更新数据、不切换按钮 loading，
 * 避免每 30 秒按钮闪一下（也避免与用户手动点击时的 loading 状态互相干扰）。
 */
async function refreshQuietly(): Promise<void> {
  await appStore.checkBackend()
}

// [改动4] 挂载即拉取后端时间；随后每 30 秒自动刷新
onMounted(async () => {
  await handleCheck()
  refreshTimer = setInterval(refreshQuietly, AUTO_REFRESH_INTERVAL)
})

// [改动5] 离开页面清理定时器，防止内存泄漏
onUnmounted(() => {
  if (refreshTimer) {
    clearInterval(refreshTimer)
    refreshTimer = undefined
  }
})
</script>

<style scoped>
.card-title {
  font-weight: 600;
}

.result-alert {
  margin-top: 16px;
}

.result-detail {
  margin-top: 16px;
}
</style>
