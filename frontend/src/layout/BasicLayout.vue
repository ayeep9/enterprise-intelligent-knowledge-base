<template>
  <el-container class="layout-root">
    <!-- 左侧导航 -->
    <el-aside width="220px" class="layout-aside">
      <div class="logo">
        <el-icon :size="20"><Collection /></el-icon>
        <span class="logo-text">智能知识库</span>
      </div>
      <el-menu
        :default-active="activeMenu"
        router
        class="layout-menu"
        background-color="#001529"
        text-color="#c9d1d9"
        active-text-color="#ffffff"
      >
        <el-menu-item index="/dashboard">
          <el-icon><HomeFilled /></el-icon>
          <span>首页</span>
        </el-menu-item>
        <el-menu-item v-if="can('kb:list')" index="/knowledge-base">
          <el-icon><Files /></el-icon>
          <span>知识库管理</span>
        </el-menu-item>
        <el-menu-item v-if="can('doc:list')" index="/document">
          <el-icon><Document /></el-icon>
          <span>文档管理</span>
        </el-menu-item>
        <el-menu-item v-if="can('chat:ask')" index="/chat">
          <el-icon><ChatDotRound /></el-icon>
          <span>问答对话</span>
        </el-menu-item>
        <!-- 【P3-08】检索历史：所有登录用户可见（rag:history:list），只能看/删自己的记录 -->
        <el-menu-item v-if="can('rag:history:list')" index="/rag-history">
          <el-icon><Clock /></el-icon>
          <span>检索历史</span>
        </el-menu-item>
        <!-- 【P3-09】检索反馈管理：仅管理员可见（rag:feedback:list 只授予 ROLE_ADMIN） -->
        <el-menu-item v-if="can('rag:feedback:list')" index="/rag-feedback">
          <el-icon><Star /></el-icon>
          <span>检索反馈</span>
        </el-menu-item>
        <!-- 【P3-10】检索质量看板：管理员 + 知识库管理员可见（rag:quality:view） -->
        <el-menu-item v-if="can('rag:quality:view')" index="/rag-quality">
          <el-icon><TrendCharts /></el-icon>
          <span>检索质量看板</span>
        </el-menu-item>
        <!-- 【P2-26】异步任务管理：管理员 + 知识库管理员可见（async:task:list） -->
        <el-menu-item v-if="can('async:task:list')" index="/async-task">
          <el-icon><Tickets /></el-icon>
          <span>异步任务管理</span>
        </el-menu-item>
        <!-- 【P2-27】任务告警消息：管理员 + 知识库管理员可见（async:msg:list） -->
        <el-menu-item v-if="can('async:msg:list')" index="/async-message">
          <el-icon><Bell /></el-icon>
          <span>任务告警消息</span>
        </el-menu-item>
        <!-- 【P2-19】监控中心：仅管理员可见（monitor:dashboard:view） -->
        <el-sub-menu v-if="can('monitor:dashboard:view')" index="/monitor">
          <template #title>
            <el-icon><Monitor /></el-icon>
            <span>监控中心</span>
          </template>
          <el-menu-item index="/monitor/dashboard">
            <el-icon><DataLine /></el-icon>
            <span>全链路指标看板</span>
          </el-menu-item>
        </el-sub-menu>
      </el-menu>
    </el-aside>

    <el-container>
      <!-- 顶部栏 -->
      <el-header class="layout-header">
        <div class="header-title">{{ pageTitle }}</div>
        <div class="header-right">
          <el-tag v-if="mockEnabled" type="warning" size="small" effect="dark">Mock 模式</el-tag>
          <el-tag :type="appStore.backendOnline ? 'success' : 'danger'" size="small" effect="dark">
            {{ appStore.backendOnline ? '后端已连通' : '后端未连通' }}
          </el-tag>
          <el-dropdown @command="handleCommand">
            <span class="user-entry">
              <el-icon><UserFilled /></el-icon>
              <span>{{ userStore.displayName }}</span>
              <el-icon><ArrowDown /></el-icon>
            </span>
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item disabled>
                  权限码 {{ userStore.permissions.length }} 项
                </el-dropdown-item>
                <el-dropdown-item command="logout" divided>
                  <el-icon><SwitchButton /></el-icon>
                  <span>退出登录</span>
                </el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
        </div>
      </el-header>

      <!-- 内容区 -->
      <el-main class="layout-main">
        <router-view />
      </el-main>

      <el-footer class="layout-footer">
        企业智能知识库系统 · RAG 检索 + 轻量 Agent · 阶段9：前端页面
      </el-footer>
    </el-container>
  </el-container>
</template>

<script setup lang="ts">
import { computed, onMounted } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessageBox } from 'element-plus'
import { useAppStore } from '@/stores/app'
import { useUserStore } from '@/stores/user'
import { isMockEnabled } from '@/api/request'

/**
 * 后台管理布局：左侧菜单 + 顶部栏 + 内容区 + 页脚。
 * 菜单项按权限码显隐（"不能点"比"点了报无权"更好），不做复杂动画。
 */
const route = useRoute()
const router = useRouter()
const appStore = useAppStore()
const userStore = useUserStore()

const mockEnabled = isMockEnabled

/** 当前高亮菜单项，与路由路径一致 */
const activeMenu = computed(() => route.path)

/** 顶部栏标题，取自路由 meta.title */
const pageTitle = computed(() => route.meta?.title ?? '首页')

/**
 * 权限判断
 *
 * @param code 权限码
 * @returns 是否拥有
 */
function can(code: string): boolean {
  return userStore.hasPermission(code)
}

/**
 * 下拉菜单命令
 *
 * @param command 命令名
 */
async function handleCommand(command: string): Promise<void> {
  if (command !== 'logout') {
    return
  }
  try {
    await ElMessageBox.confirm('确认退出登录？', '提示', { type: 'warning' })
  } catch {
    return
  }
  await userStore.logout()
  await router.replace('/login')
}

// 进入布局时探测一次后端状态，顶部标签即可反映连通性
onMounted(() => {
  void appStore.checkBackend()
})
</script>

<style scoped>
.layout-root {
  height: 100%;
}

.layout-aside {
  background-color: #001529;
  overflow-x: hidden;
}

.logo {
  display: flex;
  align-items: center;
  gap: 8px;
  height: 56px;
  padding: 0 16px;
  color: #ffffff;
  font-size: 16px;
  font-weight: 600;
  border-bottom: 1px solid rgba(255, 255, 255, 0.08);
}

.layout-menu {
  border-right: none;
}

.layout-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  height: 56px;
  padding: 0 16px;
  background-color: #ffffff;
  border-bottom: 1px solid #e4e7ed;
}

.header-title {
  font-size: 16px;
  font-weight: 600;
}

.header-right {
  display: flex;
  align-items: center;
  gap: 12px;
}

.user-entry {
  display: flex;
  align-items: center;
  gap: 4px;
  cursor: pointer;
  outline: none;
}

.layout-main {
  padding: 16px;
  background-color: #f5f7fa;
  overflow-y: auto;
}

.layout-footer {
  display: flex;
  align-items: center;
  justify-content: center;
  height: 40px;
  color: #909399;
  font-size: 12px;
  background-color: #ffffff;
  border-top: 1px solid #e4e7ed;
}
</style>
