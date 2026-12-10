<template>
  <el-dialog
    :model-value="modelValue"
    :title="isEdit ? '编辑知识库' : '新建知识库'"
    width="480px"
    @update:model-value="emit('update:modelValue', $event)"
  >
    <el-form ref="formRef" :model="form" :rules="rules" label-width="72px">
      <el-form-item label="名称" prop="name">
        <el-input v-model="form.name" maxlength="50" show-word-limit placeholder="如：企业制度库" />
      </el-form-item>
      <el-form-item label="描述" prop="description">
        <el-input
          v-model="form.description"
          type="textarea"
          :rows="3"
          maxlength="200"
          show-word-limit
          placeholder="用于说明该知识库收录的资料范围"
        />
      </el-form-item>
      <el-form-item label="可见性" prop="visibility">
        <el-radio-group v-model="form.visibility">
          <el-radio :value="KB_VISIBILITY.PRIVATE">私有（仅成员可见）</el-radio>
          <el-radio :value="KB_VISIBILITY.PUBLIC">公开（全员可读）</el-radio>
        </el-radio-group>
      </el-form-item>

      <!-- 【P2-23】知识库级快照策略：默认折叠，留空即继承全局配置 -->
      <el-collapse v-model="activePanels" class="policy-collapse">
        <el-collapse-item name="snapshot">
          <template #title>
            <span class="policy-title">文档快照策略</span>
            <el-tag v-if="form.snapshotEnabled === 0" class="policy-tag" type="info" size="small" effect="plain">
              已关闭
            </el-tag>
            <el-tag v-else-if="hasCustomPolicy" class="policy-tag" type="warning" size="small" effect="plain">
              独立策略
            </el-tag>
            <el-tag v-else class="policy-tag" type="info" size="small" effect="plain">继承全局</el-tag>
          </template>

          <el-form-item label="启用快照" prop="snapshotEnabled">
            <el-switch
              v-model="form.snapshotEnabled"
              :active-value="1"
              :inactive-value="0"
              active-text="开启"
              inactive-text="关闭"
            />
          </el-form-item>
          <el-form-item label="最大版本数">
            <el-input-number
              v-model="form.snapshotMaxCount"
              :min="1"
              :max="1000"
              :disabled="form.snapshotEnabled === 0"
              placeholder="留空继承全局"
              controls-position="right"
              class="policy-input"
            />
            <div class="policy-tip text-muted">单文档最多保留多少个历史版本；超出自动删最早（最新一条始终保留）。留空继承全局配置。</div>
          </el-form-item>
          <el-form-item label="保留天数">
            <el-input-number
              v-model="form.snapshotRetainDays"
              :min="1"
              :max="3650"
              :disabled="form.snapshotEnabled === 0"
              placeholder="留空继承全局"
              controls-position="right"
              class="policy-input"
            />
            <div class="policy-tip text-muted">超过该天数的旧版本会被清理；留空继承全局配置。</div>
          </el-form-item>
          <el-alert
            v-if="form.snapshotEnabled === 0"
            type="warning"
            :closable="false"
            show-icon
            title="关闭快照后，该知识库文档更新不再保存历史版本。"
          />
        </el-collapse-item>
      </el-collapse>
    </el-form>

    <template #footer>
      <el-button @click="emit('update:modelValue', false)">取消</el-button>
      <el-button type="primary" :loading="saving" @click="handleSave">保存</el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage, type FormInstance, type FormRules } from 'element-plus'
import { createKnowledgeBase, updateKnowledgeBase } from '@/api/knowledgebase'
import { KB_VISIBILITY, type KbFormData, type KnowledgeBase } from '@/types/knowledgebase'

/**
 * 知识库创建 / 编辑对话框（业务组件）
 *
 * 只负责表单与提交；列表刷新由父组件监听 saved 事件后自行处理。
 */
const props = defineProps<{
  modelValue: boolean
  /** 传入则为编辑，null 为新建 */
  kb: KnowledgeBase | null
}>()

const emit = defineEmits<{
  'update:modelValue': [value: boolean]
  saved: []
}>()

const formRef = ref<FormInstance>()
const saving = ref(false)

/** 【P2-23】折叠面板默认展开状态（编辑已有独立策略时自动展开，便于用户看到） */
const activePanels = ref<string[]>([])

const isEdit = computed(() => Boolean(props.kb))

/** 【P2-23】是否配置了独立的快照策略（数量或天数任一项非空） */
const hasCustomPolicy = computed(
  () => form.snapshotMaxCount != null || form.snapshotRetainDays != null
)

const form = reactive<KbFormData>({
  name: '',
  description: '',
  visibility: KB_VISIBILITY.PRIVATE,
  snapshotEnabled: 1,
  snapshotMaxCount: null,
  snapshotRetainDays: null
})

const rules: FormRules = {
  name: [
    { required: true, message: '请输入知识库名称', trigger: 'blur' },
    { max: 50, message: '名称不能超过 50 个字符', trigger: 'blur' }
  ]
}

/** 打开对话框时按传入的知识库回填表单 */
watch(
  () => props.modelValue,
  (visible) => {
    if (!visible) {
      return
    }
    form.name = props.kb?.name ?? ''
    form.description = props.kb?.description ?? ''
    form.visibility = props.kb?.visibility ?? KB_VISIBILITY.PRIVATE
    // 【P2-23】快照策略回填：开关缺省视为开启，数量/天数为空即"继承全局"
    form.snapshotEnabled = props.kb?.snapshotEnabled ?? 1
    form.snapshotMaxCount = props.kb?.snapshotMaxCount ?? null
    form.snapshotRetainDays = props.kb?.snapshotRetainDays ?? null
    // 已关闭快照或已有独立配置时自动展开面板，避免"配置藏起来了没人知道"
    activePanels.value = props.kb && (props.kb.snapshotEnabled === 0 || hasCustomPolicy.value) ? ['snapshot'] : []
    formRef.value?.clearValidate()
  }
)

/** 保存（新建或更新） */
async function handleSave(): Promise<void> {
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) {
    return
  }
  saving.value = true
  try {
    const payload: KbFormData = {
      name: form.name,
      description: form.description,
      visibility: form.visibility,
      // 【P2-23】始终显式提交三个字段：null 表示"留空继承全局"，
      // 后端据此区分"清空自定义值"与"本次请求未携带策略"
      snapshotEnabled: form.snapshotEnabled ?? 1,
      snapshotMaxCount: form.snapshotMaxCount ?? null,
      snapshotRetainDays: form.snapshotRetainDays ?? null
    }
    if (props.kb) {
      await updateKnowledgeBase(props.kb.id, payload)
      ElMessage.success('知识库已更新')
    } else {
      await createKnowledgeBase(payload)
      ElMessage.success('知识库已创建')
    }
    emit('saved')
    emit('update:modelValue', false)
  } finally {
    saving.value = false
  }
}
</script>

<style scoped>
.policy-collapse {
  margin: 4px 0 0 4px;
  border-top: none;
}

.policy-title {
  font-weight: 600;
}

.policy-tag {
  margin-left: 8px;
}

.policy-input {
  width: 200px;
}

.policy-tip {
  margin-top: 2px;
  font-size: 12px;
  line-height: 1.6;
}
</style>
