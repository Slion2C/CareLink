import { fetchApplications, type AdmissionApplication } from '../api/admissions'
import type { AssistantAction } from '../api/assistant'
import type { CriticalValueAlert } from '../api/clinicalSafety'
import { fetchNursingTasks, type ExecutionTask } from '../api/nursing'
import { fetchOrders, type Order } from '../api/orders'
import type { RoleCode, WorkstationMode } from '../types/api'
import { fmtDateTime, labelOf } from '../utils/labels'
import {
  clearActiveProactiveBriefing,
  clearActiveProactiveBriefingForUser,
  clearProactiveNoticeSeenForUser,
  consumeProactiveAction,
  hasSeenProactiveNotice,
  markProactiveNoticeSeen,
  resetAllProactiveNoticeState,
  resetProactiveNoticeSeen,
  setActiveProactiveBriefing,
  useActiveProactiveBriefing,
  type ActiveProactiveBriefing,
  type ProactiveNoticePayload,
  type ProactiveRoleKind,
} from './proactiveNoticeState'
import { rolePermissions } from './useRolePermissions'
import { qcDueState, qcGateStatus, sortQcRows, type QcRow } from './useQualityControl'

export const PROACTIVE_NOTICE_EVENT = 'carelink:ai-proactive-notice'
const MAX_ITEMS_PER_SECTION = 5

export {
  clearActiveProactiveBriefing,
  clearActiveProactiveBriefingForUser,
  clearProactiveNoticeSeenForUser,
  consumeProactiveAction,
  hasSeenProactiveNotice,
  markProactiveNoticeSeen,
  resetAllProactiveNoticeState,
  resetProactiveNoticeSeen,
  setActiveProactiveBriefing,
  useActiveProactiveBriefing,
  type ActiveProactiveBriefing,
  type ProactiveNoticePayload,
  type ProactiveRoleKind,
}

export interface ProactiveUrgentInput {
  userId?: string | null
  roles: readonly RoleCode[]
  workspace?: WorkstationMode | null
  criticalAlerts?: readonly CriticalValueAlert[]
  submittedApplications?: readonly AdmissionApplication[]
  emptyBedCount?: number
  nursingTasks?: readonly ExecutionTask[]
  pendingVerifyOrders?: readonly Order[]
  qcRows?: readonly QcRow[]
  now?: Date | number
}

export interface ProactiveNoticeEventDetail {
  payload: ProactiveNoticePayload
  accepted?: boolean
}

export function resolveProactiveRoleKind(
  roles: readonly RoleCode[],
  workspace?: WorkstationMode | null,
): ProactiveRoleKind {
  if (workspace === 'OUTPATIENT') return null
  if (roles.includes('ADMIN')) return null
  if (roles.includes('CHIEF')) return 'CHIEF'
  if (roles.includes('ATTENDING')) return 'ATTENDING'
  if (roles.includes('RESIDENT')) return 'RESIDENT'
  if (roles.includes('HEAD_NURSE')) return 'HEAD_NURSE'
  if (roles.includes('NURSE')) return 'NURSE'
  if (roles.includes('QC_OFFICER')) return 'QC_OFFICER'
  return null
}

function resolveNowMs(now?: Date | number): number {
  if (now instanceof Date) return now.getTime()
  if (typeof now === 'number' && Number.isFinite(now)) return now
  return Date.now()
}

function shortTime(value?: string | null): string {
  if (!value) return '—'
  const formatted = fmtDateTime(value)
  return formatted || value
}

function isUrgentAdmission(app: AdmissionApplication): boolean {
  const priority = String(app.priority ?? '').toUpperCase()
  const source = String(app.sourceType ?? '').toUpperCase()
  return priority === 'EMERGENCY' || priority === 'URGENT' || source === 'EMERGENCY' || Boolean(app.greenChannel)
}

function isOverdueTask(task: ExecutionTask, nowMs: number): boolean {
  if (!['PENDING', 'ASSIGNED', 'IN_PROGRESS'].includes(String(task.status ?? '').toUpperCase())) {
    return false
  }
  if (!task.plannedAt) return false
  const planned = Date.parse(task.plannedAt)
  return Number.isFinite(planned) && planned < nowMs
}

