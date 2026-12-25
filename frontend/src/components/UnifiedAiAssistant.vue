<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { apiGet, apiPost, apiStream } from '@/api/client'
import { fetchEmrPatients, type EmrPatientBox } from '@/api/emr'
import { formatDurationSeconds, modelDisplayLabel } from '@/api/ai'
import { useAuthStore } from '@/stores/auth'
import { useRouter } from 'vue-router'
import { labelOf, sanitizeDisplayText } from '@/utils/labels'

interface Step { tool: string; argsSummary: string; resultSummary: string; durationMs: number | string }
interface Turn { role: string; text: string; steps?: Step[]; cotOpen?: boolean; modelName?: string | null }
interface AssistantAction { type: string; navigateTo: string; label: string; payload: Record<string, string>; confirmToken?: string | null; confirmSummary?: string | null }
interface ChatReply { reply: string; toolUsed?: string | null; history: Turn[]; sessionId: string; navigateTo?: string | null; action?: AssistantAction | null; encounterId?: string | null; steps?: Step[]; modelName?: string | null }
interface SessionInfo { sessionId: string; title: string; turnCount: number; encounterId?: string | null }

const auth = useAuthStore()
const router = useRouter()
const open = ref(sessionStorage.getItem('ai-assistant-open') === '1')
const expanded = ref(sessionStorage.getItem('ai-assistant-expanded') === '1')
const input = ref('')
const loading = ref(false)
const turns = ref<Turn[]>([])
const bodyRef = ref<HTMLElement | null>(null)
const sessions = ref<SessionInfo[]>([])
const sessionId = ref('')
const pendingAction = ref<AssistantAction | null>(null)
const patients = ref<EmrPatientBox[]>([])
const panelRef = ref<HTMLElement | null>(null)
const panelPosition = ref<{ left: number; top: number } | null>(loadStoredPosition())
const dragging = ref(false)
const selectedEncounterId = ref(sessionStorage.getItem('ai-assistant-patient') || '')
let chatSeq = 0
let patientsLoadSeq = 0
let dragState: { offsetX: number; offsetY: number; width: number; height: number } | null = null
let moveHandler: ((event: PointerEvent) => void) | null = null
let endHandler: ((event: PointerEvent) => void) | null = null
let resizeHandler: (() => void) | null = null
const panelStyle = computed(() => {
  if (panelPosition.value === null) return {}
  return {
    left: `${panelPosition.value.left}px`,
    top: `${panelPosition.value.top}px`,
    right: 'auto',
    bottom: 'auto',
  }
})
const selectedPatient = computed(
  () => patients.value.find((item) => String(item.encounterId) === selectedEncounterId.value) || null,
)
const filteredSessions = computed(() => sessions.value.filter((item) => (
  selectedEncounterId.value
    ? String(item.encounterId ?? '') === selectedEncounterId.value
    : !item.encounterId
)))
const patientHint = computed(() => {
  if (selectedPatient.value) {
    const name = selectedPatient.value.patientName || '患者'
    return `已选择患者 ${name}（${selectedPatient.value.inpatientNo}），可直接提问该患者的患者信息、病历摘要、有效医嘱或检验检查结果。`
  }
  return '可先在上方选择患者，再查询患者信息、病历摘要、有效医嘱、检验检查结果；也可直接问：青霉素过敏能用头孢吗？ / 新任务派给谁？'
})
const TOOL_LABELS: Record<string, string> = {
  navigate: '跳转页面', patient_info: '查询患者信息', patient_emr: '读取病历摘要',
  patient_orders: '查询有效医嘱', patient_diagnostics: '查询检验检查', patient_charges: '查询费用',
  search_rag_knowledge: '检索知识库', nurse_assignment_recommendation: '派工推荐',
  prefill_admission: '预填入院申请', prefill_orders: '预填医嘱',
  prefill_discharge: '出院定位', prefill_qc_return: '预填质控退回',
}
function toolLabel(tool: string) { return TOOL_LABELS[tool] || '处理中' }
const ARG_LABELS: Record<string, string> = {
  patientName: '患者', aspect: '方面', page: '页面', query: '检索',
  patientId: '患者编号', diagnosis: '诊断', orderText: '医嘱', taskDescription: '任务', reason: '退回原因',
}
const ARG_VALUE_LABELS: Record<string, string> = {
  location: '床位位置', allergy: '过敏', vitals: '生命体征', diagnosis: '诊断',
  staff: '主管医护', medications: '用药', diagnostics: '检验检查', critical: '危急值',
  progress: '病情变化', total: '费用总额', self_pay: '自付金额', reimbursable: '可报销金额',
  pending: '待确认拆分', categories: '费用分类', orders: '医嘱', beds: '床位', emr: '病历', nursing: '护理',
  handover: '交接班', discharge: '出院', qc: '质控', admissions: '入院',
  consultation: '问诊', outpatient: '门诊', config: '配置', profile: '个人信息', home: '首页',
}
function argsLabel(summary: string) {
  return sanitizeDisplayText(summary).split('，').map((part) => {
    const [key, ...rest] = part.split('=')
    const value = rest.join('=')
    return `${ARG_LABELS[key] || key}=${ARG_VALUE_LABELS[value] || value}`
  }).join('，')
}
const PATIENT_CONTEXT_ROUTES = new Set(['/emr', '/orders', '/beds', '/discharge'])
function withPatientContextQuery(target: string, encounterId: string) {
  if (!target || !encounterId) return target
  const hashIndex = target.indexOf('#')
  const hash = hashIndex >= 0 ? target.slice(hashIndex) : ''
  const withoutHash = hashIndex >= 0 ? target.slice(0, hashIndex) : target
  const queryIndex = withoutHash.indexOf('?')
  const pathname = queryIndex >= 0 ? withoutHash.slice(0, queryIndex) : withoutHash
  const existingQuery = queryIndex >= 0 ? withoutHash.slice(queryIndex + 1) : ''
  const normalizedPath = pathname.length > 1 ? pathname.replace(/\/+$/, '') : pathname
  if (!PATIENT_CONTEXT_ROUTES.has(normalizedPath)) return target
  const hasEncounterQuery = existingQuery.split('&').some((pair) => pair.split('=')[0] === 'encounterId')
  if (hasEncounterQuery) return target
  const separator = queryIndex < 0 ? '?' : (existingQuery ? '&' : '')
  return `${withoutHash}${separator}encounterId=${encodeURIComponent(encounterId)}${hash}`
}
function cotSeconds(turn: Turn) {
  return formatDurationSeconds((turn.steps || []).reduce((sum, s) => sum + (Number(s.durationMs) || 0), 0))
}
function stepSeconds(step: Step) {
  return formatDurationSeconds(step.durationMs)
}
function toggleCot(turn: Turn) { turn.cotOpen = !turn.cotOpen }
const quickPrompts = [
  '查看患者信息',
  '读取病历摘要',
  '查看当前有效医嘱',
  '查看检验检查结果',
  '患者住在哪个床位',
  '青霉素过敏能用头孢吗',
]

