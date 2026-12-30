import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { fetchEmrPatients, type EmrPatientBox } from '../api/emr'
import { fetchCurrentUserProfile, type UserProfile } from '../api/auth'
import { formatDurationSeconds, modelDisplayLabel } from '../api/ai'
import {
  confirmAssistantAction,
  deleteAssistantMemory,
  fetchAssistantAudits,
  fetchAssistantMemories,
  fetchAssistantSessions,
  openAssistantSession,
  streamAssistantChat,
  updateAssistantMemory,
  type AssistantAction,
  type AssistantChatReply,
  type AssistantSessionInfo,
  type AssistantStep,
  type AssistantTurn,
} from '../api/assistant'
import { useAuthStore } from '../stores/auth'
import { setPendingAiPrefill } from '../stores/aiPrefill'
import { fmtDateTime, labelOf, sanitizeDisplayText } from '../utils/labels'
import { toUserErrorMessage } from '../utils/userErrorMessage'
import {
  PROACTIVE_NOTICE_EVENT,
  clearActiveProactiveBriefing,
  consumeProactiveAction,
  markProactiveNoticeSeen,
  setActiveProactiveBriefing,
  useActiveProactiveBriefing,
  type ActiveProactiveBriefing,
  type ProactiveNoticeEventDetail,
  type ProactiveNoticePayload,
} from './proactiveUrgentBriefing'

export { formatDurationSeconds, modelDisplayLabel }

const ID_LIKE_TITLE = /^[0-9]+$|^[0-9a-fA-F]{16,}(-e[0-9A-Za-z_-]+)?$|^[0-9a-fA-F-]{32,}$|^会话\s*[0-9]+$/

/** 会话主题标题：后端按首问提炼（患者·事项）；编号式旧标题一律显示「新会话」，绝不展示编号。 */
export function sessionTitle(item: AssistantSessionInfo): string {
  const title = (item.title || '').trim()
  return !title || ID_LIKE_TITLE.test(title) ? '新会话' : title
}

/** 历史会话下拉主行：主题标题（选中态也只显示标题，不显示 sessionId 编号）。 */
export function sessionOptionLabel(item: AssistantSessionInfo): string {
  return sessionTitle(item)
}

/** 历史会话下拉副行：更新日期时间 · 消息数。 */
export function sessionOptionSubLabel(item: AssistantSessionInfo): string {
  const parts: string[] = []
  if (item.updatedAt) parts.push(fmtDateTime(item.updatedAt))
  parts.push(`${item.turnCount ?? 0} 条消息`)
  return parts.join(' · ')
}

/** 历史会话按更新时间降序（后端已降序，前端防御性复排；无时间沉底）。 */
export function sortSessionsByUpdatedDesc(
  items: readonly AssistantSessionInfo[],
): AssistantSessionInfo[] {
  return [...items].sort((a, b) => {
    const timeA = a.updatedAt ? Date.parse(a.updatedAt) : Number.NaN
    const timeB = b.updatedAt ? Date.parse(b.updatedAt) : Number.NaN
    const validA = Number.isFinite(timeA)
    const validB = Number.isFinite(timeB)
    if (validA !== validB) return validA ? -1 : 1
    if (validA && timeA !== timeB) return timeB - timeA
    return String(a.sessionId).localeCompare(String(b.sessionId))
  })
}

const TOOL_LABELS: Record<string, string> = {
  navigate: '跳转页面', patient_info: '查询患者信息', patient_emr: '读取病历摘要',
  patient_orders: '查询有效医嘱', patient_diagnostics: '查询检验检查', patient_charges: '查询费用',
  search_rag_knowledge: '检索知识库', nurse_assignment_recommendation: '派工推荐',
  prefill_admission: '预填入院申请', prefill_orders: '预填医嘱',
  prefill_discharge: '出院定位', prefill_qc_return: '预填质控退回',
  'confirm_nurse-assign': '确认派工指派', 'confirm_qc-return': '确认质控退回',
  model_chat: '模型对话',
}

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
  consultation: '问诊', consultations: '问诊', outpatient: '门诊', config: '配置', profile: '个人信息', home: '首页',
}

const PATIENT_CONTEXT_ROUTES = new Set(['/emr', '/orders', '/beds', '/discharge'])

/**
 * 当前会话快照（sessionStorage）：面板跨路由卸载重挂、关闭再打开时同步恢复
 * 会话 id / 消息 / 已选患者，不依赖后端拉取成功。仅存当前会话一份：
 * 新建会话、切换患者时清除，切换历史会话时整体覆盖，
 * 因此不会恢复已结束或已被切换掉的旧会话。
 * 待确认动作（confirmToken 为一次性令牌）不入快照，避免恢复出失效令牌。
 */
export const ASSISTANT_SNAPSHOT_KEY = 'ai-assistant-current'
const ASSISTANT_SESSION_KEY = 'ai-assistant-session'
const ASSISTANT_PATIENT_KEY = 'ai-assistant-patient'
const SNAPSHOT_MAX_TURNS = 100

export interface AssistantSessionSnapshot {
  v: 1
  userId: string
  workspace: string | null
  sessionId: string
  encounterId: string
  turns: AssistantTurn[]
  updatedAt: string
}