/**
 * 危急值统一排序，与后端 CriticalValueService.queueComparator 同一规则（后端为准）：
 * 已升级/超时未签收优先 → 签收截止升序（无截止沉底）→ 上报时间升序 → 编号。
 * 队列页直接使用后端顺序；播报在此先全量排序再截取展示条数。
 */
export function sortCriticalAlerts(
  alerts: readonly CriticalValueAlert[],
  nowMs: number = Date.now(),
): CriticalValueAlert[] {
  const tierOf = (item: CriticalValueAlert): number => {
    const deadline = Date.parse(item.deadlineAt || '')
    const overdue = Number.isFinite(deadline) && deadline < nowMs
    return item.escalated || overdue ? 0 : 1
  }
  const timeOf = (value?: string | null): number => {
    const parsed = Date.parse(value || '')
    return Number.isFinite(parsed) ? parsed : Number.POSITIVE_INFINITY
  }
  return [...alerts]
    .filter((item) => item.status === 'UNACKED')
    .sort((a, b) => {
      const tierDiff = tierOf(a) - tierOf(b)
      if (tierDiff !== 0) return tierDiff
      const deadlineDiff = timeOf(a.deadlineAt) - timeOf(b.deadlineAt)
      if (Number.isFinite(deadlineDiff) && deadlineDiff !== 0) return deadlineDiff
      const reportedDiff = timeOf(a.reportedAt) - timeOf(b.reportedAt)
      if (Number.isFinite(reportedDiff) && reportedDiff !== 0) return reportedDiff
      return String(a.alertId).localeCompare(String(b.alertId), undefined, { numeric: true })
    })
}

/** 入院申请紧急度分级，与后端 AdmissionApplicationService.list 的 SQL 排序同一规则。 */
function admissionUrgencyTier(app: AdmissionApplication): number {
  const priority = String(app.priority ?? '').toUpperCase()
  const source = String(app.sourceType ?? '').toUpperCase()
  if (app.greenChannel) return 0
  if (priority === 'EMERGENCY' || source === 'EMERGENCY') return 1
  if (priority === 'URGENT') return 2
  return 3
}

/**
 * 入院申请统一排序：紧急度（绿色通道 → 急诊 → 加急 → 普通）→ 提交时间升序
 * （未提交以创建时间兜底）→ 创建时间升序 → 编号。播报先全量排序再截取。
 */
export function sortAdmissionApplications(
  apps: readonly AdmissionApplication[],
): AdmissionApplication[] {
  const timeOf = (value?: string | null): number => {
    const parsed = Date.parse(value || '')
    return Number.isFinite(parsed) ? parsed : Number.POSITIVE_INFINITY
  }
  return [...apps].sort((a, b) => {
    const tierDiff = admissionUrgencyTier(a) - admissionUrgencyTier(b)
    if (tierDiff !== 0) return tierDiff
    const submittedDiff = timeOf(a.submittedAt || a.createdAt) - timeOf(b.submittedAt || b.createdAt)
    if (Number.isFinite(submittedDiff) && submittedDiff !== 0) return submittedDiff
    const createdDiff = timeOf(a.createdAt) - timeOf(b.createdAt)
    if (Number.isFinite(createdDiff) && createdDiff !== 0) return createdDiff
    return String(a.applicationId).localeCompare(String(b.applicationId), undefined, { numeric: true })
  })
}

function formatCriticalLines(alerts: readonly CriticalValueAlert[]): string[] {
  const lines: string[] = []
  const shown = alerts.slice(0, MAX_ITEMS_PER_SECTION)
  shown.forEach((item, index) => {
    const bedPart = item.bedCode ? `${item.bedCode} 床` : '未分床'
    const sourcePart = item.sourceType ? labelOf(item.sourceType) : '检验检查'
    const refPart = item.refRange ? `（参考 ${item.refRange}）` : ''
    const escalatedPart = item.escalated ? ' · **已升级超时**' : ''
    lines.push(
      `${index + 1}. **${bedPart}（${item.inpatientNo}）** · ${sourcePart} · ${item.itemName} \`${item.valueText}\`${refPart} · 截止 ${shortTime(item.deadlineAt)}${escalatedPart}`,
    )
  })
  if (alerts.length > MAX_ITEMS_PER_SECTION) {
    lines.push(`- 另有 **${alerts.length - MAX_ITEMS_PER_SECTION} 条** 未签收危急值，请前往队列查看全部。`)
  }
  return lines
}

