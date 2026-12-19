import { defineStore } from 'pinia'
import { ref } from 'vue'

export type AiJobStatus = 'IDLE' | 'QUEUED' | 'RUNNING' | 'SUCCEEDED' | 'FAILED' | 'CANCELLED'

export const useAiAssistantStore = defineStore('aiAssistant', () => {
  const jobStatus = ref<AiJobStatus>('IDLE')
  const jobMessage = ref('')
  const confirmToken = ref('')

  function startJob(msg = '正在汇聚患者上下文并执行结构化抽取…') {
    jobStatus.value = 'QUEUED'
    jobMessage.value = '任务已入队，等待 AI 引擎响应'
    setTimeout(() => {
      if (jobStatus.value === 'QUEUED') {
        jobStatus.value = 'RUNNING'
        jobMessage.value = msg
      }
    }, 320)
  }

  function finishJob(ok = true, msg = 'AI 草稿生成完成，请核对证据并由医生确认') {
    jobStatus.value = ok ? 'SUCCEEDED' : 'FAILED'
    jobMessage.value = msg
  }

  function cancelJob() {
    jobStatus.value = 'CANCELLED'
    jobMessage.value = '已取消本次生成，已切换为手工编辑模式'
  }

  function issueConfirmToken() {
    confirmToken.value = `CTK-${new Date().toISOString().slice(0, 10).replace(/-/g, '')}-${Math.random().toString(36).slice(2, 6).toUpperCase()}`
    return confirmToken.value
  }

  return { jobStatus, jobMessage, confirmToken, startJob, finishJob, cancelJob, issueConfirmToken }
})
