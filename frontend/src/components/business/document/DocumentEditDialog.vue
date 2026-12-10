<template>
  <el-dialog
    :model-value="modelValue"
    title="编辑文档"
    width="720px"
    :close-on-click-modal="false"
    @update:model-value="emit('update:modelValue', $event)"
    @open="handleOpen"
  >
    <el-form :model="form" label-width="96px">
      <el-form-item label="文档标题">
        <el-input v-model="form.fileName" maxlength="255" show-word-limit placeholder="含扩展名的文档标题" />
      </el-form-item>
      <el-form-item label="文档内容">
        <el-input
          v-model="form.content"
          type="textarea"
          :rows="10"
          maxlength="200000"
          placeholder="留空表示只改标题、不动正文；填写后将用这里的文本替换文档全文"
        />
        <div class="tip text-muted">
          正文会替换该文档的全部切片并重置向量化状态。<b>向量库不会同步重建</b>，
          检索结果可能仍是旧内容，需要重新解析 / 向量化才能对齐。
        </div>
      </el-form-item>
      <el-form-item label="版本备注">
        <el-input v-model="form.remark" maxlength="255" placeholder="可空；默认按变更内容自动生成（如「更新标题」）" />
      </el-form-item>
      <el-alert
        type="info"
        :closable="false"
        show-icon
        title="更新成功后会立即生成一条历史版本快照，可在「历史版本」中查看与回滚。"
      />
    </el-form>
    <template #footer>
      <el-button @click="emit('update:modelValue', false)">取消</el-button>
      <el-button type="primary" :loading="submitting" @click="handleSubmit">保存</el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
/**
 * 【P2-21】文档编辑弹窗（标题 / 内容更新）。
 *
 * <p>只负责收集输入并上抛，接口调用与结果提示由页面负责（与 DocumentUploadDialog 同一分工）。
 * {@code submitting} 由页面通过 {@code v-model:submitting} 传入，避免弹窗自己管请求状态。</p>
 *
 * <p>正文输入框刻意<b>不预填当前正文</b>：正文按切片存储、可能上百片，
 * 预填既慢又容易让人误以为"没改动就不会丢"；这里用"留空 = 正文不受影响"的语义更安全。</p>
 */
import { reactive, watch } from 'vue'
import { ElMessage } from 'element-plus'
import type { DocumentItem } from '@/types/document'
import type { DocumentUpdatePayload } from '@/types/docSnapshot'

const props = defineProps<{
  /** 是否显示 */
  modelValue: boolean
  /** 待编辑文档 */
  document: DocumentItem | null
  /** 是否提交中（由页面控制） */
  submitting: boolean
}>()

const emit = defineEmits<{
  'update:modelValue': [value: boolean]
  /** 提交更新（标题或内容至少一项） */
  submit: [payload: DocumentUpdatePayload]
}>()

const form = reactive<{ fileName: string; content: string; remark: string }>({
  fileName: '',
  content: '',
  remark: ''
})

/** 打开时重置表单并把当前标题带进来（正文留空） */
function handleOpen(): void {
  form.fileName = props.document?.fileName ?? ''
  form.content = ''
  form.remark = ''
}

watch(
  () => props.modelValue,
  (visible) => {
    if (visible) {
      handleOpen()
    }
  }
)

/**
 * 提交：标题与正文至少填一项，否则就地提示（与后端 10001 校验一致）
 */
function handleSubmit(): void {
  const fileName = form.fileName.trim()
  const content = form.content
  const titleChanged = Boolean(fileName) && fileName !== (props.document?.fileName ?? '')
  if (!titleChanged && content === '') {
    ElMessage.warning('请至少修改文档标题或填写文档内容')
    return
  }
  emit('submit', {
    // 标题没变就不提交该字段，避免把"只改内容"误判成"标题也改了"
    fileName: titleChanged ? fileName : null,
    content: content === '' ? null : content,
    remark: form.remark.trim() || null
  })
}
</script>

<style scoped>
.tip {
  margin-top: 6px;
  line-height: 1.6;
}
</style>