function formatAdmissionLines(apps: readonly AdmissionApplication[], fullWard: boolean): string[] {
  const lines: string[] = []
  const sorted = sortAdmissionApplications(apps)
  const shown = sorted.slice(0, MAX_ITEMS_PER_SECTION)
  shown.forEach((app, index) => {
    const badges: string[] = []
    if (isUrgentAdmission(app)) badges.push('急诊/加急')
    if (app.greenChannel) badges.push('绿色通道')
    if (app.isolationRequired) badges.push('需隔离')
    if (fullWard) badges.push('当前满床')
    const diag = app.preliminaryDiagnosisName || app.admissionReason || '待核实诊断'
    const badgeText = badges.length ? `【${badges.join(' · ')}】` : ''
    lines.push(`${index + 1}. **${app.applyNo}** ${badgeText} · ${diag}`)
  })
  if (apps.length > MAX_ITEMS_PER_SECTION) {
    lines.push(`- 另有 **${apps.length - MAX_ITEMS_PER_SECTION} 份** 待接收申请，请前往入院申请页处理。`)
  }
  return lines
}

function formatOverdueTaskLines(tasks: readonly ExecutionTask[]): string[] {
  const sorted = [...tasks].sort((a, b) => {
    if (Boolean(a.highRisk) !== Boolean(b.highRisk)) return a.highRisk ? -1 : 1
    const pa = Date.parse(a.plannedAt || '')
    const pb = Date.parse(b.plannedAt || '')
    if (Number.isFinite(pa) && Number.isFinite(pb) && pa !== pb) return pa - pb
    return String(a.taskId).localeCompare(String(b.taskId))
  })
  const lines: string[] = []
  sorted.slice(0, MAX_ITEMS_PER_SECTION).forEach((task, index) => {
    const title = task.title || labelOf(task.taskType || '') || '护理任务'
    const risk = task.highRisk ? ' · **高危**' : ''
    const assignee = task.assignedNurseName ? ` · 责任护士 ${task.assignedNurseName}` : ' · 待派工'
    lines.push(`${index + 1}. **${title}** · 计划时间 ${shortTime(task.plannedAt)}${assignee}${risk}`)
  })
  if (tasks.length > MAX_ITEMS_PER_SECTION) {
    lines.push(`- 另有 **${tasks.length - MAX_ITEMS_PER_SECTION} 项** 逾期任务，请前往护理工作台查看。`)
  }
  return lines
}

function formatStatOrderLines(orders: readonly Order[]): string[] {
  const lines: string[] = []
  orders.slice(0, MAX_ITEMS_PER_SECTION).forEach((order, index) => {
    const summary = (order.items || []).map((item) => item.itemName).filter(Boolean).slice(0, 2).join('、') || '临时急诊医嘱'
    const no = order.orderNo || `医嘱 ${order.orderId}`
    lines.push(`${index + 1}. **${no}**（紧急 STAT）· ${summary}`)
  })
  if (orders.length > MAX_ITEMS_PER_SECTION) {
    lines.push(`- 另有 **${orders.length - MAX_ITEMS_PER_SECTION} 条** 待校对紧急医嘱。`)
  }
  return lines
}

