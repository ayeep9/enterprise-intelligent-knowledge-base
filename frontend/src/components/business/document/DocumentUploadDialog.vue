<template>
  <el-dialog
    :model-value="modelValue"
    title="上传文档"
    width="520px"
    @update:model-value="emit('update:modelValue', $event)"
  >
    <!-- [改动1] el-form 绑定 model 与 rules：文件校验改为声明式（原来只有星号、没有真正的校验规则） -->
    <el-form ref="formRef" :model="form" :rules="rules" label-width="90px">
      <el-form-item label="目标知识库" prop="kbId" required>
        <el-select v-model="form.kbId" placeholder="请选择知识库" style="width: 100%">
          <el-option v-for="kb in kbList" :key="kb.id" :label="kb.name" :value="kb.id" />
        </el-select>
      </el-form-item>
      <el-form-item label="文件" prop="file" required>
        <!--
          [改动2] 关键修复：
          ① 用 :file-list="fileList" 把上传列表变成**受控**——原来列表由 el-upload 内部维护，
             关闭弹窗再打开时组件里的表单文件字段已被清空、而内部预览列表还在，
             于是出现「预览能看到文件名，点上传却提示未添加文件」；
          ② @change 里取 file.raw 原生文件对象写入 form.file（校验与提交都读它）。
        -->
        <div ref="uploadWrapperRef" class="upload-area">
          <el-upload
            ref="uploadRef"
            drag
            :auto-upload="false"
            :file-list="fileList"
            :limit="1"
            :on-change="handleChange"
            :on-remove="handleRemove"
            :on-exceed="handleExceed"
          >
            <el-icon class="el-icon--upload"><UploadFilled /></el-icon>
            <div class="el-upload__text">把文件拖到此处，或<em>点击选择</em></div>
            <template #tip>
              <div class="el-upload__tip text-muted">
                支持 txt / md / pdf / docx 等，单文件不超过 50MB；上传成功后自动触发解析
              </div>
            </template>
          </el-upload>
        </div>
      </el-form-item>
    </el-form>

    <el-progress v-if="uploading" :percentage="percent" :stroke-width="10" />

    <template #footer>
      <el-button :disabled="uploading" @click="emit('update:modelValue', false)">取消</el-button>
      <el-button type="primary" :loading="uploading" @click="handleUpload">上传</el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { reactive, ref, watch } from 'vue'
import {
  ElMessage,
  type FormInstance,
  type FormRules,
  type UploadFile,
  type UploadFiles,
  type UploadInstance,
  type UploadUserFile
} from 'element-plus'
import { listKnowledgeBases } from '@/api/knowledgebase'
import { parseDocument, uploadDocument } from '@/api/document'
import type { SnowflakeId } from '@/types/api'
import type { KnowledgeBase } from '@/types/knowledgebase'

/**
 * 文档上传对话框（业务组件）
 *
 * 流程：选择知识库与文件 → 上传（带进度）→ 自动触发解析 → 通知父组件刷新并开始轮询。
 * 单文件简单上传对应后端 `POST /api/documents/upload/simple`（分片上传留给大文件场景）。
 *
 * [改动3] 表单与上传列表同源：
 *   - `form.file` 保存 el-upload 给出的**原生 File 对象**（`file.raw`），校验与 FormData 都读它；
 *   - `fileList` 作为 el-upload 的受控列表，打开弹窗时与 `form.file` 一起重置，
 *     从根上避免"预览有文件、校验说没有"的状态不同步。
 */
const props = defineProps<{
  modelValue: boolean
  /** 页面当前选中的知识库，作为默认值 */
  defaultKbId?: SnowflakeId | null
}>()

const emit = defineEmits<{
  'update:modelValue': [value: boolean]
  uploaded: []
}>()

const kbList = ref<KnowledgeBase[]>([])
const uploading = ref(false)
const percent = ref(0)

/** [改动4] 表单实例（用于触发/清理校验） */
const formRef = ref<FormInstance>()

/** [改动5] 上传组件实例：用于 clearFiles（同时清空内部列表） */
const uploadRef = ref<UploadInstance>()

/** [改动5.1] 上传区域外层节点：用于重置原生 input 的值 */
const uploadWrapperRef = ref<HTMLDivElement>()

/** [改动6] 受控的上传列表（与 form.file 保持同步） */
const fileList = ref<UploadUserFile[]>([])

