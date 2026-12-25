<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { labelOf } from '@/utils/labels'
import { modelDisplayLabel } from '@/api/ai'
import { useAiAssistant, templatesForConsultationTrack, type Order } from '@/composables/useAiAssistant'
import { safeMessage } from '@/composables/clinicalAsync'
import { useEmrEditorStore } from '@/stores/emrEditor'

const emit = defineEmits<{ refreshed: [] }>()
const emr = useEmrEditorStore()
const assistant = useAiAssistant(async () => {
  emit('refreshed')
})
const recordType = ref('ADMISSION')
const templateCode = ref('')
const recordDate = ref(new Date().toISOString().slice(0, 10))
const instruction = ref('')
const utterance = ref('')
const rejectReason = ref('')
const orders = ref<Order[]>([])
const orderId = ref('')
const focus = ref('用药风险')

onMounted(async () => {
  try {
    await assistant.loadTemplates()
    const list = templatesForConsultationTrack(assistant.templates.value, 'INPATIENT')
    templateCode.value = list[0]?.code ?? ''
    recordType.value = list[0]?.recordType ?? 'ADMISSION'
  } catch (error) {
    safeMessage('error', error instanceof Error ? error.message : '病历模板加载失败')
  }
})

async function generate() {
  try {
    await assistant.generate({
      recordType: recordType.value,
      templateCode: templateCode.value,
      recordDate: recordDate.value,
      instruction: instruction.value,
      existingRecordId: emr.current?.recordId,
    })
  } catch (error) {
    safeMessage('error', error instanceof Error ? error.message : '生成任务创建失败')
  }
}

async function parseIntent() {
  try {
    await assistant.parse(utterance.value)
  } catch (error) {
    safeMessage('error', error instanceof Error ? error.message : '意图解析失败')
  }
}

async function confirmIntent() {
  try {
    await assistant.confirmSelected()
  } catch (error) {
    safeMessage('error', error instanceof Error ? error.message : '确认意图失败')
  }
}

async function rejectIntent() {
  try {
    await assistant.reject(rejectReason.value)
  } catch (error) {
    safeMessage('error', error instanceof Error ? error.message : '拒绝意图失败')
  }
}

async function openReview() {
  assistant.assistant.tab = 'review'
  try {
    orders.value = await assistant.loadOrders()
  } catch (error) {
    orders.value = []
    safeMessage('error', error instanceof Error ? error.message : '医嘱加载失败')
  }
}

async function review() {
  try {
    await assistant.reviewOrder(orderId.value, focus.value)
  } catch (error) {
    safeMessage('error', error instanceof Error ? error.message : '医嘱预审失败')
  }
}

function selectActions(ids: Array<string | number | boolean>) {
  assistant.assistant.selectedActionIds = ids.map(String)
}

async function cancel() {
  try {
    await assistant.cancel()
  } catch (error) {
    safeMessage('error', error instanceof Error ? error.message : '取消生成失败')
  }
}
</script>

<template>
  <el-drawer v-model="assistant.assistant.open" title="AI 助手" size="420px">
    <el-tabs v-model="assistant.assistant.tab">
      <el-tab-pane label="病历生成" name="generate">
        <el-form label-width="88px">
          <el-form-item label="文书类型"><el-input v-model="recordType" /></el-form-item>
          <el-form-item label="模板编码"><el-input v-model="templateCode" /></el-form-item>
          <el-form-item label="日期"><el-input v-model="recordDate" /></el-form-item>
          <el-form-item label="说明"><el-input v-model="instruction" type="textarea" /></el-form-item>
        </el-form>
        <el-button type="primary" @click="generate">开始生成</el-button>
        <el-button v-if="assistant.assistant.generation" @click="cancel">取消</el-button>
        <p v-if="assistant.assistant.generation">{{ labelOf(assistant.assistant.generation.status) }} {{ assistant.assistant.generation.progressPercent ?? 0 }}% · 模型 {{ modelDisplayLabel(assistant.assistant.generation.modelName) }}</p>
      </el-tab-pane>
      <el-tab-pane label="意图确认" name="intent">
        <el-input v-model="utterance" type="textarea" placeholder="描述医嘱意图" />
        <el-button @click="parseIntent">解析意图</el-button>
        <el-checkbox-group :model-value="assistant.assistant.selectedActionIds" @change="selectActions">
          <el-checkbox v-for="action in assistant.assistant.intent?.actions ?? []" :key="action.actionId" :value="action.actionId">
            {{ action.label }}（{{ action.confidence }}）
          </el-checkbox>
        </el-checkbox-group>
        <div>
          <el-button type="primary" @click="confirmIntent">确认执行</el-button>
          <el-input v-model="rejectReason" placeholder="拒绝原因" />
          <el-button @click="rejectIntent">拒绝</el-button>
        </div>
      </el-tab-pane>
      <el-tab-pane label="医嘱预审" name="review">
        <el-button @click="openReview">读取当前住院医嘱</el-button>
        <el-select v-model="orderId" placeholder="选择医嘱">
          <el-option v-for="item in orders" :key="item.orderId" :label="item.orderNo || item.orderId" :value="item.orderId" />
        </el-select>
        <el-input v-model="focus" placeholder="关注点" />
        <el-button type="primary" :disabled="!orderId" @click="review">预审</el-button>
        <el-alert v-if="assistant.assistant.recommendation" type="info" show-icon :title="assistant.assistant.recommendation.explanation || '暂无解释'">
          <p>状态 {{ labelOf(assistant.assistant.recommendation.status) }}，置信度 {{ assistant.assistant.recommendation.confidence ?? '未知' }}，模型 {{ modelDisplayLabel(assistant.assistant.recommendation.modelName) }}</p>
        </el-alert>
      </el-tab-pane>
    </el-tabs>
    <el-alert v-if="assistant.assistant.errorMessage" type="error" :title="assistant.assistant.errorMessage" />
  </el-drawer>
</template>