function formatQcRowLines(rows: readonly QcRow[], mode: 'RETURNED' | 'PENDING_SIGN' | 'QC_BLOCKED', nowMs: number): string[] {
  const lines: string[] = []
  sortQcRows(rows, nowMs).slice(0, MAX_ITEMS_PER_SECTION).forEach((row, index) => {
    const title = row.title || labelOf(row.recordType) || '住院病历'
    if (mode === 'RETURNED') {
      const reason = row.qcReturnReason ? ` · 退回原因：${row.qcReturnReason}` : ''
      lines.push(`${index + 1}. **${row.inpatientNo}** · ${title}${reason}`)
    } else if (mode === 'PENDING_SIGN') {
      const due = qcDueState(row, nowMs) === 'OVERDUE' ? ' · **已超时**' : ''
      lines.push(`${index + 1}. **${row.inpatientNo}** · ${title}${due}`)
    } else {
      const tags: string[] = []
      if (row.status === 'RETURNED_QC') tags.push('质控退回')
      if (row.unresolvedConflicts > 0) tags.push(`冲突 ${row.unresolvedConflicts} 项`)
      if (qcDueState(row, nowMs) === 'OVERDUE') tags.push('已超时')
      const detail = tags.length ? ` · ${tags.join(' / ')}` : ''
      lines.push(`${index + 1}. **${row.inpatientNo}** · ${title}${detail}`)
    }
  })
  if (rows.length > MAX_ITEMS_PER_SECTION) {
    lines.push(`- 另有 **${rows.length - MAX_ITEMS_PER_SECTION} 份** 文书待处理。`)
  }
  return lines
}

const ROLE_HEADINGS: Record<Exclude<ProactiveRoleKind, null>, string> = {
  RESIDENT: '住院医师紧急事项提醒',
  ATTENDING: '主治医师紧急事项提醒',
  CHIEF: '主任医师紧急事项提醒',
  HEAD_NURSE: '护士长病区紧急调度提醒',
  NURSE: '责任护士紧急执行提醒',
  QC_OFFICER: '质控高危文书门控提醒',
}

/**
 * 把病历待处理行转换为电子病历工作台的精准直达路径：
 * 携带 category=INPATIENT + encounterId + recordId，EmrRecordBook 会自动翻到对应病历页；
 * encounterId / recordId 任一缺失时安全回退到 /emr。
 */
function buildEmrActionTarget(row: QcRow | undefined): { navigateTo: string; payload: Record<string, string> } {
  const encounterId = String(row?.encounterId ?? '').trim()
  const recordId = String(row?.recordId ?? '').trim()
  if (!encounterId || !recordId) {
    return { navigateTo: '/emr', payload: {} }
  }
  return {
    navigateTo: `/emr?category=INPATIENT&encounterId=${encodeURIComponent(encounterId)}&recordId=${encodeURIComponent(recordId)}`,
    payload: { encounterId, recordId },
  }
}

