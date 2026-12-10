<template>
  <div>
    <PageHeader title="知识库管理" description="知识库的创建、删除与成员权限管理">
      <template #actions>
        <el-button :loading="loading" @click="load">
          <el-icon><Refresh /></el-icon>
          <span>刷新</span>
        </el-button>
        <el-button v-if="can('kb:create')" type="primary" @click="openCreate">
          <el-icon><Plus /></el-icon>
          <span>新建知识库</span>
        </el-button>
      </template>
    </PageHeader>

    <el-alert
      v-if="mockEnabled"
      class="card-gap"
      type="warning"
      :closable="false"
      show-icon
      title="当前为 Mock 模式：本页数据来自前端 mock"
      description="后端知识库接口已交付（阶段10）。这里保留 mock 只是为了让「后端未启动时也能预览 UI」；关闭方式：.env.development 的 VITE_MOCK_ENABLED=false（默认即为 false）。"
    />

    <!-- 【P2-22/P2-23】快照管理卡片：仅管理员可见（权限码 doc:snapshot:clean） -->
    <SnapshotCleanCard v-if="can('doc:snapshot:clean')" :knowledge-bases="list" />

    <el-card shadow="never">
      <!-- 【P2-28】由异步任务详情跳转而来时定位并高亮目标知识库 -->
      <el-alert
        v-if="locatedKbId"
        class="locate-alert"
        type="info"
        :closable="true"
        show-icon
        :title="`已按异步任务的绑定资源定位知识库：${locatedKbId}`"
        @close="clearLocate"
      />

      <el-table
        v-loading="loading"
        :data="list"
        empty-text="暂无知识库"
        :row-class-name="rowClassName"
      >
        <el-table-column label="名称" min-width="240">
          <template #default="{ row }">
            <div class="kb-name">{{ row.name }}</div>
            <div v-if="row.description" class="kb-desc text-muted">{{ row.description }}</div>
          </template>
        </el-table-column>
        <el-table-column label="可见性" width="110">
          <template #default="{ row }">
            <StatusTag
              :text="row.visibility === KB_VISIBILITY.PUBLIC ? '公开' : '私有'"
              :type="row.visibility === KB_VISIBILITY.PUBLIC ? 'success' : 'info'"
            />
          </template>
        </el-table-column>
        <el-table-column prop="docCount" label="文档数" width="90" />
        <el-table-column prop="chunkCount" label="切片数" width="90" />
        <el-table-column label="更新时间" width="170">
          <template #default="{ row }">{{ formatDateTime(row.updateTime ?? row.createTime) }}</template>
        </el-table-column>
        <el-table-column label="操作" width="230" fixed="right">
          <template #default="{ row }">
            <el-button
              v-if="can('kb:member:manage')"
              link
              type="primary"
              size="small"
              @click="openMembers(row)"
            >
              成员权限
            </el-button>
            <el-button v-if="can('kb:update')" link type="primary" size="small" @click="openEdit(row)">
              编辑
            </el-button>
            <el-button v-if="can('kb:delete')" link type="danger" size="small" @click="handleDelete(row)">
              删除
            </el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <KbFormDialog v-model="formVisible" :kb="editing" @saved="load" />
    <KbMemberDialog v-model="memberVisible" :kb-id="memberKbId" :kb-name="memberKbName" />
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { deleteKnowledgeBase, listKnowledgeBases } from '@/api/knowledgebase'
import { isMockEnabled } from '@/api/request'
import { useUserStore } from '@/stores/user'
import { KB_VISIBILITY, type KnowledgeBase } from '@/types/knowledgebase'
import type { SnowflakeId } from '@/types/api'
import { formatDateTime } from '@/utils/format'
import PageHeader from '@/components/base/PageHeader.vue'
import StatusTag from '@/components/base/StatusTag.vue'
import KbFormDialog from '@/components/business/kb/KbFormDialog.vue'
import KbMemberDialog from '@/components/business/kb/KbMemberDialog.vue'
import SnapshotCleanCard from '@/components/business/knowledgebase/SnapshotCleanCard.vue'

/**
 * 知识库列表页
 *
 * 创建 / 编辑 / 删除 / 成员权限管理四类操作都按权限码控制显隐：
 * 没有权限的按钮直接不渲染，避免"点了才报无权"的挫败感。
 */
const userStore = useUserStore()
const route = useRoute()
const router = useRouter()

/**
 * 【P2-28】从"异步任务详情"跳转过来时带的定位知识库ID
 *
 * 该参数只用于前端定位与高亮（不改动列表查询语义），关闭提示即清除参数。
 */
const locatedKbId = computed(() => {
  const value = route.query.kbId
  return typeof value === 'string' && value ? value : ''
})

/**
 * 命中定位参数的行加高亮样式
 *
 * @param param 表格行参数（含 row）
 * @returns 追加的 class
 */
function rowClassName(param: { row: KnowledgeBase }): string {
  return locatedKbId.value && String(param.row.id) === locatedKbId.value ? 'row-located' : ''
}

/** 清除定位参数（同时清掉地址栏 query，避免刷新后仍在定位态） */
function clearLocate(): void {
  const query = { ...route.query }
  delete query.kbId
  void router.replace({ path: route.path, query })
}
const mockEnabled = isMockEnabled

const loading = ref(false)
const list = ref<KnowledgeBase[]>([])

const formVisible = ref(false)
const editing = ref<KnowledgeBase | null>(null)

const memberVisible = ref(false)
const memberKbId = ref<SnowflakeId | null>(null)
const memberKbName = ref('')

/**
 * 权限判断
 *
 * @param code 权限码
 * @returns 是否拥有
 */
function can(code: string): boolean {
  return userStore.hasPermission(code)
}

/** 加载知识库列表 */
async function load(): Promise<void> {
  loading.value = true
  try {
    list.value = await listKnowledgeBases()
  } finally {
    loading.value = false
  }
}

/** 打开新建对话框 */
function openCreate(): void {
  editing.value = null
  formVisible.value = true
}

/**
 * 打开编辑对话框
 *
 * @param kb 目标知识库
 */
function openEdit(kb: KnowledgeBase): void {
  editing.value = kb
  formVisible.value = true
}

/**
 * 打开成员权限对话框
 *
 * @param kb 目标知识库
 */
function openMembers(kb: KnowledgeBase): void {
  memberKbId.value = kb.id
  memberKbName.value = kb.name
  memberVisible.value = true
}

/**
 * 删除知识库（二次确认）
 *
 * @param kb 目标知识库
 */
async function handleDelete(kb: KnowledgeBase): Promise<void> {
  try {
    await ElMessageBox.confirm(
      `确认删除知识库「${kb.name}」？其下文档与切片会一并清理，且不可恢复。`,
      '危险操作',
      { type: 'warning', confirmButtonText: '确认删除' }
    )
  } catch {
    return
  }
  await deleteKnowledgeBase(kb.id)
  ElMessage.success('知识库已删除')
  await load()
}

onMounted(load)
</script>

<style scoped>
.kb-name {
  font-weight: 600;
}

.kb-desc {
  margin-top: 2px;
  font-size: 12px;
}
</style>
