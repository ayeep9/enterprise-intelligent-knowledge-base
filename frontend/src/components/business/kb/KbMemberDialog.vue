<template>
  <el-dialog
    :model-value="modelValue"
    :title="title"
    width="680px"
    @update:model-value="emit('update:modelValue', $event)"
  >
    <el-alert
      class="card-gap"
      type="info"
      :closable="false"
      show-icon
      title="主体可以是用户或角色"
      description="给角色授权后，该角色下所有用户自动获得对应权限；权限级别 READ < WRITE < ADMIN。"
    />

    <el-form :inline="true" :model="addForm" class="member-add">
      <el-form-item label="主体类型">
        <el-select v-model="addForm.subjectType" style="width: 110px">
          <el-option label="用户" value="USER" />
          <el-option label="角色" value="ROLE" />
        </el-select>
      </el-form-item>
      <el-form-item :label="addForm.subjectType === 'USER' ? '用户ID' : '角色ID'">
        <el-input-number v-model="addForm.subjectId" :min="1" :controls="false" style="width: 120px" />
      </el-form-item>
      <el-form-item label="权限">
        <el-select v-model="addForm.perm" style="width: 110px">
          <el-option
            v-for="option in KB_PERM_OPTIONS"
            :key="option.value"
            :label="option.label"
            :value="option.value"
          />
        </el-select>
      </el-form-item>
      <el-form-item>
        <el-button type="primary" :loading="adding" @click="handleAdd">添加成员</el-button>
      </el-form-item>
    </el-form>

    <el-table v-loading="loading" :data="members" size="small" empty-text="暂无成员">
      <el-table-column label="主体类型" width="100">
        <template #default="{ row }">
          <el-tag size="small" :type="row.subjectType === 'USER' ? 'primary' : 'warning'">
            {{ row.subjectType === 'USER' ? '用户' : '角色' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="subjectId" label="主体ID" width="100" />
      <el-table-column label="权限级别" width="140">
        <template #default="{ row }">
          <el-select
            :model-value="row.perm"
            size="small"
            @change="(value: string) => handlePermChange(row, value)"
          >
            <el-option
              v-for="option in KB_PERM_OPTIONS"
              :key="option.value"
              :label="option.label"
              :value="option.value"
            />
          </el-select>
        </template>
      </el-table-column>
      <el-table-column label="授权时间" min-width="160">
        <template #default="{ row }">{{ formatDateTime(row.createTime) }}</template>
      </el-table-column>
      <el-table-column label="操作" width="90" fixed="right">
        <template #default="{ row }">
          <el-button type="danger" link size="small" @click="handleRemove(row)">移除</el-button>
        </template>
      </el-table-column>
    </el-table>

    <template #footer>
      <el-button @click="emit('update:modelValue', false)">关闭</el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { addKbMember, listKbMembers, removeKbMember, updateKbMember } from '@/api/knowledgebase'
import type { SnowflakeId } from '@/types/api'
import { KB_PERM_OPTIONS, kbPermLabel, type KbMember, type KbMemberFormData, type KbPerm } from '@/types/knowledgebase'
import { formatDateTime } from '@/utils/format'

/**
 * 知识库成员权限管理对话框（业务组件）
 *
 * 主体ID 目前用数字输入：后端知识库成员接口尚未交付（见 api/knowledgebase.ts 的契约说明），
 * 成员选择器需要依赖用户/角色列表接口（/api/system/users、/api/system/roles）。
 * 待知识库接口落地后，这里换成远程搜索选择器即可，其余逻辑不变。
 */
const props = defineProps<{
  modelValue: boolean
  /** 目标知识库 */
  kbId: SnowflakeId | null
  kbName?: string
}>()

const emit = defineEmits<{
  'update:modelValue': [value: boolean]
}>()

const loading = ref(false)
const adding = ref(false)
const members = ref<KbMember[]>([])

const addForm = reactive<KbMemberFormData>({
  subjectType: 'USER',
  subjectId: null,
  perm: 'READ'
})

const title = computed(() => (props.kbName ? `成员权限 · ${props.kbName}` : '成员权限管理'))

/** 打开时加载成员列表 */
watch(
  () => props.modelValue,
  async (visible) => {
    if (!visible || !props.kbId) {
      return
    }
    await loadMembers()
  }
)

/** 加载成员列表 */
async function loadMembers(): Promise<void> {
  if (!props.kbId) {
    return
  }
  loading.value = true
  try {
    members.value = await listKbMembers(props.kbId)
  } finally {
    loading.value = false
  }
}

/** 新增成员 */
async function handleAdd(): Promise<void> {
  if (!props.kbId) {
    return
  }
  if (!addForm.subjectId) {
    ElMessage.warning(`请填写${addForm.subjectType === 'USER' ? '用户' : '角色'}ID`)
    return
  }
  adding.value = true
  try {
    await addKbMember(props.kbId, { ...addForm, subjectId: addForm.subjectId })
    ElMessage.success('成员已添加')
    addForm.subjectId = null
    await loadMembers()
  } finally {
    adding.value = false
  }
}

/**
 * 调整权限级别
 *
 * @param row   成员行
 * @param value 新的权限级别
 */
async function handlePermChange(row: KbMember, value: string): Promise<void> {
  if (!props.kbId) {
    return
  }
  await updateKbMember(props.kbId, row.id, value)
  ElMessage.success(`权限已调整为「${kbPermLabel(value as KbPerm)}」`)
  await loadMembers()
}

/**
 * 移除成员
 *
 * @param row 成员行
 */
async function handleRemove(row: KbMember): Promise<void> {
  if (!props.kbId) {
    return
  }
  try {
    await ElMessageBox.confirm(
      `确认移除 ${row.subjectType === 'USER' ? '用户' : '角色'} ${row.subjectId} 的成员权限？`,
      '提示',
      { type: 'warning' }
    )
  } catch {
    return
  }
  await removeKbMember(props.kbId, row.id)
  ElMessage.success('成员已移除')
  await loadMembers()
}
</script>

<style scoped>
.member-add {
  margin-bottom: 4px;
}
</style>
