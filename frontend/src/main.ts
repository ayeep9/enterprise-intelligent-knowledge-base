import { createApp } from 'vue'
import { createPinia } from 'pinia'
import ElementPlus from 'element-plus'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import * as ElementPlusIconsVue from '@element-plus/icons-vue'
import 'element-plus/dist/index.css'

import App from './App.vue'
import router from './router'
import { isMockEnabled } from './api/request'
import { setupMock } from './mock'
import './styles/index.css'

/**
 * 应用入口
 *
 * 注册顺序：Pinia（状态） -> Router（路由） -> Element Plus（UI 组件库，中文语言包）。
 * mock 必须在挂载前安装：它替换的是 axios 实例的 adapter，
 * 装晚了首个请求（路由守卫里的 /auth/me）就会真的发往后端。
 *
 * `VITE_MOCK_ENABLED` 在构建期被替换为字面量，因此生产构建里 mock 会被整体摇掉。
 */
const app = createApp(App)

if (isMockEnabled) {
  setupMock()
}

// 全局注册 Element Plus 图标，模板中可直接使用 <el-icon><HomeFilled /></el-icon>
for (const [name, component] of Object.entries(ElementPlusIconsVue)) {
  app.component(name, component)
}

app.use(createPinia())
app.use(router)
app.use(ElementPlus, { locale: zhCn })
app.mount('#app')