export function buildProactiveUrgentBriefing(input: ProactiveUrgentInput): ProactiveNoticePayload | null {
  const roleKind = resolveProactiveRoleKind(input.roles, input.workspace)
  if (!roleKind) return null

  const perms = rolePermissions(input.roles, input.workspace)
  const nowMs = resolveNowMs(input.now)
  const unackedCritical = sortCriticalAlerts(input.criticalAlerts ?? [], nowMs)
  const submittedApps = (input.submittedApplications ?? []).filter((app) => app.status === 'SUBMITTED')
  const urgentApps = submittedApps.filter(isUrgentAdmission)
  const isWardFull = typeof input.emptyBedCount === 'number' && input.emptyBedCount <= 0
  const overdueTasks = (input.nursingTasks ?? []).filter((task) => isOverdueTask(task, nowMs))
  const statPendingOrders = (input.pendingVerifyOrders ?? []).filter(
    (order) => order.status === 'PENDING_VERIFY' && String(order.orderType ?? '').toUpperCase() === 'STAT',
  )
  const qcRows = input.qcRows ?? []
  const returnedRows = qcRows.filter((row) => row.status === 'RETURNED_QC' || row.reviewStage === 'RETURNED_QC')
  const pendingSignRows = qcRows.filter((row) => row.status === 'PENDING_SIGN')
  const qcUrgentRows = qcRows.filter(
    (row) => qcGateStatus(row) === 'BLOCKED' || qcDueState(row, nowMs) === 'OVERDUE',
  )

  const sections: string[] = []
  const actions: AssistantAction[] = []
  const fpParts: string[] = [roleKind]

  const addAction = (action: AssistantAction) => {
    if (!actions.some((item) => item.navigateTo === action.navigateTo)) {
      actions.push(action)
    }
  }

  // 1. 医生线（住院 / 主治 / 主任）
  if (roleKind === 'RESIDENT' || roleKind === 'ATTENDING' || roleKind === 'CHIEF') {
    if (perms.canAckCriticalValue && unackedCritical.length > 0) {
      sections.push([
        `### 【紧急】未签收危急值（${unackedCritical.length} 条）`,
        '请优先核查并完成临床签收处置：',
        ...formatCriticalLines(unackedCritical),
      ].join('\n'))
      addAction({
        type: 'navigate',
        navigateTo: '/handover?status=UNACKED',
        label: '危急值与交接班（去签收）',
        payload: {},
      })
      fpParts.push(`crit:${unackedCritical.map((c) => `${c.alertId}${c.escalated ? ':E' : ''}`).join(',')}`)
    }

    if (roleKind === 'CHIEF' && perms.canAcceptAdmission) {
      const chiefApps = isWardFull ? submittedApps : urgentApps
      if (chiefApps.length > 0) {
        const subtitle = isWardFull
          ? `当前病区空床为 0，有 **${chiefApps.length} 份** 待接收申请可能需要主任审批超限加床或跨病区调配：`
          : `有 **${chiefApps.length} 份** 急诊/加急入院申请待接收安置：`
        sections.push([
          `### 【紧急】待裁决入院申请（${chiefApps.length} 份）`,
          subtitle,
          ...formatAdmissionLines(chiefApps, isWardFull),
        ].join('\n'))
        addAction({
          type: 'navigate',
          navigateTo: '/admissions',
          label: '入院申请与接收（裁决安置）',
          payload: {},
        })
        fpParts.push(`app:${chiefApps.map((a) => `${a.applicationId}${isWardFull ? ':FULL' : ''}`).sort().join(',')}`)
      }
    }

    if ((roleKind === 'ATTENDING' || roleKind === 'CHIEF') && perms.canSignInpatientEmr && pendingSignRows.length > 0) {
      const signTitle = roleKind === 'CHIEF' ? '待终审签病历' : '待审签病历'
      sections.push([
        `### 【高优】${signTitle}（${pendingSignRows.length} 份）`,
        ...formatQcRowLines(pendingSignRows, 'PENDING_SIGN', nowMs),
      ].join('\n'))
      const signTarget = buildEmrActionTarget(pendingSignRows[0])
      addAction({
        type: 'navigate',
        navigateTo: signTarget.navigateTo,
        label: roleKind === 'CHIEF' ? '电子病历（去终审）' : '电子病历（去审签）',
        payload: signTarget.payload,
      })
      fpParts.push(`sign:${pendingSignRows.map((r) => `${r.recordId}:${qcDueState(r, nowMs)}`).sort().join(',')}`)
    }

    if (returnedRows.length > 0) {
      sections.push([
        `### 【高优】质控退回待整改病历（${returnedRows.length} 份）`,
        ...formatQcRowLines(returnedRows, 'RETURNED', nowMs),
      ].join('\n'))
      const returnTarget = buildEmrActionTarget(returnedRows[0])
      addAction({
        type: 'navigate',
        navigateTo: returnTarget.navigateTo,
        label: '电子病历（去整改）',
        payload: returnTarget.payload,
      })
      fpParts.push(`ret:${returnedRows.map((r) => r.recordId).sort().join(',')}`)
    }
  }

  // 2. 护士长
  if (roleKind === 'HEAD_NURSE') {
    const headNurseApps = isWardFull ? submittedApps : urgentApps
    if (perms.canAcceptAdmission && headNurseApps.length > 0) {
      const subtitle = isWardFull
        ? `当前病区已满床，有 **${headNurseApps.length} 份** 待接收申请需安排临时加床或跨病区调配：`
        : `有 **${headNurseApps.length} 份** 急诊/加急入院申请待接收分床：`
      sections.push([
        `### 【紧急】急诊/满床待接收申请（${headNurseApps.length} 份）`,
        subtitle,
        ...formatAdmissionLines(headNurseApps, isWardFull),
      ].join('\n'))
      addAction({
        type: 'navigate',
        navigateTo: '/admissions',
        label: '入院申请与接收（去分床）',
        payload: {},
      })
      fpParts.push(`app:${headNurseApps.map((a) => `${a.applicationId}${isWardFull ? ':FULL' : ''}`).sort().join(',')}`)
    }

    if (perms.navHandover && unackedCritical.length > 0) {
      sections.push([
        `### 【紧急】病区未签收危急值催办（${unackedCritical.length} 条）`,
        '请协调提醒主管医生尽快完成临床签收，并关注床旁护理观察：',
        ...formatCriticalLines(unackedCritical),
      ].join('\n'))
      addAction({
        type: 'navigate',
        navigateTo: '/handover?status=UNACKED',
        label: '危急值与交接班（查看催办）',
        payload: {},
      })
      fpParts.push(`crit:${unackedCritical.map((c) => `${c.alertId}${c.escalated ? ':E' : ''}`).join(',')}`)
    }

    if (perms.canVerifyOrders && statPendingOrders.length > 0) {
      sections.push([
        `### 【紧急】待校对紧急（STAT）医嘱（${statPendingOrders.length} 条）`,
        ...formatStatOrderLines(statPendingOrders),
      ].join('\n'))
      addAction({
        type: 'navigate',
        navigateTo: '/orders',
        label: '住院医嘱（去校对）',
        payload: {},
      })
      fpParts.push(`stat:${statPendingOrders.map((o) => o.orderId).sort().join(',')}`)
    }

    if (perms.canAssignNursingTasks && overdueTasks.length > 0) {
      sections.push([
        `### 【紧急】逾期未完成护理任务（${overdueTasks.length} 项）`,
        '请及时统筹派工或督促执行：',
        ...formatOverdueTaskLines(overdueTasks),
      ].join('\n'))
      addAction({
        type: 'navigate',
        navigateTo: '/nursing',
        label: '护理工作台（统筹派工）',
        payload: {},
      })
      fpParts.push(`task:${overdueTasks.map((t) => t.taskId).sort().join(',')}`)
    }
  }

  // 3. 责任护士
  if (roleKind === 'NURSE') {
    if (perms.canVerifyOrders && statPendingOrders.length > 0) {
      sections.push([
        `### 【紧急】待校对紧急（STAT）医嘱（${statPendingOrders.length} 条）`,
        '请优先核对并放行执行：',
        ...formatStatOrderLines(statPendingOrders),
      ].join('\n'))
      addAction({
        type: 'navigate',
        navigateTo: '/orders',
        label: '住院医嘱（去校对）',
        payload: {},
      })
      fpParts.push(`stat:${statPendingOrders.map((o) => o.orderId).sort().join(',')}`)
    }

    if (perms.canExecuteNursingTasks && overdueTasks.length > 0) {
      sections.push([
        `### 【紧急】逾期护理执行任务（${overdueTasks.length} 项）`,
        '请优先完成以下已超计划时间的护理任务：',
        ...formatOverdueTaskLines(overdueTasks),
      ].join('\n'))
      addAction({
        type: 'navigate',
        navigateTo: '/nursing',
        label: '护理工作台（去执行）',
        payload: {},
      })
      fpParts.push(`task:${overdueTasks.map((t) => t.taskId).sort().join(',')}`)
    }

    if (perms.navHandover && unackedCritical.length > 0) {
      sections.push([
        `### 【关注】病区未签收危急值（${unackedCritical.length} 条）`,
        '请加强床旁监测并协助提醒主管医生尽快签收：',
        ...formatCriticalLines(unackedCritical),
      ].join('\n'))
      addAction({
        type: 'navigate',
        navigateTo: '/handover?status=UNACKED',
        label: '危急值与交接班（查看）',
        payload: {},
      })
      fpParts.push(`crit:${unackedCritical.map((c) => `${c.alertId}${c.escalated ? ':E' : ''}`).join(',')}`)
    }
  }

  // 4. 质控员
  if (roleKind === 'QC_OFFICER' && perms.canQcReturnEmr && qcUrgentRows.length > 0) {
    sections.push([
      `### 【高优】门控阻断/超时病历（${qcUrgentRows.length} 份）`,
      '以下病历存在未解决冲突、质控退回或超时风险，请优先抽检复核：',
      ...formatQcRowLines(qcUrgentRows, 'QC_BLOCKED', nowMs),
    ].join('\n'))
    addAction({
      type: 'navigate',
      navigateTo: '/qc',
      label: '质控看板（去核查）',
      payload: {},
    })
    fpParts.push(`qc:${qcUrgentRows.map((r) => `${r.recordId}:${r.status}:${r.unresolvedConflicts}:${qcDueState(r, nowMs)}`).sort().join(',')}`)
  }

  if (sections.length === 0) return null

  const title = ROLE_HEADINGS[roleKind]
  const footer = '可点击下方入口直达处置页面；如需先核查某位患者的病历、医嘱或检验结果，也可在上方选择患者直接提问。'
  const markdown = [`**${title}**`, ...sections, footer].join('\n\n')

  return {
    userId: String(input.userId ?? ''),
    roleKind,
    fingerprint: fpParts.join('|'),
    title,
    markdown,
    actions,
  }
}

