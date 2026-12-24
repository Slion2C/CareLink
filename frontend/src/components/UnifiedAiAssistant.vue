<script setup lang="ts">
import { computed, nextTick, onMounted, ref } from 'vue'
import { apiGet, apiPost } from '@/api/client'
import { fetchEmrPatients, type EmrPatientBox } from '@/api/emr'
import { useAuthStore } from '@/stores/auth'
import { useRouter } from 'vue-router'

interface Turn { role: string; text: string }
interface AssistantAction { type: string; navigateTo: string; label: string; payload: Record<string, string> }
interface ChatReply { reply: string; toolUsed?: string | null; history: Turn[]; sessionId: string; navigateTo?: string | null; action?: AssistantAction | null; encounterId?: string | null }
interface SessionInfo { sessionId: string; title: string; turnCount: number; encounterId?: string | null }

const auth = useAuthStore()
const router = useRouter()
const open = ref(sessionStorage.getItem('ai-assistant-open') === '1')
const input = ref('')
const loading = ref(false)
const turns = ref<Turn[]>([])
const bodyRef = ref<HTMLElement | null>(null)
const sessions = ref<SessionInfo[]>([])
const sessionId = ref('')
const pendingAction = ref<AssistantAction | null>(null)
const patients = ref<EmrPatientBox[]>([])
const selectedEncounterId = ref(sessionStorage.getItem('ai-assistant-patient') || '')
let chatSeq = 0
const selectedPatient = computed(
  () => patients.value.find((item) => item.encounterId === selectedEncounterId.value) || null,
)
const filteredSessions = computed(() => sessions.value.filter((item) => (
  selectedEncounterId.value
    ? item.encounterId === selectedEncounterId.value
    : !item.encounterId
)))
const patientHint = computed(() => {
  if (selectedPatient.value) {
    const name = selectedPatient.value.patientName || selectedPatient.value.patientId
    return `已选择患者 ${name}（${selectedPatient.value.inpatientNo}），可直接提问该患者的患者信息、病历摘要、有效医嘱或检验检查结果。`
  }
  return '可先在上方选择患者，再查询患者信息、病历摘要、有效医嘱、检验检查结果；也可直接问：青霉素过敏能用头孢吗？ / 新任务派给谁？'
})

onMounted(async () => {
  await loadPatients()
  const savedSession = sessionStorage.getItem('ai-assistant-session') || ''
  if (open.value) {
    await loadSessions()
    if (savedSession) await switchSession(savedSession)
  }
})

async function loadPatients() {
  const selectionAtStart = selectedEncounterId.value
  try {
    const rows = await fetchEmrPatients()
    patients.value = Array.isArray(rows) ? rows : []
  } catch {
    patients.value = []
  }
  const saved = sessionStorage.getItem('ai-assistant-patient') || selectedEncounterId.value
  if (saved && patients.value.some((item) => item.encounterId === saved)) {
    selectedEncounterId.value = saved
  } else if (selectedEncounterId.value === selectionAtStart && selectedEncounterId.value) {
    selectedEncounterId.value = ''
    sessionStorage.removeItem('ai-assistant-patient')
  }
}

function patientOptionLabel(item: EmrPatientBox): string {
  const name = item.patientName || item.patientId
  const diagnosis = item.admissionDiagnosisName || '诊断待补充'
  return `${name}/${item.patientId} · ${item.inpatientNo} · ${diagnosis}`
}

function onPatientChange(value: string | null | undefined) {
  const nextId = value ? String(value) : ''
  if (nextId === selectedEncounterId.value) return
  selectedEncounterId.value = nextId
  if (nextId) {
    sessionStorage.setItem('ai-assistant-patient', nextId)
  } else {
    sessionStorage.removeItem('ai-assistant-patient')
  }
  newSession()
  sessionStorage.removeItem('ai-assistant-session')
  void loadSessions()
}

async function loadSessions() {
  try {
    sessions.value = await apiGet<SessionInfo[]>('/ai/assistant/sessions')
  } catch { sessions.value = [] }
}

async function switchSession(id: string) {
  const seq = ++chatSeq
  loading.value = false
  sessionId.value = id
  turns.value = []
  pendingAction.value = null
  if (!id) return
  try {
    const result = await apiGet<ChatReply>(`/ai/assistant/sessions/${id}`)
    if (seq !== chatSeq || id !== sessionId.value) return
    turns.value = result.history
    await scrollBottom()
  } catch { /* 切换失败保持空 */ }
}

function newSession() {
  chatSeq += 1
  loading.value = false
  sessionId.value = ''
  turns.value = []
  pendingAction.value = null
}

function toggleOpen() {
  open.value = !open.value
  sessionStorage.setItem('ai-assistant-open', open.value ? '1' : '0')
  if (open.value) {
    void loadPatients()
    void loadSessions()
  }
}

async function runAction() {
  if (!pendingAction.value) return
  sessionStorage.setItem('ai-pending-prefill', JSON.stringify(pendingAction.value))
  const target = pendingAction.value.navigateTo
  pendingAction.value = null
  await router.push(target)
}

async function scrollBottom() {
  await nextTick()
  if (bodyRef.value) bodyRef.value.scrollTop = bodyRef.value.scrollHeight
}

