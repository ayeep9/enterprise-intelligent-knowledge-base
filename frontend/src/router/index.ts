import { createRouter, createWebHistory, type RouteRecordRaw } from 'vue-router'
import { ElMessage } from 'element-plus'
import BasicLayout from '@/layout/BasicLayout.vue'
import BlankLayout from '@/layout/BlankLayout.vue'
import { useUserStore } from '@/stores/user'

/** 路由元信息类型声明：标题、免登录、所需权限码 */
declare module 'vue-router' {
  interface RouteMeta {
    /** 页面标题，用于 document.title 与顶部栏 */
    title?: string
    /** 免登录页面（登录页） */
    public?: boolean
    /** 访问该页所需的权限码，取后端 UserInfoResponse.permissions */
    permission?: string
  }
}

/**
 * 路由表
 *
 * 权限控制分两层：本文件负责"页面级"拦截（meta.permission），
 * 页面内按钮级显隐用 `useUserStore().hasPermission(code)`。
 * 两层都用后端下发的权限码，不在前端硬编码角色。
 */
const routes: RouteRecordRaw[] = [
  {
    // 登录页用空布局（居中卡片，无侧边栏）
    path: '/login',
    component: BlankLayout,
    children: [
      {
        path: '',
        name: 'Login',
        component: () => import('@/views/LoginView.vue'),
        meta: { title: '登录', public: true }
      }
    ]
  },
  {
    path: '/',
    component: BasicLayout,
    redirect: '/dashboard',
    children: [
      {
        path: 'dashboard',
        name: 'Dashboard',
        component: () => import('@/views/DashboardView.vue'),
        meta: { title: '首页' }
      },
      {
        path: 'knowledge-base',
        name: 'KnowledgeBase',
        component: () => import('@/views/KnowledgeBaseView.vue'),
        meta: { title: '知识库管理', permission: 'kb:list' }
      },
      {
        path: 'document',
        name: 'Document',
        component: () => import('@/views/DocumentView.vue'),
        meta: { title: '文档管理', permission: 'doc:list' }
      },
      {
        path: 'chat',
        name: 'Chat',
        component: () => import('@/views/ChatView.vue'),
        meta: { title: '问答对话', permission: 'chat:ask' }
      },
      {
        // 【P3-08】检索历史：三个角色都授予（rag:history:list，见 db/29-rag-query-history.sql）
        // 页面内「删除 / 批量删除」另有 rag:history:remove 要求；
        // 管理员可在页面内切换"查看全部用户"（普通用户只能看自己的记录）
        path: 'rag-history',
        name: 'RagQueryHistory',
        component: () => import('@/views/RagQueryHistoryView.vue'),
        meta: { title: '检索历史', permission: 'rag:history:list' }
      },
      {
        // 【P3-09】检索结果反馈管理：仅管理员（rag:feedback:list 只授予 ROLE_ADMIN，见
        // db/30-rag-query-feedback.sql）；页面内的点赞/点踩入口在【检索历史】详情弹窗里，
        // 另有 rag:feedback:submit 要求（三个角色都有）
        path: 'rag-feedback',
        name: 'RagFeedback',
        component: () => import('@/views/RagFeedbackView.vue'),
        meta: { title: '检索反馈', permission: 'rag:feedback:list' }
      },
      {
        // 【P3-10】检索质量统计看板：管理员 + 知识库管理员（rag:quality:view，见
        // db/31-rag-quality-permission.sql）；数据权限由后端下推
        // （知识库管理员仅统计自己可读的知识库范围）
        path: 'rag-quality',
        name: 'RagQuality',
        component: () => import('@/views/RagQualityDashboard.vue'),
        meta: { title: '检索质量看板', permission: 'rag:quality:view' }
      },
      {
        // 【P2-03】向量死信管理：仅管理员（vector:dl:list 只授予 ROLE_ADMIN）
        path: 'vector-dead-letter',
        name: 'VectorDeadLetter',
        component: () => import('@/views/VectorDeadLetterView.vue'),
        meta: { title: '向量死信管理', permission: 'vector:dl:list' }
      },
      {
        // 【P2-08】知识库计数修复：仅管理员（kb:count:recalc 只授予 ROLE_ADMIN）
        path: 'kb-count-recalc',
        name: 'KbCountRecalc',
        component: () => import('@/views/KbCountRecalcView.vue'),
        meta: { title: '知识库计数修复', permission: 'kb:count:recalc' }
      },
      {
        // 【P2-09】知识库计数巡检：仅管理员（kb:count:inspect 只授予 ROLE_ADMIN）
        path: 'kb-count-inspect',
        name: 'KbCountInspect',
        component: () => import('@/views/KbCountInspectView.vue'),
        meta: { title: '知识库计数巡检', permission: 'kb:count:inspect' }
      },
      {
        // 【P2-12】知识库回收站：仅管理员（kb:recycle:list 只授予 ROLE_ADMIN）
        path: 'kb-recycle',
        name: 'KbRecycle',
        component: () => import('@/views/KbRecycleBinView.vue'),
        meta: { title: '知识库回收站', permission: 'kb:recycle:list' }
      },
      {
        // 【P2-14】系统操作审计日志：仅管理员（audit:log:list 只授予 ROLE_ADMIN）
        path: 'audit-log',
        name: 'AuditLog',
        component: () => import('@/views/AuditLogView.vue'),
        meta: { title: '系统操作审计日志', permission: 'audit:log:list' }
      },
      {
        // 【P2-13】文档回收站：仅管理员（doc:recycle:list 只授予 ROLE_ADMIN）
        path: 'doc-recycle',
        name: 'DocRecycle',
        component: () => import('@/views/DocRecycleBinView.vue'),
        meta: { title: '文档回收站', permission: 'doc:recycle:list' }
      },
      {
        // 【P2-16】解析任务调度：仅管理员（parse:task:list 只授予 ROLE_ADMIN）
        path: 'parse-task',
        name: 'ParseTask',
        component: () => import('@/views/ParseTaskView.vue'),
        meta: { title: '解析任务调度', permission: 'parse:task:list' }
      },
      {
        // 【P2-16】解析死信管理：仅管理员（parse:dl:list 只授予 ROLE_ADMIN）
        path: 'parse-dead-letter',
        name: 'ParseDeadLetter',
        component: () => import('@/views/ParseDlView.vue'),
        meta: { title: '解析死信管理', permission: 'parse:dl:list' }
      },
      {
        // 【P2-19】监控中心 - 全链路指标看板：仅管理员
        // （monitor:dashboard:view 为页面/菜单权限，db/19-monitor-dashboard-permission.sql 只授予 ROLE_ADMIN；
        //   页面内调用的 P2-18 指标接口另有 monitor:view 要求）
        path: 'monitor/dashboard',
        name: 'MonitorDashboard',
        component: () => import('@/views/MonitorDashboardView.vue'),
        meta: { title: '全链路指标看板', permission: 'monitor:dashboard:view' }
      },
      {
        // 【P2-26】异步任务管理：管理员 + 知识库管理员（async:task:list，见 db/26-async-task.sql）
        // 页面内"取消"按钮另有 async:task:cancel 要求
        path: 'async-task',
        name: 'AsyncTask',
        component: () => import('@/views/AsyncTaskView.vue'),
        meta: { title: '异步任务管理', permission: 'async:task:list' }
      },
      {
        // 【P2-27】任务告警消息：管理员 + 知识库管理员（async:msg:list，见 db/27-async-message.sql）
        // 页面内"全部标为已读"另有 async:msg:read 要求
        path: 'async-message',
        name: 'AsyncMessage',
        component: () => import('@/views/AsyncMessageView.vue'),
        meta: { title: '任务告警消息', permission: 'async:msg:list' }
      }
    ]
  },
  {
    // 兜底：未匹配路由回首页
    path: '/:pathMatch(.*)*',
    redirect: '/'
  }
]