export function dispatchProactiveNotice(payload: ProactiveNoticePayload): boolean {
  if (typeof window === 'undefined' || typeof window.dispatchEvent !== 'function') {
    return false
  }
  const detail: ProactiveNoticeEventDetail = { payload, accepted: false }
  window.dispatchEvent(new CustomEvent<ProactiveNoticeEventDetail>(PROACTIVE_NOTICE_EVENT, { detail }))
  return Boolean(detail.accepted)
}

export interface CollectProactiveParams {
  userId: string | null | undefined
  roles: readonly RoleCode[]
  workspace?: WorkstationMode | null
  wardIds: readonly string[]
  encounterIds: readonly string[]
  emptyBedCount?: number
  criticalAlerts: readonly CriticalValueAlert[]
  getQcRows: () => readonly QcRow[]
  ensureQcRowsLoaded?: () => Promise<void>
  /** 显式要求强制刷新质控/审签数据（即使调用方已有旧 rows 也重新拉取最新数据）。 */
  forceReloadQc?: boolean
  /** 调用方采集危急值失败（如 listCriticalValues rejected）：视为本次采集不完整，仅保留/保护已有卡片。 */
  criticalAlertsFailed?: boolean
  isStale?: () => boolean
}

const SUBMITTED_APPLICATION_PAGE_SIZE = 100

