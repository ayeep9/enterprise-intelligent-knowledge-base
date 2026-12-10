<template>
  <el-card class="login-card" shadow="never">
    <div class="login-brand">
      <el-icon :size="22"><Collection /></el-icon>
      <span class="login-brand__text">{{ appTitle }}</span>
    </div>
    <div class="login-subtitle text-muted">企业知识库 · RAG 检索 + 轻量 Agent</div>

    <el-form
      ref="formRef"
      :model="form"
      :rules="rules"
      label-position="top"
      @submit.prevent="handleSubmit"
    >
      <el-form-item label="账号" prop="username">
        <el-input
          v-model="form.username"
          size="large"
          placeholder="请输入账号"
          clearable
          :prefix-icon="User"
        />
      </el-form-item>
      <el-form-item label="密码" prop="password">
        <el-input
          v-model="form.password"
          type="password"
          size="large"
          placeholder="请输入密码"
          show-password
          :prefix-icon="Lock"
          @keyup.enter="handleSubmit"
        />
      </el-form-item>

      <el-button
        class="login-button"
        type="primary"
        size="large"
        :loading="loading"
        @click="handleSubmit"
      >
        登录
      </el-button>
    </el-form>

    <div class="login-tip text-muted">
      内置账号：admin / 123456（管理员）　viewer / 123456（只读）
    </div>
    <div v-if="mockEnabled" class="login-tip text-muted">
      当前为 Mock 模式：任何账号密码均可登录，不会请求后端
    </div>
  </el-card>
</template>

<script setup lang="ts">
import { reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, type FormInstance, type FormRules } from 'element-plus'
import { Lock, User } from '@element-plus/icons-vue'
import { useUserStore } from '@/stores/user'
import { isMockEnabled } from '@/api/request'

/**
 * 登录页
 *
 * 账号密码登录 → 后端返回 JWT 与用户信息（含权限码）→ 存入 Pinia 与 localStorage。
 * 令牌落地后由路由守卫接管：未登录访问任何业务页都会回到本页并带上 redirect。
 * 登录失败（20003 用户名或密码错误等）由 `api/request.ts` 统一弹窗提示，本页不重复提示。
 */
const route = useRoute()
const router = useRouter()
const userStore = useUserStore()

const appTitle = import.meta.env.VITE_APP_TITLE
const mockEnabled = isMockEnabled

const formRef = ref<FormInstance>()
const loading = ref(false)

const form = reactive({
  username: '',
  password: ''
})

const rules: FormRules = {
  username: [{ required: true, message: '请输入账号', trigger: 'blur' }],
  password: [
    { required: true, message: '请输入密码', trigger: 'blur' },
    { min: 6, message: '密码至少 6 位', trigger: 'blur' }
  ]
}

/** 提交登录 */
async function handleSubmit(): Promise<void> {
  if (loading.value) {
    return
  }
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) {
    return
  }
  loading.value = true
  try {
    await userStore.login({ username: form.username, password: form.password })
    ElMessage.success('登录成功')
    // 登录后回到被拦截的页面；没有 redirect 时进首页
    const redirect = typeof route.query.redirect === 'string' ? route.query.redirect : '/'
    await router.replace(redirect)
  } finally {
    loading.value = false
  }
}
</script>

<style scoped>
.login-card {
  width: 360px;
  padding: 8px;
}

.login-brand {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 8px;
  font-size: 18px;
  font-weight: 600;
}

.login-brand__text {
  letter-spacing: 1px;
}

.login-subtitle {
  margin: 6px 0 20px;
  text-align: center;
  font-size: 12px;
}

.login-button {
  width: 100%;
}

.login-tip {
  margin-top: 12px;
  font-size: 12px;
  text-align: center;
}
</style>