function sanitizeSnapshotTurn(raw: unknown): AssistantTurn | null {
  if (!raw || typeof raw !== 'object') return null
  const turn = raw as Record<string, unknown>
  if (turn.role !== 'user' && turn.role !== 'assistant') return null
  if (typeof turn.text !== 'string') return null
  const steps = Array.isArray(turn.steps)
    ? turn.steps.filter((step): step is AssistantStep => Boolean(
      step && typeof step === 'object'
      && typeof (step as AssistantStep).tool === 'string',
    )).map((step) => ({
      tool: step.tool,
      argsSummary: typeof step.argsSummary === 'string' ? step.argsSummary : '',
      resultSummary: typeof step.resultSummary === 'string' ? step.resultSummary : '',
      durationMs: step.durationMs ?? 0,
    }))
    : undefined
  return {
    role: turn.role,
    text: turn.text,
    createdAt: typeof turn.createdAt === 'string' ? turn.createdAt : null,
    ...(steps?.length ? { steps } : {}),
    // 恢复后工具调用明细默认折叠，不沿用离开页面前的展开状态
    cotOpen: false,
    modelName: typeof turn.modelName === 'string' ? turn.modelName : null,
    ...(turn.stopped === true ? { stopped: true } : {}),
  }
}

/**
 * 解析快照并做归属校验：换账号登录（同一标签页 sessionStorage 不清）或
 * 住院/门诊工作站不一致时不恢复，避免串话；返回 null 且不删除，
 * 由调用方决定是否保留给原账号/工作站切回时恢复。
 */
export function parseAssistantSnapshot(
  raw: string | null,
  userId: string | null | undefined,
  workspace: string | null | undefined,
): AssistantSessionSnapshot | null {
  if (!raw) return null
  let parsed: Record<string, unknown>
  try {
    parsed = JSON.parse(raw) as Record<string, unknown>
  } catch {
    return null
  }
  if (!parsed || typeof parsed !== 'object' || parsed.v !== 1) return null
  if (typeof parsed.userId !== 'string' || !parsed.userId) return null
  if (userId && parsed.userId !== userId) return null
  const snapshotWorkspace = typeof parsed.workspace === 'string' ? parsed.workspace : null
  if (snapshotWorkspace && workspace && snapshotWorkspace !== workspace) return null
  const turns = Array.isArray(parsed.turns)
    ? parsed.turns
      .map(sanitizeSnapshotTurn)
      .filter((turn): turn is AssistantTurn => turn !== null)
      .slice(-SNAPSHOT_MAX_TURNS)
    : []
  const sessionId = typeof parsed.sessionId === 'string' ? parsed.sessionId : ''
  if (!sessionId && turns.length === 0) return null
  return {
    v: 1,
    userId: parsed.userId,
    workspace: snapshotWorkspace,
    sessionId,
    encounterId: typeof parsed.encounterId === 'string' ? parsed.encounterId : '',
    turns,
    updatedAt: typeof parsed.updatedAt === 'string' ? parsed.updatedAt : '',
  }
}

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