async function send() {
  const message = input.value.trim()
  if (!message || loading.value) return
  const contextSeq = chatSeq
  const requestEncounterId = selectedEncounterId.value
  input.value = ''
  turns.value.push({ role: 'user', text: message })
  loading.value = true
  await scrollBottom()
  try {
    const rawWard = auth.wardIds?.[0] || ''
    const wardId = /^\d+$/.test(rawWard) ? rawWard : undefined
    const result = await apiPost<ChatReply>('/ai/assistant/chat', {
      message,
      wardId,
      sessionId: sessionId.value || undefined,
      encounterId: requestEncounterId || undefined,
    }, `assistant-${Date.now()}`)
    if (contextSeq !== chatSeq || requestEncounterId !== selectedEncounterId.value) return
    sessionId.value = result.sessionId
    sessionStorage.setItem('ai-assistant-session', result.sessionId)
    void loadSessions()
    pendingAction.value = result.action ?? null
    if (result.navigateTo) {
      await router.push(result.navigateTo)
    }
    turns.value = result.history.length ? result.history : [...turns.value, { role: 'assistant', text: result.reply }]
  } catch {
    if (contextSeq !== chatSeq || requestEncounterId !== selectedEncounterId.value) return
    turns.value.push({ role: 'assistant', text: '助手暂时不可用，请稍后重试。' })
  } finally {
    if (contextSeq === chatSeq && requestEncounterId === selectedEncounterId.value) {
      loading.value = false
      await scrollBottom()
    }
  }
}

</script>

<template>
  <button class="ai-fab" type="button" @click="toggleOpen">AI 助手</button>
  <section v-if="open" class="ai-panel">
    <header class="ai-panel__head">
      <strong>AI 助手</strong>
      <span>{{ selectedPatient ? `已选患者：${selectedPatient.patientName || selectedPatient.patientId}` : '选患者可查信息、病历、医嘱、检验检查' }}</span>
      <el-select
        :model-value="sessionId"
        placeholder="历史会话"
        size="small"
        style="width:110px"
        :no-data-text="selectedEncounterId ? '当前患者暂无历史会话' : '请先选择患者查看对应历史会话'"
        @change="switchSession"
      >
        <el-option v-for="item in filteredSessions" :key="item.sessionId" :label="item.title" :value="item.sessionId" />
      </el-select>
      <button type="button" @click="newSession">新会话</button>
    </header>
    <div class="ai-patient-bar">
      <el-select
        :model-value="selectedEncounterId"
        :disabled="loading"
        filterable
        clearable
        placeholder="选择患者（可选）"
        size="small"
        style="flex: 1; min-width: 0"
        @change="onPatientChange"
      >
        <el-option
          v-for="item in patients"
          :key="item.encounterId"
          :label="patientOptionLabel(item)"
          :value="item.encounterId"
        />
      </el-select>
      <span v-if="selectedPatient" class="ai-patient-chip">
        {{ selectedPatient.patientName || selectedPatient.patientId }} · {{ selectedPatient.inpatientNo }}
      </span>
    </div>
    <div ref="bodyRef" class="ai-panel__body">
      <p v-if="turns.length === 0" class="ai-panel__hint">{{ patientHint }}</p>
      <div v-for="(turn, index) in turns" :key="index" class="ai-msg" :class="turn.role">
        {{ turn.text }}
      </div>
      <div v-if="loading" class="ai-msg assistant">思考中…</div>
      <button v-if="pendingAction" class="ai-action-btn" type="button" @click="runAction">{{ pendingAction.label }}</button>
    </div>
    <footer class="ai-panel__foot">
      <el-input v-model="input" placeholder="输入问题，回车发送" @keyup.enter="send" />
      <el-button type="primary" :loading="loading" @click="send">发送</el-button>
    </footer>
  </section>
</template>

<style scoped>
.ai-fab { position: fixed; right: 24px; bottom: 24px; z-index: 2000; padding: 12px 20px; border: 0; border-radius: 999px; background: linear-gradient(135deg, #14532d, #2e9e5b); color: #fff; font-weight: 600; box-shadow: 0 8px 24px rgb(20 83 45 / 35%); cursor: pointer; }
.ai-panel { position: fixed; right: 24px; bottom: 84px; z-index: 2000; width: min(400px, calc(100vw - 32px)); height: min(560px, calc(100vh - 120px)); display: flex; flex-direction: column; background: #fff; border: 1px solid #dbe4ea; border-radius: 16px; box-shadow: 0 16px 48px rgb(15 23 42 / 18%); overflow: hidden; }
.ai-panel__head { display: flex; align-items: center; gap: 8px; padding: 14px 16px; border-bottom: 1px solid #eef2f5; }
.ai-panel__head span { flex: 1; color: #64748b; font-size: 12px; }
.ai-panel__head button { border: 0; background: none; color: #2e9e5b; cursor: pointer; }
.ai-patient-bar { display: flex; align-items: center; gap: 8px; padding: 8px 16px; border-bottom: 1px solid #eef2f5; background: #f8fafc; }
.ai-patient-chip { flex-shrink: 0; max-width: 150px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; padding: 2px 8px; border-radius: 999px; background: #e8f7ee; color: #14532d; font-size: 12px; }
.ai-panel__body { flex: 1; overflow-y: auto; padding: 16px; display: flex; flex-direction: column; gap: 10px; }
.ai-panel__hint { color: #94a3b8; font-size: 13px; }
.ai-msg { max-width: 85%; padding: 10px 12px; border-radius: 12px; font-size: 14px; line-height: 1.6; white-space: pre-wrap; }
.ai-msg.user { align-self: flex-end; background: #dcf2e3; }
.ai-msg.assistant { align-self: flex-start; background: #f1f5f9; }
.ai-action-btn { align-self: flex-start; border: 1px solid #2e9e5b; background: #e8f7ee; color: #14532d; border-radius: 999px; padding: 8px 14px; cursor: pointer; font-size: 13px; }
.ai-action-btn:hover { background: #d3f0dd; }
.ai-panel__foot { display: flex; gap: 8px; padding: 12px; border-top: 1px solid #eef2f5; }
</style>