/** [改动6] 表单模型：kbId 与 file（原生 File）都走表单，校验规则读同一份数据 */
const form = reactive<{ kbId: SnowflakeId | null; file: File | null }>({
  kbId: null,
  file: null
})

/** [改动7] 校验规则：文件项校验"必须是真实文件对象"（仅靠 required 判断不了 File） */
const rules: FormRules = {
  kbId: [{ required: true, message: '请选择目标知识库', trigger: 'change' }],
  file: [
    { required: true, message: '请选择要上传的文件', trigger: 'change' },
    {
      validator: (_rule, value, callback) => {
        if (value instanceof File) {
          callback()
          return
        }
        callback(new Error('请选择要上传的文件'))
      },
      trigger: 'change'
    }
  ]
}

/** 打开时加载知识库列表、重置文件状态并套用页面当前选择 */
watch(
  () => props.modelValue,
  async (visible) => {
    if (!visible) {
      return
    }
    // [改动8] 预览列表与表单字段一起重置：重开弹窗不再残留上一次的文件
    uploadRef.value?.clearFiles()
    // clearFiles() 只清 el-upload 内部列表，不会动原生 input 的值；
    // 若不重置，"重开后重新选择同一个文件"会因 input 值未变而不触发 change 事件，
    // 表现为选了文件却没有任何反应（预览为空、上传无响应）。
    resetNativeFileInput()
    fileList.value = []
    form.file = null
    formRef.value?.clearValidate(['file'])
    percent.value = 0
    form.kbId = props.defaultKbId ?? null
    kbList.value = await listKnowledgeBases()
    if (!form.kbId && kbList.value.length > 0) {
      form.kbId = kbList.value[0].id
    }
    // kbId 是程序赋的值，清掉它可能残留的校验提示
    formRef.value?.clearValidate(['kbId'])
  }
)

/**
 * 重置 el-upload 内部的原生 file input
 *
 * el-upload 的 clearFiles() 只清它的内部列表，原生 input 的 value 仍在；
 * 重新选择同一个文件时浏览器不会触发 change，导致"选了文件却毫无反应"。
 */
function resetNativeFileInput(): void {
  const input = uploadWrapperRef.value?.querySelector('input[type=file]')
  if (input) {
    ;(input as HTMLInputElement).value = ''
  }
}

/**
 * 选择文件：取原生文件对象写入表单字段
 *
 * @param file  当前变更的文件
 * @param files 变更后的完整列表（受控列表以它为准）
 */
function handleChange(file: UploadFile, files: UploadFiles): void {
  // [改动9] 同步受控列表 + 绑定 file.raw，校验随之通过
  fileList.value = files
  form.file = (file.raw as File | undefined) ?? null
  formRef.value?.clearValidate(['file'])
}

/**
 * 移除文件：列表与表单字段一起清空
 *
 * @param _file 被移除的文件
 * @param files 移除后的完整列表
 */
function handleRemove(_file: UploadFile, files: UploadFiles): void {
  // [改动10] 列表与表单字段同步清空，避免"移除了但校验仍认为有文件"
  fileList.value = files
  form.file = null
  formRef.value?.clearValidate(['file'])
}

/**
 * 超出数量限制
 *
 * @param _files 新选择的文件
 * @param uploadFiles 已有文件
 */
function handleExceed(_files: File[], uploadFiles: UploadFiles): void {
  ElMessage.warning(`一次只能上传一个文件，请先移除「${uploadFiles[0]?.name ?? ''}」`)
}

/** 上传并自动触发解析 */
async function handleUpload(): Promise<void> {
  // [改动11] 走 el-form 声明式校验（校验不通过时不发请求）
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) {
    return
  }
  // 校验通过后 file/kbId 必定存在（rules 已保证），这里做一次收窄以便类型安全
  const kbId = form.kbId as SnowflakeId
  const file = form.file as File

  uploading.value = true
  percent.value = 0
  try {
    const document = await uploadDocument(kbId, file, (value) => {
      percent.value = value
    })
    ElMessage.success('上传成功，已自动触发解析')
    // 解析是异步的：触发后由父组件轮询解析状态展示进度
    await parseDocument(document.id)
    emit('uploaded')
    emit('update:modelValue', false)
  } finally {
    uploading.value = false
  }
}
</script>

<style scoped>
.upload-area {
  width: 100%;
}

/* [改动12] 拖拽区外层包了一层 div（用于重置原生 input），保持内部上传区仍占满整行 */
.upload-area :deep(.el-upload) {
  width: 100%;
}
</style>