function loadStoredPosition(): { left: number; top: number } | null {
  try {
    const raw = sessionStorage.getItem('ai-assistant-position')
    if (!raw) return null
    const parsed = JSON.parse(raw) as { left?: unknown; top?: unknown }
    if (
      parsed
      && typeof parsed.left === 'number'
      && typeof parsed.top === 'number'
      && Number.isFinite(parsed.left)
      && Number.isFinite(parsed.top)
      && parsed.left >= 0
      && parsed.top >= 0
    ) {
      return { left: parsed.left, top: parsed.top }
    }
  } catch {
    // 非法持久化内容忽略，回退默认右下角定位
  }
  return null
}

function viewportSize() {
  const width = typeof window !== 'undefined' && Number.isFinite(window.innerWidth) ? window.innerWidth : 1280
  const height = typeof window !== 'undefined' && Number.isFinite(window.innerHeight) ? window.innerHeight : 800
  return { width, height }
}

function panelSizeForViewport(expandedNow: boolean, vw: number, vh: number) {
  if (expandedNow) {
    return {
      width: Math.max(0, Math.min(1040, vw - 48)),
      height: Math.max(0, vh - 48),
    }
  }
  return {
    width: Math.max(0, Math.min(520, vw - 32)),
    height: Math.max(0, Math.min(760, vh - 104)),
  }
}

function clampedPosition(left: number, top: number, width: number, height: number) {
  const viewport = viewportSize()
  return {
    left: Math.round(Math.min(Math.max(0, left), Math.max(0, viewport.width - width))),
    top: Math.round(Math.min(Math.max(0, top), Math.max(0, viewport.height - height))),
  }
}

function persistPosition(position: { left: number; top: number }) {
  panelPosition.value = position
  sessionStorage.setItem('ai-assistant-position', JSON.stringify(position))
}

function clampPositionToViewport() {
  if (panelPosition.value === null) return
  const viewport = viewportSize()
  const size = panelSizeForViewport(expanded.value, viewport.width, viewport.height)
  const next = clampedPosition(panelPosition.value.left, panelPosition.value.top, size.width, size.height)
  persistPosition(next)
}

function onDragStart(event: PointerEvent) {
  if (!event) return
  if (typeof event.button === 'number' && event.button !== 0) return
  if (typeof window !== 'undefined' && window.innerWidth <= 720) return
  const target = event.target as { closest?: (selector: string) => unknown } | null
  if (target?.closest?.('button, a, input, textarea, select, .el-select, .el-dropdown, .el-input, .el-button, [data-no-drag]')) {
    return
  }
  event.preventDefault?.()
  const viewport = viewportSize()
  const rect = panelRef.value?.getBoundingClientRect?.()
  const fallback = panelSizeForViewport(expanded.value, viewport.width, viewport.height)
  const left = rect && Number.isFinite(rect.left) ? rect.left : viewport.width - fallback.width - 24
  const top = rect && Number.isFinite(rect.top) ? rect.top : viewport.height - fallback.height - 24
  const width = rect && Number.isFinite(rect.width) && rect.width > 0 ? rect.width : fallback.width
  const height = rect && Number.isFinite(rect.height) && rect.height > 0 ? rect.height : fallback.height
  dragState = {
    offsetX: event.clientX - left,
    offsetY: event.clientY - top,
    width,
    height,
  }
  dragging.value = true
  moveHandler = (moveEvent: PointerEvent) => {
    if (!dragState) return
    const next = clampedPosition(
      moveEvent.clientX - dragState.offsetX,
      moveEvent.clientY - dragState.offsetY,
      dragState.width,
      dragState.height,
    )
    persistPosition(next)
  }
  endHandler = () => {
    stopDragging()
  }
  if (typeof window !== 'undefined' && typeof window.addEventListener === 'function') {
    window.addEventListener('pointermove', moveHandler)
    window.addEventListener('pointerup', endHandler)
    window.addEventListener('pointercancel', endHandler)
  }
}