/** 逐页拉取全部 SUBMITTED 入院申请（后端紧急度排序，页数由 total 决定并防死循环）。 */
export async function fetchAllSubmittedApplications(): Promise<AdmissionApplication[]> {
  const items: AdmissionApplication[] = []
  let page = 1
  let total = Number.POSITIVE_INFINITY
  while (items.length < total) {
    const result = await fetchApplications({
      status: 'SUBMITTED',
      page,
      size: SUBMITTED_APPLICATION_PAGE_SIZE,
    })
    const pageItems = Array.isArray(result?.items) ? result.items : []
    items.push(...pageItems)
    total = typeof result?.total === 'number' && Number.isFinite(result.total)
      ? result.total
      : items.length
    if (pageItems.length === 0) break
    page += 1
  }
  return items
}

export async function collectAndEmitProactiveBriefing(params: CollectProactiveParams): Promise<boolean> {
  if (!params.userId || params.isStale?.()) return false
  const roleKind = resolveProactiveRoleKind(params.roles, params.workspace)
  if (!roleKind) return false

  let submittedApplications: AdmissionApplication[] = []
  let nursingTasks: ExecutionTask[] = []
  let pendingVerifyOrders: Order[] = []
  let collectionFailed = Boolean(params.criticalAlertsFailed)

  const jobs: Promise<void>[] = []

  if (roleKind === 'HEAD_NURSE' || roleKind === 'CHIEF') {
    jobs.push(
      // 取全量待接收申请再排序截取：只取第一页会把排在后面的紧急申请截断漏报。
      // 后端已按紧急度排序，逐页拉完（每页上限 100）保证计数与前列展示都完整。
      fetchAllSubmittedApplications()
        .then((items) => {
          submittedApplications = items
        })
        .catch(() => {
          submittedApplications = []
          collectionFailed = true
        }),
    )
  }

  if (roleKind === 'HEAD_NURSE' || roleKind === 'NURSE') {
    if (params.wardIds.length > 0) {
      jobs.push(
        Promise.allSettled(
          params.wardIds.map((wardId) => fetchNursingTasks(wardId, { page: 1, size: 50 })),
        ).then((settled) => {
          const collected: ExecutionTask[] = []
          for (const res of settled) {
            if (res.status === 'fulfilled' && Array.isArray(res.value?.items)) {
              collected.push(...res.value.items)
            } else if (res.status === 'rejected') {
              collectionFailed = true
            }
          }
          nursingTasks = collected
        }),
      )
    }
    const targetEncounters = params.encounterIds.slice(0, 10)
    if (targetEncounters.length > 0) {
      jobs.push(
        Promise.allSettled(
          targetEncounters.map((encId) =>
            fetchOrders(encId, { status: 'PENDING_VERIFY', orderType: 'STAT', page: 1, size: 10 }),
          ),
        ).then((settled) => {
          const collected: Order[] = []
          for (const res of settled) {
            if (res.status === 'fulfilled' && Array.isArray(res.value?.items)) {
              collected.push(...res.value.items)
            } else if (res.status === 'rejected') {
              collectionFailed = true
            }
          }
          pendingVerifyOrders = collected
        }),
      )
    }
  }

  if (
    (roleKind === 'RESIDENT' || roleKind === 'ATTENDING' || roleKind === 'CHIEF' || roleKind === 'QC_OFFICER')
    && (params.forceReloadQc || params.getQcRows().length === 0)
    && params.ensureQcRowsLoaded
  ) {
    jobs.push(
      params.ensureQcRowsLoaded().catch(() => {
        collectionFailed = true
      }),
    )
  }

  if (jobs.length > 0) {
    await Promise.allSettled(jobs)
  }

  if (params.isStale?.()) return false

  const notice = buildProactiveUrgentBriefing({
    userId: params.userId,
    roles: params.roles,
    workspace: params.workspace,
    criticalAlerts: params.criticalAlerts,
    submittedApplications,
    emptyBedCount: params.emptyBedCount,
    nursingTasks,
    pendingVerifyOrders,
    qcRows: params.getQcRows(),
  })
  if (collectionFailed) {
    // 采集不完整（网络/接口失败）：不清理旧卡片、不清已读指纹，也不覆盖当前用户已有有效卡片；
    // 仅当当前用户尚无卡片且已成功采集到紧急项（notice 非空）时才可展示新卡片。
    if (!notice) return false
    const existing = useActiveProactiveBriefing().value
    if (existing && existing.userId === params.userId) return false
    if (hasSeenProactiveNotice(params.userId, notice.fingerprint)) return false
    const accepted = dispatchProactiveNotice(notice)
    if (accepted) {
      markProactiveNoticeSeen(params.userId, notice.fingerprint)
    }
    return accepted
  }
  if (!notice) {
    // 全部采集成功且当前用户已无任何未处理紧急项：自动清掉该用户的旧卡片并清除其去重指纹，
    // 避免旧卡片残留且保证同指纹紧急项后续再次出现时能重新播报（不影响其他 userId）
    clearActiveProactiveBriefingForUser(params.userId)
    clearProactiveNoticeSeenForUser(params.userId)
    return false
  }
  if (hasSeenProactiveNotice(params.userId, notice.fingerprint)) return false

  const accepted = dispatchProactiveNotice(notice)
  if (accepted) {
    markProactiveNoticeSeen(params.userId, notice.fingerprint)
  }
  return accepted
}