const router = createRouter({
  history: createWebHistory(import.meta.env.BASE_URL),
  routes
})

/**
 * 全局前置守卫：登录校验 + 权限校验
 *
 * 刷新页面后内存里的用户信息会丢，这里用 localStorage 的令牌重新拉一次；
 * 拉取失败（令牌过期）由 `api/request.ts` 的 401 处理与这里的兜底共同引导到登录页。
 */
router.beforeEach(async (to) => {
  const userStore = useUserStore()

  if (to.meta.public) {
    // 已登录用户再访问登录页，直接回首页
    return userStore.isLoggedIn ? { path: '/' } : true
  }

  if (!userStore.isLoggedIn) {
    return { path: '/login', query: { redirect: to.fullPath } }
  }

  if (!userStore.loaded) {
    try {
      await userStore.loadCurrentUser()
    } catch {
      // 令牌已失效：清空账号上下文（含对话 store 里的会话与消息）再回登录页，
      // 避免下一个登录的账号看到上一账号残留的数据
      userStore.resetAccountContext()
      return { path: '/login', query: { redirect: to.fullPath } }
    }
  }

  const required = to.meta.permission
  if (required && !userStore.hasPermission(required)) {
    ElMessage.error(`无权访问「${to.meta.title ?? to.path}」（缺少权限 ${required}）`)
    return false
  }
  return true
})

router.afterEach((to) => {
  const title = to.meta?.title ?? ''
  document.title = title
    ? `${title} - ${import.meta.env.VITE_APP_TITLE}`
    : import.meta.env.VITE_APP_TITLE
})

export default router