function stopDragging() {
  dragging.value = false
  dragState = null
  if (typeof window !== 'undefined' && typeof window.removeEventListener === 'function') {
    if (moveHandler) window.removeEventListener('pointermove', moveHandler)
    if (endHandler) {
      window.removeEventListener('pointerup', endHandler)
      window.removeEventListener('pointercancel', endHandler)
    }
  }
  moveHandler = null
  endHandler = null
}

function resetPanelPosition() {
  panelPosition.value = null
  sessionStorage.removeItem('ai-assistant-position')
}

onMounted(async () => {
  if (typeof window !== 'undefined' && typeof window.addEventListener === 'function') {
    resizeHandler = () => clampPositionToViewport()
    window.addEventListener('resize', resizeHandler)
  }
  await loadPatients()
  const savedSession = sessionStorage.getItem('ai-assistant-session') || ''
  if (open.value) {
    await loadSessions()
    if (savedSession) await switchSession(savedSession)
  }
})

onBeforeUnmount(() => {
  stopDragging()
  if (resizeHandler && typeof window !== 'undefined' && typeof window.removeEventListener === 'function') {
    window.removeEventListener('resize', resizeHandler)
  }
  resizeHandler = null
})

async function loadPatients() {
  const loadSeq = ++patientsLoadSeq
  const selectionAtStart = selectedEncounterId.value
  let rows: EmrPatientBox[]
  try {
    const fetched = await fetchEmrPatients()
    // 并发刷新（打开面板/展开下拉）时旧响应不得覆盖新列表或清掉刚选的患者
    if (loadSeq !== patientsLoadSeq) return
    rows = Array.isArray(fetched) ? fetched : []
  } catch {
    // 刷新失败保留已有列表与已选患者，避免下拉瞬间变空、选择丢失
    return
  }
  // ID 统一成字符串：后端 Long 序列化与 sessionStorage 类型不一致时严格相等会让已选状态对不上
  patients.value = rows.map((item) => ({
    ...item,
    patientId: String(item.patientId),
    encounterId: String(item.encounterId),
  }))
  const saved = sessionStorage.getItem('ai-assistant-patient') || selectedEncounterId.value
  if (saved && patients.value.some((item) => item.encounterId === saved)) {
    selectedEncounterId.value = saved
  } else if (selectedEncounterId.value === selectionAtStart && selectedEncounterId.value) {
    selectedEncounterId.value = ''
    sessionStorage.removeItem('ai-assistant-patient')
  }
}

function onPatientDropdownVisible(visible: boolean) {
  // 展开下拉时刷新，含刚入院/刚分床的本科室患者；选择状态由 loadPatients 的序号与保存值保护
  if (visible) void loadPatients()
}

function patientOptionLabel(item: EmrPatientBox): string {
  const name = item.patientName || '患者'
  const diagnosis = item.admissionDiagnosisName || '诊断待补充'
  return `${name} · ${item.inpatientNo} · ${diagnosis}`
}