export function usePersonalAssistant() {
  const auth = useAuthStore()
  const router = useRouter()
  const isOutpatient = computed(() => auth.isOutpatientWorkspace)
  const open = ref(sessionStorage.getItem('ai-assistant-open') === '1')
  const expanded = ref(sessionStorage.getItem('ai-assistant-expanded') === '1')
  const input = ref('')
  const loading = ref(false)
  const turns = ref<AssistantTurn[]>([])
  const bodyRef = ref<HTMLElement | null>(null)
  const sessions = ref<AssistantSessionInfo[]>([])
  const sessionId = ref('')
  const pendingAction = ref<AssistantAction | null>(null)
  const proactiveActions = ref<AssistantAction[]>([])
  const sharedProactiveBriefing = useActiveProactiveBriefing()
  const activeProactiveCard = computed<ActiveProactiveBriefing | null>(() => {
    const card = sharedProactiveBriefing.value
    if (!card) return null
    if (!auth.isAuthenticated || auth.canManageConfig || isOutpatient.value) return null
    if (card.userId !== auth.userId) return null
    return card
  })
  const patients = ref<EmrPatientBox[]>([])
  const panelRef = ref<HTMLElement | null>(null)
  const panelPosition = ref<{ left: number; top: number } | null>(loadStoredPosition())
  const dragging = ref(false)
  const selectedEncounterId = ref(sessionStorage.getItem('ai-assistant-patient') || '')
  const confirming = ref(false)
  const confirmReason = ref('')
  const sessionError = ref('')
  const copiedIndex = ref<number | null>(null)

  let chatSeq = 0
  let patientsLoadSeq = 0
  let dragState: { offsetX: number; offsetY: number; width: number; height: number } | null = null
  let moveHandler: ((event: PointerEvent) => void) | null = null
  let endHandler: ((event: PointerEvent) => void) | null = null
  let resizeHandler: (() => void) | null = null
  let activeStreamController: AbortController | null = null
  let copiedTimer: ReturnType<typeof setTimeout> | null = null
  let proactiveNoticeHandler: ((event: Event) => void) | null = null
  let hydratingCount = 0
  let initialHydrating = false
  let deferredProactiveNotice: ProactiveNoticePayload | null = null
  let persistTimer: ReturnType<typeof setTimeout> | null = null
  // 快照归属不匹配（换账号/换工作站）而未恢复时，禁止空状态覆盖删除原快照；
  // 用户真正开始新对话/切换会话/切换患者后才解除，届时以当前状态覆盖。
  let persistSuppressed = false

  function readSnapshot(): AssistantSessionSnapshot | null {
    try {
      return parseAssistantSnapshot(
        sessionStorage.getItem(ASSISTANT_SNAPSHOT_KEY),
        auth.userId,
        auth.workspace,
      )
    } catch {
      return null
    }
  }

  function applySnapshot(snapshot: AssistantSessionSnapshot) {
    sessionId.value = snapshot.sessionId
    turns.value = snapshot.turns
    if (!isOutpatient.value) {
      selectedEncounterId.value = snapshot.encounterId
      if (snapshot.encounterId) {
        sessionStorage.setItem(ASSISTANT_PATIENT_KEY, snapshot.encounterId)
      } else {
        sessionStorage.removeItem(ASSISTANT_PATIENT_KEY)
      }
    }
  }

  /** 同步落盘当前会话；无会话且无消息时清除快照与旧版 session 键（已结束会话不恢复）。 */
  function persistCurrentSnapshot() {
    if (persistTimer) {
      clearTimeout(persistTimer)
      persistTimer = null
    }
    if (persistSuppressed) return
    // 登出竞态下 auth 已清空时不覆盖原快照（归属校验会阻止其他账号恢复它）
    if (!auth.userId) return
    try {
      if (!sessionId.value && turns.value.length === 0) {
        sessionStorage.removeItem(ASSISTANT_SNAPSHOT_KEY)
        sessionStorage.removeItem(ASSISTANT_SESSION_KEY)
        return
      }
      const build = (maxTurns: number) => JSON.stringify({
        v: 1,
        userId: auth.userId || '',
        workspace: auth.workspace ?? null,
        sessionId: sessionId.value,
        encounterId: isOutpatient.value ? '' : selectedEncounterId.value,
        turns: turns.value.slice(-maxTurns)
          .map((turn) => sanitizeSnapshotTurn(turn))
          .filter((turn): turn is AssistantTurn => turn !== null),
        updatedAt: new Date().toISOString(),
      } satisfies AssistantSessionSnapshot)
      try {
        sessionStorage.setItem(ASSISTANT_SNAPSHOT_KEY, build(SNAPSHOT_MAX_TURNS))
      } catch {
        // 配额不足时只保留最近 20 条重试，仍失败则放弃持久化、不影响对话本身
        sessionStorage.setItem(ASSISTANT_SNAPSHOT_KEY, build(20))
      }
      if (sessionId.value) {
        sessionStorage.setItem(ASSISTANT_SESSION_KEY, sessionId.value)
      } else {
        sessionStorage.removeItem(ASSISTANT_SESSION_KEY)
      }
    } catch {
      // 存储不可用时静默降级为仅内存会话
    }
  }

  function schedulePersist() {
    if (persistTimer) clearTimeout(persistTimer)
    // 流式逐 token 更新时防抖合并写，避免每 token 序列化整段历史
    persistTimer = setTimeout(() => {
      persistTimer = null
      persistCurrentSnapshot()
    }, 250)
  }

  // 挂载即同步恢复当前会话（消息 + 已选患者），面板关闭状态下重挂也不丢；
  // 打开面板时直接呈现，不再等后端拉取。归属不匹配的快照保留但不恢复。
  const initialSnapshotRaw = (() => {
    try {
      return sessionStorage.getItem(ASSISTANT_SNAPSHOT_KEY)
    } catch {
      return null
    }
  })()
  const initialSnapshot = parseAssistantSnapshot(initialSnapshotRaw, auth.userId, auth.workspace)
  if (initialSnapshot) {
    applySnapshot(initialSnapshot)
  } else if (initialSnapshotRaw) {
    persistSuppressed = true
  }

  watch([turns, sessionId], schedulePersist, { deep: true })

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
  const filteredSessions = computed(() => {
    const filtered = sessions.value.filter((item) => (
      selectedEncounterId.value
        ? String(item.encounterId ?? '') === selectedEncounterId.value
        : !item.encounterId
    ))
    // 当前会话必须在选项内，否则下拉选中态会把 sessionId 编号当文案显示；
    // 列表尚未刷新到当前会话时，用首条提问临时派生标题占位，刷新后自动换成后端主题标题。
    if (sessionId.value && !filtered.some((item) => item.sessionId === sessionId.value)) {
      const known = sessions.value.find((item) => item.sessionId === sessionId.value)
      const firstUser = turns.value.find((turn) => turn.role === 'user')?.text?.trim()
      filtered.unshift(known ?? {
        sessionId: sessionId.value,
        title: firstUser ? firstUser.slice(0, 16) : '新会话',
        turnCount: turns.value.filter((turn) => turn.role === 'user').length,
        encounterId: selectedEncounterId.value || null,
        updatedAt: null,
      })
    }
    return sortSessionsByUpdatedDesc(filtered)
  })
  const lastAssistantIndex = computed(() => {
    for (let i = turns.value.length - 1; i >= 0; i -= 1) {
      if (turns.value[i].role === 'assistant') return i
    }
    return -1
  })
  const hasUserTurn = computed(() => turns.value.some((t) => t.role === 'user'))
  const patientHint = computed(() => {
    if (isOutpatient.value) {
      return '当前为门诊医生工作站，可查询诊疗规范、过敏交叉反应或跳转门诊相关页面；不读取住院患者上下文。'
    }
    if (selectedPatient.value) {
      const name = selectedPatient.value.patientName || '患者'
      return `已选择患者 ${name}（${selectedPatient.value.inpatientNo}），可直接提问该患者的患者信息、病历摘要、有效医嘱或检验检查结果。`
    }
    return '可先在上方选择患者，再查询患者信息、病历摘要、有效医嘱、检验检查结果；也可直接问：青霉素过敏能用头孢吗？ / 新任务派给谁？'
  })
  const quickPrompts = computed(() => (
    isOutpatient.value
      ? [
          '查青霉素与头孢交叉过敏规范',
          '打开门诊医生站',
          '打开医生问病',
        ]
      : [
          '查看患者信息',
          '读取病历摘要',
          '查看当前有效医嘱',
          '查看检验检查结果',
          '患者住在哪个床位',
          '青霉素过敏能用头孢吗',
        ]
  ))

  function toolLabel(tool: string) { return TOOL_LABELS[tool] || '处理中' }
  function argsLabel(summary: string) {
    return sanitizeDisplayText(summary).split('，').map((part) => {
      const [key, ...rest] = part.split('=')
      const value = rest.join('=')
      return `${ARG_LABELS[key] || key}=${ARG_VALUE_LABELS[value] || value}`
    }).join('，')
  }
  function cotSeconds(turn: AssistantTurn) {
    return formatDurationSeconds((turn.steps || []).reduce((sum, s) => sum + (Number(s.durationMs) || 0), 0))
  }
  function stepSeconds(step: AssistantStep) {
    return formatDurationSeconds(step.durationMs)
  }
  function toggleCot(turn: AssistantTurn) { turn.cotOpen = !turn.cotOpen }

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

  function resetPanelPosition() {
    panelPosition.value = null
    sessionStorage.removeItem('ai-assistant-position')
  }

  function abortActiveStream() {
    if (activeStreamController) {
      activeStreamController.abort()
      activeStreamController = null
    }
  }

  function stopGeneration() {
    activeStreamController?.abort()
  }

  function clearSessionError() {
    sessionError.value = ''
  }

  function dismissPendingAction() {
    pendingAction.value = null
    proactiveActions.value = []
  }

  async function scrollBottom() {
    await nextTick()
    if (bodyRef.value) bodyRef.value.scrollTop = bodyRef.value.scrollHeight
  }

  async function loadPatients() {
    if (isOutpatient.value) {
      patientsLoadSeq += 1
      patients.value = []
      selectedEncounterId.value = ''
      sessionStorage.removeItem('ai-assistant-patient')
      return
    }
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
      // 已选患者不在可访问列表（出院/转科等）：同步清掉快照里的患者，避免下次挂载反复恢复失效患者
      selectedEncounterId.value = ''
      sessionStorage.removeItem('ai-assistant-patient')
      persistCurrentSnapshot()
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

  async function loadSessions() {
    try {
      sessions.value = await fetchAssistantSessions()
      sessionError.value = ''
    } catch (err) {
      sessions.value = []
      sessionError.value = toUserErrorMessage(err, '历史会话加载失败，请稍后重试')
    }
  }

  async function switchSession(id: string) {
    persistSuppressed = false
    hydratingCount += 1
    try {
      abortActiveStream()
      const seq = ++chatSeq
      loading.value = false
      sessionId.value = id
      turns.value = []
      pendingAction.value = null
      proactiveActions.value = []
      sessionError.value = ''
      // 立即以新会话覆盖快照：切换后跨页/关闭再打开恢复的是切到的会话，
      // 不会复活切换前的旧会话；拉取失败时快照为该 id + 空消息，打开时可重试拉取
      persistCurrentSnapshot()
      if (!id) return
      try {
        const result = await openAssistantSession(id)
        if (seq !== chatSeq || id !== sessionId.value) return
        turns.value = Array.isArray(result.history) ? result.history : []
        sessionError.value = ''
        persistCurrentSnapshot()
        await scrollBottom()
      } catch (err) {
        if (seq !== chatSeq || id !== sessionId.value) return
        sessionError.value = toUserErrorMessage(err, '切换会话失败，请稍后重试')
      }
    } finally {
      hydratingCount = Math.max(0, hydratingCount - 1)
    }
  }

  function newSession() {
    persistSuppressed = false
    abortActiveStream()
    chatSeq += 1
    loading.value = false
    sessionId.value = ''
    turns.value = []
    pendingAction.value = null
    proactiveActions.value = []
    sessionError.value = ''
    // 新建即结束当前会话：同步清除快照，关闭再打开/跨页重挂不会恢复已结束会话
    persistCurrentSnapshot()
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
    abortActiveStream()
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

  /**
   * 打开面板时补恢复：正常路径挂载时已同步恢复快照，这里只处理
   * ① 快照在本实例挂载后才被写入（另一实例/路由重挂竞态）；
   * ② 旧版本只存了 session id、没有消息快照，需向后端拉取；
   * ③ 已有 session id 但消息为空（上次切换拉取失败），重试拉取。
   * 已新建会话（快照已清）时三者皆不命中，保持空白新会话。
   */
  function restoreOnOpen() {
    if (loading.value || hydratingCount > 0) return
    if (turns.value.length === 0 && !sessionId.value) {
      const snapshot = readSnapshot()
      if (snapshot) {
        persistSuppressed = false
        applySnapshot(snapshot)
        if (snapshot.sessionId && snapshot.turns.length === 0) {
          void switchSession(snapshot.sessionId)
        }
        return
      }
      // 快照归属不匹配时旧版 session 键大概率同属原账号，不恢复以免串话
      if (persistSuppressed) return
      const legacySessionId = sessionStorage.getItem(ASSISTANT_SESSION_KEY) || ''
      if (legacySessionId) void switchSession(legacySessionId)
      return
    }
    if (sessionId.value && turns.value.length === 0) {
      void switchSession(sessionId.value)
    }
  }

  function toggleOpen() {
    open.value = !open.value
    sessionStorage.setItem('ai-assistant-open', open.value ? '1' : '0')
    if (open.value) {
      restoreOnOpen()
      void loadPatients()
      void loadSessions()
      void scrollBottom()
    } else {
      // 关闭即落盘，跨路由卸载重挂后打开仍是同一会话
      persistCurrentSnapshot()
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

  function collapseExpandedAfterNavigation() {
    if (open.value && expanded.value) {
      expanded.value = false
      sessionStorage.setItem('ai-assistant-expanded', '0')
    }
  }

  async function confirmInChat() {
    const actionAtStart = pendingAction.value
    if (!actionAtStart?.confirmToken || confirming.value) return
    const contextSeq = chatSeq
    const isEmrDraft = actionAtStart.payload?.form === 'emr-draft'
    confirming.value = true
    try {
      const result = await confirmAssistantAction(
        actionAtStart.confirmToken,
        confirmReason.value.trim() || undefined,
      )
      if (contextSeq !== chatSeq) return
      turns.value.push({ role: 'assistant', text: sanitizeDisplayText(result.message), createdAt: new Date().toISOString() })
      const tokenInvalid = result.message.includes('已失效') || result.message.includes('已确认过')
      const retryableDraftFailure = isEmrDraft && !result.ok && !tokenInvalid
      if (result.ok && result.navigateTo) {
        pendingAction.value = {
          type: 'navigate',
          navigateTo: result.navigateTo,
          label: result.actionLabel || '打开刚创建的病历草稿',
          payload: {},
        }
        confirmReason.value = ''
      } else if (retryableDraftFailure) {
        // emr-draft 业务失败：保留确认卡与医生已编辑草稿，便于修正后直接重试
      } else {
        // 成功或令牌失效/已确认过（或非草稿动作）时移除卡片
        pendingAction.value = null
        confirmReason.value = ''
      }
    } catch (err) {
      if (contextSeq !== chatSeq) return
      const fallback = isEmrDraft ? '确认失败，请检查草稿内容后重试。' : '确认失败，请跳转页面处理。'
      turns.value.push({ role: 'assistant', text: toUserErrorMessage(err, fallback), createdAt: new Date().toISOString() })
    } finally {
      confirming.value = false
      if (contextSeq === chatSeq) persistCurrentSnapshot()
      await scrollBottom()
    }
  }

  async function navigateFromAction(action: AssistantAction) {
    const rawTarget = action.navigateTo
    const actionEncounterId = isOutpatient.value
      ? ''
      : (action.payload?.encounterId || selectedEncounterId.value)
    const target = isOutpatient.value
      ? rawTarget
      : withPatientContextQuery(rawTarget, actionEncounterId)
    setPendingAiPrefill(action)
    pendingAction.value = null
    proactiveActions.value = []
    const currentRoute = router.currentRoute.value
    const currentFullPath = currentRoute.fullPath || currentRoute.path
    if (currentFullPath === target) {
      window.dispatchEvent(new CustomEvent('ai-prefill'))
    } else {
      const currentPath = currentRoute.path || currentFullPath.split('?')[0]
      const targetPath = target.split('?')[0].split('#')[0]
      await router.push(target)
      if (currentPath === targetPath) {
        window.dispatchEvent(new CustomEvent('ai-prefill'))
      }
    }
    collapseExpandedAfterNavigation()
  }

  async function runAction(customAction?: AssistantAction | Event) {
    const action = (customAction && 'navigateTo' in customAction)
      ? customAction
      : pendingAction.value
    if (!action) return
    await navigateFromAction(action)
  }

  /** 逐项消费共享紧急播报入口：仅移除当前点击项，剩余未处理卡片在路由切换后仍保留。 */
  async function runProactiveAction(action: AssistantAction) {
    if (!action) return
    consumeProactiveAction(action.navigateTo)
    await navigateFromAction(action)
  }

  function dismissProactiveCard() {
    clearActiveProactiveBriefing()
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

  function copyReply(text: string, index: number) {
    const safeText = sanitizeDisplayText(text)
    try {
      if (typeof navigator !== 'undefined' && typeof navigator.clipboard?.writeText === 'function') {
        void Promise.resolve(navigator.clipboard.writeText(safeText)).catch(() => undefined)
      }
    } catch {
      // 无剪贴板环境安全降级
    }
    copiedIndex.value = index
    if (copiedTimer) clearTimeout(copiedTimer)
    copiedTimer = setTimeout(() => {
      if (copiedIndex.value === index) copiedIndex.value = null
      copiedTimer = null
    }, 1800)
  }

  function regenerateLast() {
    if (loading.value) return
    let lastUserIndex = -1
    for (let i = turns.value.length - 1; i >= 0; i -= 1) {
      if (turns.value[i].role === 'user') {
        lastUserIndex = i
        break
      }
    }
    if (lastUserIndex < 0) return
    const lastUserText = turns.value[lastUserIndex].text
    turns.value.splice(lastUserIndex)
    pendingAction.value = null
    void send(lastUserText)
  }

  async function send(directMessage?: string | Event) {
    const message = (typeof directMessage === 'string' ? directMessage : input.value).trim()
    if (!message || loading.value) return
    persistSuppressed = false
    const contextSeq = chatSeq
    const requestEncounterId = isOutpatient.value ? '' : selectedEncounterId.value
    let expectedEncounterId = requestEncounterId
    input.value = ''
    pendingAction.value = null
    proactiveActions.value = []
    confirmReason.value = ''
    turns.value.push({ role: 'user', text: message, createdAt: new Date().toISOString() })
    loading.value = true
    const controller = new AbortController()
    activeStreamController = controller
    void scrollBottom()
    try {
      const rawWard = auth.wardIds?.[0] || ''
      const wardId = isOutpatient.value ? undefined : (/^\d+$/.test(rawWard) ? rawWard : undefined)
      if (contextSeq !== chatSeq) return
      // 流式：先放一个进行中的助手气泡，步骤与回答增量实时填充（必须为响应式对象，直接改属性才能触发视图更新）
      const liveTurn = reactive<AssistantTurn>({ role: 'assistant', text: '', steps: [], cotOpen: true, createdAt: new Date().toISOString() })
      turns.value.push(liveTurn)
      let result: AssistantChatReply | null = null
      await streamAssistantChat({
        message,
        wardId,
        sessionId: sessionId.value || undefined,
        encounterId: isOutpatient.value ? undefined : (requestEncounterId || undefined),
      }, (event, data) => {
        if (contextSeq !== chatSeq) return
        const payload = data as { step?: AssistantStep; delta?: string }
        if (event === 'step' && payload.step) {
          liveTurn.steps = [...(liveTurn.steps || []), payload.step]
          void scrollBottom()
        } else if (event === 'token' && payload.delta) {
          liveTurn.text += payload.delta
          void scrollBottom()
        } else if (event === 'done') {
          result = data as AssistantChatReply
        } else if (event === 'error') {
          throw new Error('智能助手响应异常，请稍后重试')
        }
      }, { signal: controller.signal })
      if (contextSeq !== chatSeq || expectedEncounterId !== selectedEncounterId.value) return
      if (!result) throw new Error('智能助手响应异常，请稍后重试')
      const finalResult: AssistantChatReply = result
      sessionId.value = finalResult.sessionId
      sessionStorage.setItem('ai-assistant-session', finalResult.sessionId)
      void loadSessions()
      pendingAction.value = finalResult.action ?? null
      if (finalResult.action?.payload?.form === 'emr-draft') {
        confirmReason.value = finalResult.action.payload.draftContent || ''
      }
      const replyEncounterId = !isOutpatient.value && finalResult.encounterId
        ? String(finalResult.encounterId) : ''
      if (replyEncounterId && replyEncounterId !== selectedEncounterId.value
          && patients.value.some((item) => item.encounterId === replyEncounterId)) {
        selectedEncounterId.value = replyEncounterId
        expectedEncounterId = replyEncounterId
        sessionStorage.setItem('ai-assistant-patient', replyEncounterId)
      }
      if (finalResult.navigateTo) {
        if (finalResult.action?.type === 'prefill') {
          setPendingAiPrefill(finalResult.action)
          pendingAction.value = null
        }
        const target = isOutpatient.value
          ? finalResult.navigateTo
          : withPatientContextQuery(finalResult.navigateTo, selectedEncounterId.value)
        await router.push(target)
        collapseExpandedAfterNavigation()
      }
      turns.value = finalResult.history.length
        ? finalResult.history
        : [...turns.value.slice(0, -1), { role: 'assistant', text: finalResult.reply, createdAt: new Date().toISOString() }]
      const lastAssistant = [...turns.value].reverse().find((t) => t.role === 'assistant')
      if (lastAssistant) {
        if (finalResult.steps?.length) lastAssistant.steps = finalResult.steps
        if (finalResult.modelName) lastAssistant.modelName = finalResult.modelName
      }
    } catch (err) {
      const aborted = controller.signal.aborted
        || (!!err && typeof err === 'object' && (err as { name?: string }).name === 'AbortError')
      if (aborted) {
        if (contextSeq !== chatSeq || expectedEncounterId !== selectedEncounterId.value) return
        const last = turns.value[turns.value.length - 1]
        if (last?.role === 'assistant') {
          // 保留已收到的 text / steps，仅标记停止，不写错误文案
          last.stopped = true
        }
      } else {
        if (contextSeq !== chatSeq || expectedEncounterId !== selectedEncounterId.value) return
        const last = turns.value[turns.value.length - 1]
        if (last?.role === 'assistant' && !last.text && !last.steps?.length) {
          last.text = '助手暂时不可用，请稍后重试。'
        } else {
          turns.value.push({ role: 'assistant', text: '助手暂时不可用，请稍后重试。', createdAt: new Date().toISOString() })
        }
      }
    } finally {
      if (activeStreamController === controller) activeStreamController = null
      if (contextSeq === chatSeq) {
        // 成功/停止/失败都落盘：未建会话的提问与已停止的半截回答跨页也不丢
        persistCurrentSnapshot()
      }
      if (contextSeq === chatSeq && expectedEncounterId === selectedEncounterId.value) {
        loading.value = false
        await scrollBottom()
      }
    }
  }

  function canApplyProactiveNotice(payload: ProactiveNoticePayload | null | undefined): boolean {
    if (!payload) return false
    return Boolean(
      auth.isAuthenticated
      && !auth.canManageConfig
      && !isOutpatient.value
      && !loading.value
      && !confirming.value
      && !pendingAction.value?.confirmToken
      && !(payload.userId && auth.userId !== payload.userId),
    )
  }

  function applyProactiveNotice(payload: ProactiveNoticePayload): boolean {
    if (!canApplyProactiveNotice(payload) || hydratingCount > 0) return false
    const wasClosed = !open.value
    open.value = true
    sessionStorage.setItem('ai-assistant-open', '1')
    if (wasClosed) {
      void loadPatients()
      void loadSessions()
    }
    // 播报与入口写入跨路由共享卡片，不混入会被历史会话覆盖/整体清空的局部 turns/pendingAction
    setActiveProactiveBriefing(payload)
    void scrollBottom()
    return true
  }

  onMounted(async () => {
    if (typeof window !== 'undefined' && typeof window.addEventListener === 'function') {
      resizeHandler = () => clampPositionToViewport()
      window.addEventListener('resize', resizeHandler)
      proactiveNoticeHandler = (event: Event) => {
        const custom = event as CustomEvent<ProactiveNoticeEventDetail>
        const detail = custom?.detail
        const payload = detail?.payload
        if (!detail || !payload) return
        if (!canApplyProactiveNotice(payload)) {
          detail.accepted = false
          return
        }
        if (hydratingCount > 0) {
          // 初始历史会话恢复期间暂存，恢复结束后自动补发；用户手动切换会话期间仍直接拒绝，避免覆盖刚切的历史
          if (initialHydrating) {
            deferredProactiveNotice = payload
          }
          detail.accepted = false
          return
        }
        detail.accepted = applyProactiveNotice(payload)
      }
      window.addEventListener(PROACTIVE_NOTICE_EVENT, proactiveNoticeHandler)
    }
    const openAtMount = open.value
    const savedSession = sessionStorage.getItem('ai-assistant-session') || ''
    // 快照已在 setup 同步恢复消息时不再向后端拉取（避免覆盖本地未同步的停止/确认消息）；
    // 仅旧版本只有 session id、或快照消息为空时才走后端恢复
    const snapshotAlreadyRestored = Boolean(savedSession)
      && sessionId.value === savedSession
      && turns.value.length > 0
    const shouldHydrateSaved = openAtMount && Boolean(savedSession)
      && !snapshotAlreadyRestored && !persistSuppressed
    initialHydrating = shouldHydrateSaved
    if (shouldHydrateSaved) {
      hydratingCount += 1
    }
    try {
      await loadPatients()
      // 仅按挂载时的初始开关决定是否向后端恢复历史会话；中途主动播报打开面板不得触发 switchSession 覆盖播报。
      // 面板关闭时挂载不拉取，消息已由快照恢复，旧版数据在打开面板时补拉（restoreOnOpen）。
      if (openAtMount) {
        await loadSessions()
        if (shouldHydrateSaved) await switchSession(savedSession)
      }
    } finally {
      if (shouldHydrateSaved) {
        hydratingCount = Math.max(0, hydratingCount - 1)
      }
      initialHydrating = false
      if (hydratingCount === 0 && deferredProactiveNotice) {
        const notice = deferredProactiveNotice
        deferredProactiveNotice = null
        if (applyProactiveNotice(notice)) {
          markProactiveNoticeSeen(notice.userId, notice.fingerprint)
        }
      }
    }
  })

  onBeforeUnmount(() => {
    // 跨路由卸载前 flush 防抖中的快照写，重挂载后恢复同一会话
    persistCurrentSnapshot()
    abortActiveStream()
    stopDragging()
    if (copiedTimer) {
      clearTimeout(copiedTimer)
      copiedTimer = null
    }
    if (typeof window !== 'undefined' && typeof window.removeEventListener === 'function') {
      if (resizeHandler) window.removeEventListener('resize', resizeHandler)
      if (proactiveNoticeHandler) window.removeEventListener(PROACTIVE_NOTICE_EVENT, proactiveNoticeHandler)
    }
    resizeHandler = null
    proactiveNoticeHandler = null
    deferredProactiveNotice = null
    initialHydrating = false
  })

  return {
    auth,
    open,
    expanded,
    input,
    loading,
    turns,
    bodyRef,
    sessions,
    sessionId,
    pendingAction,
    proactiveActions,
    activeProactiveCard,
    patients,
    selectedEncounterId,
    panelRef,
    panelPosition,
    dragging,
    panelStyle,
    isOutpatient,
    selectedPatient,
    filteredSessions,
    sessionOptionLabel,
    sessionOptionSubLabel,
    sessionTitle,
    lastAssistantIndex,
    hasUserTurn,
    patientHint,
    quickPrompts,
    confirming,
    confirmReason,
    sessionError,
    copiedIndex,
    loadPatients,
    onPatientChange,
    onPatientDropdownVisible,
    patientOptionLabel,
    toggleOpen,
    toggleExpanded,
    onDragStart,
    resetPanelPosition,
    newSession,
    switchSession,
    loadSessions,
    send,
    sendPrompt,
    confirmInChat,
    runAction,
    runProactiveAction,
    dismissProactiveCard,
    toggleCot,
    toolLabel,
    argsLabel,
    cotSeconds,
    stepSeconds,
    onInputKeydown,
    stopGeneration,
    copyReply,
    regenerateLast,
    clearSessionError,
    dismissPendingAction,
  }
}

export function useAssistantProfile() {
  const auth = useAuthStore()
  const profile = ref<UserProfile | null>(null)
  const memories = ref<string[]>([])
  const audits = ref<import('../api/assistant').AssistantAuditEntry[]>([])
  const loading = ref(false)
  const editingIndex = ref(-1)
  const editingText = ref('')

  const roleDisplay = computed(() => {
    const activeRoles = profile.value?.roles?.length ? profile.value.roles : auth.roles
    if (!activeRoles.length) return '未分配角色'
    return activeRoles.map((role) => labelOf(role)).join(' / ')
  })

  const displayName = computed(() => profile.value?.displayName || auth.username || '未登录')

  const accountStatusLabel = computed(() => {
    const status = (profile.value?.accountStatus || '').toUpperCase()
    if (status === 'ENABLED' || status === 'ACTIVE') return '在职 · 正常启用'
    if (status === 'DISABLED' || status === 'INACTIVE') return '已停用'
    return ''
  })

  const staffCategoryLabel = computed(() => {
    const type = (profile.value?.staffType || '').toUpperCase()
    switch (type) {
      case 'NURSE':
        return '护理人员'
      case 'DOCTOR':
        return '临床医师'
      case 'ADMIN':
        return '系统管理'
      case 'QC':
        return '医疗质控'
      case 'PHARMACIST':
        return '药学人员'
      default:
        return '医务人员'
    }
  })

  const practiceTypeLabel = computed(() => {
    const nurseType = (profile.value?.nurseType || '').toUpperCase()
    if (nurseType === 'INPATIENT') return '住院护士'
    if (nurseType === 'BOTH') return '门急诊与住院通用'
    if (nurseType === 'OUTPATIENT') return '门诊护士'
    if (profile.value?.staffType === 'DOCTOR') {
      if (profile.value.outpatientEnabled === true) return '门诊 / 住院双轨出诊'
      if (profile.value.outpatientEnabled === false) return '住院临床执业'
    }
    return ''
  })

  const departmentDisplay = computed(() => {
    const name = profile.value?.departmentName
    const code = profile.value?.departmentCode
    const id = profile.value?.departmentId || auth.departmentId
    if (name && code) return `${name}（${code}）`
    if (name) return name
    if (id) return `科室编号 ${id}`
    return ''
  })

  const wardScopeLabel = computed(() => {
    const scope = profile.value?.wardScopeType
    if (scope === 'ALL') return '全院病区'
    if (scope === 'SCOPED') return '指定管辖病区'
    if (scope === 'DEPARTMENT') return '科室关联病区'
    return ''
  })

  const capabilityTags = computed(() => {
    const roles = new Set(profile.value?.roles?.length ? profile.value.roles : auth.roles)
    const tags: string[] = []
    if (roles.has('HEAD_NURSE')) {
      tags.push('入院接收与排床', '护理派工调度')
    }
    if (roles.has('NURSE') || roles.has('HEAD_NURSE')) {
      tags.push('医嘱校对与执行', '护理记录与交接班')
    }
    if (roles.has('CHIEF')) {
      tags.push('病历终审归档', '超限加床审批')
    }
    if (roles.has('ATTENDING')) {
      tags.push('病历审签与医嘱开立')
    }
    if (roles.has('RESIDENT')) {
      tags.push('临床问病与病历起草')
    }
    if (roles.has('DOCTOR')) {
      tags.push('门急诊 / 临床诊疗')
    }
    if (roles.has('QC_OFFICER')) {
      tags.push('全院病历质控与退回')
    }
    if (roles.has('ADMIN')) {
      tags.push('院区配置与系统管理')
    }
    if (roles.has('EXAM_DOCTOR')) {
      tags.push('检查检验协同')
    }
    if (roles.has('PHARMACIST')) {
      tags.push('用药审核协同')
    }
    return [...new Set(tags)]
  })

  async function reload() {
    loading.value = true
    const [profileResult, memoryResult, auditResult] = await Promise.allSettled([
      fetchCurrentUserProfile(),
      fetchAssistantMemories(),
      fetchAssistantAudits(30),
    ])
    if (profileResult.status === 'fulfilled') profile.value = profileResult.value
    if (memoryResult.status === 'fulfilled') memories.value = memoryResult.value
    else ElMessage.error('记忆加载失败')
    if (auditResult.status === 'fulfilled') audits.value = auditResult.value
    else ElMessage.error('审计记录加载失败')
    loading.value = false
  }

  function startEdit(index: number) {
    editingIndex.value = index
    editingText.value = memories.value[index]
  }

  async function saveEdit(index: number) {
    const oldEntry = memories.value[index]
    const newEntry = editingText.value.trim()
    if (!newEntry || newEntry === oldEntry) {
      editingIndex.value = -1
      return
    }
    try {
      const ok = await updateAssistantMemory(oldEntry, newEntry)
      if (!ok) {
        ElMessage.warning('该记忆已被修改，正在刷新')
        await reload()
        return
      }
      memories.value[index] = newEntry
      editingIndex.value = -1
      ElMessage.success('记忆已更新')
    } catch (err) {
      ElMessage.error(toUserErrorMessage(err, '更新失败'))
    }
  }

  async function removeMemory(index: number) {
    const entry = memories.value[index]
    try {
      await ElMessageBox.confirm('删除后助手将不再使用这条记忆，确认删除？', '删除记忆', { type: 'warning' })
    } catch {
      return
    }
    try {
      const ok = await deleteAssistantMemory(entry)
      if (!ok) {
        ElMessage.warning('该记忆不存在，正在刷新')
        await reload()
        return
      }
      memories.value.splice(index, 1)
      ElMessage.success('记忆已删除')
    } catch (err) {
      ElMessage.error(toUserErrorMessage(err, '删除失败'))
    }
  }

  function formatTime(value?: string) {
    if (!value) return ''
    const date = new Date(value.endsWith('Z') || value.includes('+') ? value : `${value}Z`)
    return Number.isNaN(date.getTime()) ? value : date.toLocaleString('zh-CN', { hour12: false })
  }

  onMounted(reload)

  return {
    auth,
    profile,
    TOOL_LABELS,
    memories,
    audits,
    loading,
    editingIndex,
    editingText,
    roleDisplay,
    displayName,
    accountStatusLabel,
    staffCategoryLabel,
    practiceTypeLabel,
    departmentDisplay,
    wardScopeLabel,
    capabilityTags,
    reload,
    startEdit,
    saveEdit,
    removeMemory,
    formatTime,
  }
}