function onPatientChange(value: string | number | null | undefined) {
  const nextId = value === null || value === undefined || value === '' ? '' : String(value)
  // update:model-value 与 change 会先后触发同一值：第二次只同步持久化，不重复重置会话；
  // 同值重选也走这里修复受控下拉显示与内部状态脱节，而不是直接 return。
  if (nextId === selectedEncounterId.value) {
    if (nextId) {
      sessionStorage.setItem('ai-assistant-patient', nextId)
    } else {
      sessionStorage.removeItem('ai-assistant-patient')
    }
    return
  }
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

function toggleExpanded() {
  expanded.value = !expanded.value
  sessionStorage.setItem('ai-assistant-expanded', expanded.value ? '1' : '0')
  if (panelPosition.value !== null) {
    const viewport = viewportSize()
    const size = panelSizeForViewport(expanded.value, viewport.width, viewport.height)
    const next = clampedPosition(panelPosition.value.left, panelPosition.value.top, size.width, size.height)
    persistPosition(next)
  }
}

const confirming = ref(false)
const confirmReason = ref('')

async function confirmInChat() {
  if (!pendingAction.value?.confirmToken || confirming.value) return
  const contextSeq = chatSeq
  confirming.value = true
  try {
    const result = await apiPost<{ ok: boolean; message: string }>('/ai/assistant/action/confirm', {
      token: pendingAction.value.confirmToken,
      reason: confirmReason.value.trim() || undefined,
    })
    if (contextSeq !== chatSeq) return
    turns.value.push({ role: 'assistant', text: sanitizeDisplayText(result.message) })
    // 成功或失败都移除卡片：失败时令牌可能仍可用，但避免误点，重新发起更清晰
    pendingAction.value = null
    confirmReason.value = '' 
  } catch {
    turns.value.push({ role: 'assistant', text: '确认失败，请跳转页面处理。' })
  } finally {
    confirming.value = false
    await scrollBottom()
  }
}

async function runAction() {
  if (!pendingAction.value) return
  sessionStorage.setItem('ai-pending-prefill', JSON.stringify(pendingAction.value))
  const target = pendingAction.value.navigateTo
  pendingAction.value = null
  if (router.currentRoute.value.path === target) {
    window.dispatchEvent(new CustomEvent('ai-prefill'))
  } else {
    await router.push(target)
  }
}

async function scrollBottom() {
  await nextTick()
  if (bodyRef.value) bodyRef.value.scrollTop = bodyRef.value.scrollHeight
}

function sendPrompt(prompt: string) {
  if (loading.value) return
  input.value = prompt
  void send()
}

function onInputKeydown(event: KeyboardEvent) {
  if (event.isComposing || event.keyCode === 229 || event.shiftKey) return
  if (event.key === 'Enter') {
    event.preventDefault()
    void send()
  }
}

async function send() {
  const message = input.value.trim()
  if (!message || loading.value) return
  const contextSeq = chatSeq
  const requestEncounterId = selectedEncounterId.value
  input.value = ''
  pendingAction.value = null
  confirmReason.value = ''
  turns.value.push({ role: 'user', text: message })
  loading.value = true
  await scrollBottom()
  try {
    const rawWard = auth.wardIds?.[0] || ''
    const wardId = /^\d+$/.test(rawWard) ? rawWard : undefined
    if (contextSeq !== chatSeq) return
    // 流式：先放一个进行中的助手气泡，步骤与回答增量实时填充（必须为响应式对象，直接改属性才能触发视图更新）
    const liveTurn = reactive<Turn>({ role: 'assistant', text: '', steps: [], cotOpen: true })
    turns.value.push(liveTurn)
    let result: ChatReply | null = null
    await apiStream('/ai/assistant/chat/stream', {
      message,
      wardId,
      sessionId: sessionId.value || undefined,
      encounterId: requestEncounterId || undefined,
    }, (event, data) => {
      if (contextSeq !== chatSeq) return
      const payload = data as { step?: Step; delta?: string }
      if (event === 'step' && payload.step) {
        liveTurn.steps = [...(liveTurn.steps || []), payload.step]
        void scrollBottom()
      } else if (event === 'token' && payload.delta) {
        liveTurn.text += payload.delta
        void scrollBottom()
      } else if (event === 'done') {
        result = data as ChatReply
      } else if (event === 'error') {
        throw new Error('stream error')
      }
    })
    if (!result) throw new Error('no result')
    const finalResult: ChatReply = result
    if (contextSeq !== chatSeq || requestEncounterId !== selectedEncounterId.value) return
    sessionId.value = finalResult.sessionId
    sessionStorage.setItem('ai-assistant-session', finalResult.sessionId)
    void loadSessions()
    pendingAction.value = finalResult.action ?? null
    const replyEncounterId = finalResult.encounterId ? String(finalResult.encounterId) : ''
    if (replyEncounterId && replyEncounterId !== selectedEncounterId.value
        && patients.value.some((item) => item.encounterId === replyEncounterId)) {
      selectedEncounterId.value = replyEncounterId
      sessionStorage.setItem('ai-assistant-patient', replyEncounterId)
    }
    if (finalResult.navigateTo) {
      const target = withPatientContextQuery(finalResult.navigateTo, selectedEncounterId.value)
      await router.push(target)
    }
    turns.value = finalResult.history.length ? finalResult.history : [...turns.value.slice(0, -1), { role: 'assistant', text: finalResult.reply }]
    const lastAssistant = [...turns.value].reverse().find((t) => t.role === 'assistant')
    if (lastAssistant) {
      if (finalResult.steps?.length) lastAssistant.steps = finalResult.steps
      if (finalResult.modelName) lastAssistant.modelName = finalResult.modelName
    }
  } catch {
    if (contextSeq !== chatSeq || requestEncounterId !== selectedEncounterId.value) return
    const last = turns.value[turns.value.length - 1]
    if (last?.role === 'assistant' && !last.text && !last.steps?.length) {
      last.text = '助手暂时不可用，请稍后重试。'
    } else {
      turns.value.push({ role: 'assistant', text: '助手暂时不可用，请稍后重试。' })
    }
  } finally {
    if (contextSeq === chatSeq && requestEncounterId === selectedEncounterId.value) {
      loading.value = false
      await scrollBottom()
    }
  }
}

</script>

<template>
  <button v-if="!open" class="ai-fab" type="button" aria-label="打开 AI 助手" @click="toggleOpen">
    <span class="ai-fab__icon">✦</span>
    <span>AI 助手</span>
    <span class="ai-fab__dot" aria-hidden="true"></span>
  </button>
  <section
    v-if="open"
    ref="panelRef"
    class="ai-panel"
    :class="{ 'is-expanded': expanded, 'is-dragging': dragging }"
    :style="panelStyle"
    role="dialog"
    aria-label="AI 临床助手"
    :aria-modal="false"
  >
    <header class="ai-panel__head" @pointerdown="onDragStart">
      <div class="ai-brand" title="按住标题栏可拖动浮窗，双击还原位置" @dblclick="resetPanelPosition">
        <span class="ai-brand__icon" aria-hidden="true">✚</span>
        <div class="ai-brand__text">
          <strong>AI 临床助手</strong>
          <span>{{ selectedPatient ? `已选患者：${selectedPatient.patientName || '患者'} · ${selectedPatient.inpatientNo}` : '通用问答 · 可先选择患者' }}</span>
        </div>
      </div>
      <div class="ai-panel__actions">
        <el-select
          :model-value="sessionId"
          placeholder="历史会话"
          size="small"
          class="ai-history-select"
          :no-data-text="selectedEncounterId ? '当前患者暂无历史会话' : '请先选择患者查看对应历史会话'"
          @update:model-value="switchSession"
        >
          <el-option v-for="item in filteredSessions" :key="item.sessionId" :label="item.title" :value="item.sessionId" />
        </el-select>
        <button class="ai-head-btn ai-head-btn--new" type="button" title="新会话" aria-label="新会话" @click="newSession">
          <span class="ai-head-btn__icon" aria-hidden="true">＋</span>
          <span class="ai-head-btn__text">新会话</span>
        </button>
        <button
          class="ai-head-btn ai-head-btn--icon"
          type="button"
          :title="expanded ? '还原窗口' : '放大窗口'"
          :aria-label="expanded ? '还原窗口' : '放大窗口'"
          @click="toggleExpanded"
        >
          {{ expanded ? '⤡' : '⤢' }}
        </button>
        <button class="ai-head-btn ai-head-btn--close" type="button" title="关闭 AI 助手" aria-label="关闭 AI 助手" @click="toggleOpen">×</button>
      </div>
    </header>
    <div class="ai-patient-bar">
      <span class="ai-patient-label">患者上下文</span>
      <el-select
        :model-value="selectedEncounterId"
        :disabled="loading"
        filterable
        clearable
        placeholder="选择患者（可选）"
        size="small"
        class="ai-patient-select"
        @update:model-value="onPatientChange"
        @change="onPatientChange"
        @visible-change="onPatientDropdownVisible"
      >
        <el-option
          v-for="item in patients"
          :key="item.encounterId"
          :label="patientOptionLabel(item)"
          :value="item.encounterId"
        />
      </el-select>
      <span
        v-if="selectedPatient"
        class="ai-patient-chip"
        :title="`${selectedPatient.admissionDiagnosisName || '诊断待补充'} · ${labelOf(selectedPatient.status)}`"
      >
        {{ selectedPatient.patientName || '患者' }} · {{ selectedPatient.inpatientNo }}
      </span>
      <span v-else class="ai-patient-empty">未选择患者</span>
    </div>
    <div ref="bodyRef" class="ai-panel__body">
      <div v-if="turns.length === 0 && !loading" class="ai-welcome">
        <div class="ai-welcome__icon" aria-hidden="true">✦</div>
        <h3>有什么可以帮您？</h3>
        <p>{{ patientHint }}</p>
        <div class="ai-quick-grid">
          <button
            v-for="prompt in quickPrompts"
            :key="prompt"
            class="ai-quick-chip"
            type="button"
            :disabled="loading"
            @click="sendPrompt(prompt)"
          >
            {{ prompt }}
          </button>
        </div>
      </div>
      <div v-for="(turn, index) in turns" :key="index" class="ai-msg-row" :class="turn.role">
        <span class="ai-avatar" aria-hidden="true">{{ turn.role === 'assistant' ? '✦' : (auth.username ? auth.username.slice(0, 1) : '我') }}</span>
        <div class="ai-bubble">
          <div v-if="turn.steps?.length" class="ai-cot">
            <button type="button" class="ai-cot__toggle" @click="toggleCot(turn)">
              <span>已思考 {{ turn.steps.length }} 步 · {{ cotSeconds(turn) }}s</span>
              <span class="ai-cot__chevron" :class="{ open: turn.cotOpen }">›</span>
            </button>
            <div v-if="turn.cotOpen" class="ai-cot__body">
              <div v-for="(step, si) in turn.steps" :key="si" class="ai-step">
                <span class="ai-step__tool">{{ toolLabel(step.tool) }}</span>
                <span v-if="step.argsSummary" class="ai-step__args">（{{ argsLabel(step.argsSummary) }}）</span>
                <span class="ai-step__time">{{ stepSeconds(step) }}s</span>
                <div class="ai-step__result">{{ sanitizeDisplayText(step.resultSummary) }}</div>
              </div>
            </div>
          </div>
          <div v-if="turn.role === 'assistant' && turn.modelName" class="ai-model-badge">模型 {{ modelDisplayLabel(turn.modelName) }}</div>
          <span v-if="turn.text">{{ turn.role === 'assistant' ? sanitizeDisplayText(turn.text) : turn.text }}</span>
          <span v-else-if="loading && index === turns.length - 1" class="ai-thinking">正在思考<span class="ai-dots" aria-hidden="true"><i></i><i></i><i></i></span></span>
        </div>
      </div>
      <div v-if="loading && !turns.length" class="ai-msg-row assistant">
        <span class="ai-avatar" aria-hidden="true">✦</span>
        <div class="ai-bubble ai-bubble--loading">
          <span>正在思考</span>
          <span class="ai-dots" aria-hidden="true"><i></i><i></i><i></i></span>
        </div>
      </div>
      <div v-if="pendingAction?.confirmToken" class="ai-confirm-card">
        <div class="ai-confirm-card__summary">{{ sanitizeDisplayText(pendingAction.confirmSummary) }}</div>
        <el-input v-if="pendingAction.payload.form === 'qc-return'" v-model="confirmReason"
          size="small" placeholder="退回原因（可修改，留空用上方原因）" />
        <div class="ai-confirm-card__actions">
          <el-button type="primary" size="small" :loading="confirming" @click="confirmInChat">确认执行</el-button>
          <el-button size="small" @click="runAction">{{ pendingAction.label }}</el-button>
          <el-button size="small" link @click="pendingAction = null">取消</el-button>
        </div>
      </div>
      <button v-else-if="pendingAction" class="ai-action-btn" type="button" @click="runAction">
        <span>前往 {{ pendingAction.label }}</span>
        <span aria-hidden="true">→</span>
      </button>
    </div>
    <footer class="ai-panel__foot">
      <div class="ai-composer">
        <el-input
          v-model="input"
          type="textarea"
          :autosize="{ minRows: 1, maxRows: 4 }"
          resize="none"
          placeholder="输入问题，例如：这个患者住在哪个床位…"
          @keydown="onInputKeydown"
        />
        <el-button class="ai-send-btn" type="primary" :loading="loading" :disabled="!input.trim() || loading" @click="send">
          发送
        </el-button>
      </div>
      <div class="ai-foot-hint">
        <span>Enter 发送 · Shift+Enter 换行</span>
        <span>回答仅基于已授权脱敏数据，需医生确认</span>
      </div>
    </footer>
  </section>
</template>

<style scoped>
.ai-fab {
  position: fixed;
  right: 24px;
  bottom: 24px;
  z-index: 2000;
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding: 12px 20px;
  border: 1px solid rgb(255 255 255 / 28%);
  border-radius: 999px;
  background: linear-gradient(135deg, #14532d 0%, #2e9e5b 100%);
  color: #fff;
  font-size: 14px;
  font-weight: 600;
  box-shadow: 0 12px 32px rgb(20 83 45 / 32%);
  cursor: pointer;
  transition: transform 0.18s ease, box-shadow 0.18s ease;
}
.ai-fab:hover {
  transform: translateY(-2px);
  box-shadow: 0 18px 40px rgb(20 83 45 / 38%);
}
.ai-fab__icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 22px;
  height: 22px;
  border-radius: 50%;
  background: rgb(255 255 255 / 18%);
  font-size: 13px;
}
.ai-fab__dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: #86efac;
  box-shadow: 0 0 0 3px rgb(134 239 172 / 26%);
}
.ai-panel {
  position: fixed;
  right: 24px;
  bottom: 24px;
  z-index: 2000;
  width: min(520px, calc(100vw - 32px));
  height: min(760px, calc(100vh - 104px));
  height: min(760px, calc(100dvh - 104px));
  display: flex;
  flex-direction: column;
  background: #fff;
  border: 1px solid #dbe4ea;
  border-radius: 20px;
  box-shadow: 0 24px 64px rgb(15 23 42 / 24%);
  overflow: hidden;
  transition: width 0.22s ease, height 0.22s ease, border-radius 0.22s ease;
}
.ai-panel.is-expanded {
  width: min(1040px, calc(100vw - 48px));
  height: calc(100vh - 48px);
  height: calc(100dvh - 48px);
  right: 24px;
  bottom: 24px;
}
.ai-panel__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  min-width: 0;
  padding: 14px 18px;
  border-bottom: 1px solid #e7eef3;
  background: linear-gradient(180deg, #ffffff 0%, #f7fbf9 100%);
  cursor: grab;
  touch-action: none;
}
.ai-panel.is-dragging {
  user-select: none;
}
.ai-panel.is-dragging .ai-panel__head {
  cursor: grabbing;
}
.ai-panel.is-dragging .ai-panel__body {
  user-select: none;
}
.ai-panel__head .ai-history-select,
.ai-panel__head button {
  cursor: pointer;
}
.ai-brand {
  display: flex;
  align-items: center;
  gap: 10px;
  flex: 1 1 auto;
  min-width: 0;
}
.ai-brand__icon {
  flex-shrink: 0;
  width: 36px;
  height: 36px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border-radius: 12px;
  background: linear-gradient(135deg, #14532d 0%, #2e9e5b 100%);
  color: #fff;
  font-size: 17px;
  box-shadow: 0 6px 16px rgb(20 83 45 / 24%);
}
.ai-brand__text {
  display: flex;
  flex-direction: column;
  min-width: 0;
  gap: 2px;
}
.ai-brand__text strong {
  display: block;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: #0f2f1d;
  font-size: 15px;
  line-height: 1.25;
}
.ai-brand__text span {
  display: block;
  max-width: 230px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: #64748b;
  font-size: 12px;
}
.ai-panel__actions {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
  min-width: 0;
}
.ai-history-select {
  flex-shrink: 0;
  width: 128px;
}
.ai-head-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  height: 28px;
  padding: 0 9px;
  border: 1px solid transparent;
  border-radius: 8px;
  background: transparent;
  color: #2e7d52;
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
  transition: background 0.15s ease, color 0.15s ease;
}
.ai-head-btn:hover {
  background: #e8f7ee;
  color: #14532d;
}
.ai-head-btn--new {
  gap: 3px;
  white-space: nowrap;
}
.ai-head-btn__icon {
  display: none;
  font-size: 15px;
  line-height: 1;
}
.ai-head-btn--icon {
  width: 28px;
  padding: 0;
  font-size: 16px;
  color: #475569;
}
.ai-head-btn--close {
  width: 28px;
  padding: 0;
  font-size: 20px;
  line-height: 1;
  color: #64748b;
}
.ai-head-btn--close:hover {
  background: #fee2e2;
  color: #b91c1c;
}
.ai-patient-bar {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
  padding: 10px 18px;
  border-bottom: 1px solid #edf3f1;
  background: #f4faf6;
}
.ai-patient-label {
  flex-shrink: 0;
  color: #14532d;
  font-size: 12px;
  font-weight: 600;
  white-space: nowrap;
}
.ai-patient-select {
  flex: 1;
  min-width: 0;
}
.ai-patient-chip {
  flex-shrink: 0;
  max-width: 170px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  padding: 4px 10px;
  border-radius: 999px;
  background: #dcf3e5;
  color: #14532d;
  font-size: 12px;
  font-weight: 500;
}
.ai-patient-empty {
  flex-shrink: 0;
  color: #94a3b8;
  font-size: 12px;
}
.ai-panel__body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 18px;
  display: flex;
  flex-direction: column;
  gap: 14px;
  background: #fbfdfc;
  scrollbar-width: thin;
  scrollbar-color: #cfe3d8 transparent;
}
.ai-panel__body::-webkit-scrollbar {
  width: 6px;
}
.ai-panel__body::-webkit-scrollbar-thumb {
  border-radius: 999px;
  background: #cfe3d8;
}
.ai-welcome {
  margin: auto;
  width: min(100%, 440px);
  display: flex;
  flex-direction: column;
  align-items: center;
  text-align: center;
  gap: 10px;
  padding: 18px 6px;
}
.ai-welcome__icon {
  width: 48px;
  height: 48px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border-radius: 16px;
  background: linear-gradient(135deg, #e8f7ee 0%, #dcf3e5 100%);
  color: #14532d;
  font-size: 22px;
  box-shadow: inset 0 0 0 1px rgb(46 158 91 / 16%);
}
.ai-welcome h3 {
  margin: 0;
  color: #0f2f1d;
  font-size: 17px;
  font-weight: 650;
}
.ai-welcome p {
  margin: 0;
  color: #64748b;
  font-size: 13px;
  line-height: 1.6;
}
.ai-quick-grid {
  width: 100%;
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px;
  margin-top: 6px;
}
.ai-quick-chip {
  padding: 9px 10px;
  border: 1px solid #d7e8de;
  border-radius: 10px;
  background: #fff;
  color: #234437;
  font-size: 12px;
  line-height: 1.35;
  cursor: pointer;
  transition: border-color 0.15s ease, background 0.15s ease, transform 0.15s ease;
}
.ai-quick-chip:hover:not(:disabled) {
  border-color: #2e9e5b;
  background: #f2fbf6;
  transform: translateY(-1px);
}
.ai-quick-chip:disabled {
  opacity: 0.55;
  cursor: not-allowed;
}
.ai-msg-row {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  max-width: 88%;
}
.ai-msg-row.user {
  align-self: flex-end;
  flex-direction: row-reverse;
}
.ai-msg-row.assistant {
  align-self: flex-start;
}
.ai-avatar {
  flex-shrink: 0;
  width: 26px;
  height: 26px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border-radius: 50%;
  font-size: 12px;
  font-weight: 600;
}
.ai-msg-row.assistant .ai-avatar {
  background: linear-gradient(135deg, #14532d 0%, #2e9e5b 100%);
  color: #fff;
}
.ai-msg-row.user .ai-avatar {
  background: #d8efe1;
  color: #14532d;
}
.ai-bubble {
  max-width: 82%;
  padding: 10px 13px;
  border-radius: 14px;
  font-size: 14px;
  line-height: 1.65;
  white-space: pre-wrap;
  word-break: break-word;
}
.ai-msg-row.assistant .ai-bubble {
  background: #fff;
  border: 1px solid #e2ebe6;
  color: #1e293b;
  box-shadow: 0 2px 10px rgb(15 23 42 / 5%);
  border-top-left-radius: 4px;
}
.ai-msg-row.user .ai-bubble {
  background: #dcf3e5;
  border: 1px solid #c2e7d0;
  color: #14532d;
  border-top-right-radius: 4px;
}
.ai-cot { margin-bottom: 8px; }
.ai-model-badge { margin-bottom: 4px; font-size: 11px; color: #94a3b8; }
.ai-cot__toggle { display: inline-flex; align-items: center; gap: 4px; padding: 0; border: 0; background: none; cursor: pointer; font-size: 12px; color: #94a3b8; }
.ai-cot__toggle:hover { color: #64748b; }
.ai-cot__chevron { display: inline-block; transition: transform .15s ease; font-size: 14px; line-height: 1; }
.ai-cot__chevron.open { transform: rotate(90deg); }
.ai-cot__body { margin-top: 6px; padding-left: 10px; border-left: 2px solid #e2e8f0; font-size: 12px; color: #64748b; }
.ai-step { margin-top: 6px; }
.ai-step:first-child { margin-top: 0; }
.ai-step__tool { color: #475569; font-weight: 600; }
.ai-step__time { margin-left: 6px; color: #cbd5e1; }
.ai-step__result { margin-top: 2px; line-height: 1.5; }
.ai-bubble--loading {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  color: #64748b;
}
.ai-dots {
  display: inline-flex;
  gap: 3px;
  align-items: center;
}
.ai-dots i {
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: #2e9e5b;
  animation: ai-dot-bounce 1.1s infinite ease-in-out;
}
.ai-dots i:nth-child(2) { animation-delay: 0.15s; }
.ai-dots i:nth-child(3) { animation-delay: 0.3s; }
@keyframes ai-dot-bounce {
  0%, 80%, 100% { transform: translateY(0); opacity: 0.45; }
  40% { transform: translateY(-4px); opacity: 1; }
}
.ai-action-btn {
  align-self: flex-start;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  border: 1px solid #2e9e5b;
  background: #e8f7ee;
  color: #14532d;
  border-radius: 999px;
  padding: 8px 16px;
  cursor: pointer;
  font-size: 13px;
  font-weight: 500;
  transition: background 0.15s ease, transform 0.15s ease;
}
.ai-action-btn:hover {
  background: #d3f0dd;
  transform: translateY(-1px);
}
.ai-panel__foot {
  padding: 12px 16px 10px;
  border-top: 1px solid #eef2f5;
  background: #fff;
}
.ai-composer {
  display: flex;
  align-items: flex-end;
  gap: 8px;
  min-width: 0;
}
.ai-composer :deep(.el-textarea) {
  flex: 1;
  min-width: 0;
}
.ai-composer :deep(.el-textarea__inner) {
  border-radius: 12px;
  resize: none;
  padding: 9px 12px;
  line-height: 1.5;
  box-shadow: 0 0 0 1px #dbe4ea inset;
}
.ai-composer :deep(.el-textarea__inner:focus) {
  box-shadow: 0 0 0 1px #2e9e5b inset;
}
.ai-send-btn {
  flex-shrink: 0;
  min-width: 76px;
  border-radius: 10px;
  --el-button-bg-color: #2e9e5b;
  --el-button-border-color: #2e9e5b;
  --el-button-hover-bg-color: #23814a;
  --el-button-hover-border-color: #23814a;
}
.ai-foot-hint {
  display: flex;
  justify-content: space-between;
  gap: 10px;
  margin-top: 8px;
  color: #94a3b8;
  font-size: 11px;
  line-height: 1.4;
}
@media (max-width: 720px) {
  .ai-fab {
    right: 16px;
    bottom: 16px;
  }
  .ai-panel,
  .ai-panel.is-expanded {
    inset: 8px;
    left: 8px !important;
    top: 8px !important;
    right: 8px !important;
    bottom: 8px !important;
    width: calc(100vw - 16px);
    height: calc(100vh - 16px);
    height: calc(100dvh - 16px);
    border-radius: 16px;
  }
  .ai-panel__head {
    flex-wrap: wrap;
    align-items: flex-start;
    padding: 12px;
    gap: 8px;
  }
  .ai-brand {
    flex: 1 1 100%;
  }
  .ai-brand__text {
    flex: 1;
  }
  .ai-brand__text strong,
  .ai-brand__text span {
    max-width: 100%;
  }
  .ai-panel__actions {
    width: 100%;
    flex-wrap: wrap;
    justify-content: flex-end;
    gap: 4px;
  }
  .ai-patient-bar {
    padding: 8px 12px;
    flex-wrap: wrap;
  }
  .ai-panel__body {
    padding: 14px;
  }
  .ai-quick-grid {
    grid-template-columns: 1fr;
  }
  .ai-foot-hint {
    flex-direction: column;
    gap: 2px;
  }
}
@media (max-width: 480px) {
  .ai-panel__head {
    padding: 10px 12px;
    gap: 8px;
  }
  .ai-brand__icon {
    width: 32px;
    height: 32px;
    border-radius: 10px;
    font-size: 15px;
  }
  .ai-panel__actions {
    gap: 3px;
  }
  .ai-history-select {
    flex: 1 1 auto;
    width: auto;
    min-width: 0;
  }
  .ai-head-btn--new,
  .ai-head-btn--icon,
  .ai-head-btn--close {
    flex-shrink: 0;
    width: 32px;
    height: 32px;
    padding: 0;
  }
  .ai-head-btn--new .ai-head-btn__icon {
    display: inline;
  }
  .ai-head-btn--new .ai-head-btn__text {
    display: none;
  }
  .ai-patient-bar {
    padding: 8px 12px;
    gap: 6px;
  }
  .ai-patient-label {
    display: none;
  }
  .ai-patient-chip {
    max-width: 112px;
    padding: 3px 8px;
    font-size: 11px;
  }
  .ai-patient-empty {
    display: none;
  }
  .ai-panel__foot {
    padding: 10px 12px 8px;
  }
  .ai-send-btn {
    min-width: 64px;
    padding-left: 10px;
    padding-right: 10px;
  }
  .ai-foot-hint {
    font-size: 10px;
  }
}
.ai-confirm-card { margin: 8px 12px; padding: 12px; border: 1px solid #c7d2fe; background: #eef2ff; border-radius: 12px; display: flex; flex-direction: column; gap: 8px; }
.ai-confirm-card__summary { font-size: 13px; color: #1e293b; line-height: 1.6; }
.ai-confirm-card__actions { display: flex; gap: 8px; align-items: center; }
</style>
