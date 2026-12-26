import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { createRenderer, defineComponent, h, nextTick } from 'vue'
import { createPinia, setActivePinia } from 'pinia'
import {
  PROACTIVE_NOTICE_EVENT,
  buildProactiveUrgentBriefing,
  clearActiveProactiveBriefing,
  collectAndEmitProactiveBriefing,
  dispatchProactiveNotice,
  hasSeenProactiveNotice,
  markProactiveNoticeSeen,
  resetProactiveNoticeSeen,
  resolveProactiveRoleKind,
  sortAdmissionApplications,
  sortCriticalAlerts,
  setActiveProactiveBriefing,
  useActiveProactiveBriefing,
} from '../composables/proactiveUrgentBriefing'
import { usePersonalAssistant } from '../composables/usePersonalAssistant'
import { useAuthStore } from '../stores/auth'
import * as admissionApi from '../api/admissions'
import * as assistantApi from '../api/assistant'
import * as emrApi from '../api/emr'
import type { AdmissionApplication } from '../api/admissions'
import type { CriticalValueAlert } from '../api/clinicalSafety'
import type { ExecutionTask } from '../api/nursing'
import type { Order } from '../api/orders'
import type { QcRow } from '../composables/useQualityControl'

const routerMock = vi.hoisted(() => ({
  push: vi.fn().mockResolvedValue(undefined),
  currentRoute: { value: { fullPath: '/', path: '/' } },
}))

vi.mock('vue-router', () => ({
  useRouter: () => routerMock,
}))

const NOW = Date.parse('2026-12-25T10:00:00Z')

function memoryStorage() {
  const data = new Map<string, string>()
  return {
    getItem: (key: string) => data.get(key) ?? null,
    setItem: (key: string, value: string) => { data.set(key, String(value)) },
    removeItem: (key: string) => { data.delete(key) },
    clear: () => { data.clear() },
  }
}

function deferred<T>() {
  let resolveRaw: (value: T | PromiseLike<T>) => void = () => undefined
  let rejectRaw: (reason?: unknown) => void = () => undefined
  const promise = new Promise<T>((resolve, reject) => {
    resolveRaw = resolve
    rejectRaw = reject
  })
  return { promise, resolve: (value: T) => resolveRaw(value), reject: rejectRaw }
}

interface HostNode {
  children: HostNode[]
  parent?: HostNode | null
}

function hostNode(): HostNode {
  return { children: [], parent: null }
}

const minimalRenderer = createRenderer<HostNode, HostNode>({
  patchProp() {},
  insert(child, parent) {
    child.parent = parent
    parent.children.push(child)
  },
  remove(child) {
    if (!child.parent) return
    const index = child.parent.children.indexOf(child)
    if (index >= 0) child.parent.children.splice(index, 1)
    child.parent = null
  },
  createElement: () => hostNode(),
  createText: () => hostNode(),
  createComment: () => hostNode(),
  setText() {},
  setElementText() {},
  parentNode: (node) => node.parent ?? null,
  nextSibling: (node) => {
    const siblings = node.parent?.children ?? []
    const index = siblings.indexOf(node)
    return index >= 0 ? (siblings[index + 1] ?? null) : null
  },
})

function makeCritical(overrides: Partial<CriticalValueAlert> = {}): CriticalValueAlert {
  return {
    alertId: 'c1',
    alertNo: 'CV-001',
    encounterId: 'enc-1',
    inpatientNo: 'IP-20261221-1003',
    bedCode: '502-02',
    sourceType: 'LAB',
    itemName: '血钾',
    valueText: '6.8 mmol/L',
    refRange: '3.5-5.3',
    reportedAt: '2026-12-25T09:00:00Z',
    deadlineAt: '2026-12-25T09:30:00Z',
    status: 'UNACKED',
    escalated: false,
    actionNote: null,
    handledBy: null,
    handledAt: null,
    linkedEmrRecordId: null,
    createdAt: '2026-12-25T09:00:00Z',
    version: 1,
    ...overrides,
  }
}

function makeApplication(overrides: Partial<AdmissionApplication> = {}): AdmissionApplication {
  return {
    applicationId: 'app-1',
    applyNo: 'ADM-001',
    patientId: 'p-1',
    sourceType: 'EMERGENCY',
    applicantDoctorId: 'doc-1',
    applicantDepartmentId: 'dep-1',
    targetDepartmentId: 'dep-1',
    admissionReason: '急性胸痛',
    priority: 'EMERGENCY',
    isolationRequired: false,
    status: 'SUBMITTED',
    createdAt: '2026-12-25T08:00:00Z',
    updatedAt: '2026-12-25T08:00:00Z',
    version: 1,
    preliminaryDiagnosisName: '急性冠脉综合征',
    greenChannel: true,
    ...overrides,
  }
}

function makeTask(overrides: Partial<ExecutionTask> = {}): ExecutionTask {
  return {
    taskId: 't-1',
    encounterId: 'enc-1',
    wardId: 'w-1',
    taskType: 'INFUSION',
    title: '静脉输液（钾监测）',
    assignedNurseId: 'n-1',
    assignedNurseName: '李护士',
    plannedAt: '2026-12-25T09:00:00Z',
    status: 'PENDING',
    highRisk: true,
    version: 1,
    ...overrides,
  }
}

function makeOrder(overrides: Partial<Order> = {}): Order {
  return {
    orderId: 'ord-1',
    orderNo: 'ORD-STAT-01',
    encounterId: 'enc-1',
    orderType: 'STAT',
    status: 'PENDING_VERIFY',
    items: [
      {
        itemId: 'i-1',
        itemType: 'DRUG',
        itemCode: 'DRUG-01',
        itemName: '葡萄糖酸钙注射液',
        quantity: 1,
        unit: '支',
        unitPrice: 12,
      },
    ],
    executionPlans: [],
    version: 1,
    ...overrides,
  }
}

function makeQcRow(overrides: Partial<QcRow> = {}): QcRow {
  return {
    encounterId: 'enc-1',
    inpatientNo: 'IP-20261223-1001',
    patientId: 'p-1',
    wardId: 'w-1',
    recordId: 'rec-1',
    recordNo: 'EMR-001',
    recordType: 'ADMISSION_NOTE',
    title: '入院记录',
    status: 'PENDING_SIGN',
    unresolvedConflicts: 0,
    version: 1,
    qcRevisionNotice: false,
    ...overrides,
  }
}

describe('proactiveUrgentBriefing 按角色分流播报', () => {
  beforeEach(() => {
    resetProactiveNoticeSeen()
    clearActiveProactiveBriefing()
    vi.stubGlobal('sessionStorage', memoryStorage())
  })

  afterEach(() => {
    vi.unstubAllGlobals()
  })

  it('门诊工作站与管理员不触发住院紧急播报', () => {
    expect(resolveProactiveRoleKind(['RESIDENT'], 'OUTPATIENT')).toBeNull()
    expect(resolveProactiveRoleKind(['ADMIN'], 'INPATIENT')).toBeNull()
    expect(
      buildProactiveUrgentBriefing({
        roles: ['RESIDENT'],
        workspace: 'OUTPATIENT',
        criticalAlerts: [makeCritical()],
        now: NOW,
      }),
    ).toBeNull()
    expect(
      buildProactiveUrgentBriefing({
        roles: ['ADMIN'],
        workspace: 'INPATIENT',
        criticalAlerts: [makeCritical()],
        now: NOW,
      }),
    ).toBeNull()
  })

  it('住院医师：播报未签收危急值（超时置顶）与质控退回病历，不播报待审签或护士任务', () => {
    const result = buildProactiveUrgentBriefing({
      roles: ['DOCTOR', 'RESIDENT'],
      workspace: 'INPATIENT',
      criticalAlerts: [
        makeCritical({ alertId: 'c-normal', itemName: '肌钙蛋白I', escalated: false, deadlineAt: '2026-12-25T11:00:00Z' }),
        makeCritical({ alertId: 'c-esc', itemName: '血钾', escalated: true, deadlineAt: '2026-12-25T09:10:00Z' }),
      ],
      qcRows: [
        makeQcRow({ recordId: 'r-ret', status: 'RETURNED_QC', qcReturnReason: '主诉缺失' }),
        makeQcRow({ recordId: 'r-sign', status: 'PENDING_SIGN' }),
      ],
      nursingTasks: [makeTask()],
      submittedApplications: [makeApplication()],
      now: NOW,
    })

    expect(result).not.toBeNull()
    expect(result!.roleKind).toBe('RESIDENT')
    expect(result!.title).toContain('住院医师')
    expect(result!.markdown).toContain('未签收危急值（2 条）')
    expect(result!.markdown.indexOf('血钾')).toBeLessThan(result!.markdown.indexOf('肌钙蛋白I'))
    expect(result!.markdown).toContain('已升级超时')
    expect(result!.markdown).toContain('质控退回待整改病历（1 份）')
    expect(result!.markdown).toContain('主诉缺失')
    expect(result!.markdown).not.toContain('待审签病历')
    expect(result!.markdown).not.toContain('逾期护理')
    expect(result!.actions.map((a) => a.navigateTo)).toEqual([
      '/handover?status=UNACKED',
      '/emr?category=INPATIENT&encounterId=enc-1&recordId=r-ret',
    ])
    expect(result!.actions[1].payload).toEqual({ encounterId: 'enc-1', recordId: 'r-ret' })
  })

  it('主治医师：播报未签收危急值 + 待审签病历', () => {
    const result = buildProactiveUrgentBriefing({
      roles: ['ATTENDING'],
      workspace: 'INPATIENT',
      criticalAlerts: [makeCritical()],
      qcRows: [makeQcRow({ recordId: 'r-sign', status: 'PENDING_SIGN', title: '首次病程记录' })],
      now: NOW,
    })

    expect(result).not.toBeNull()
    expect(result!.roleKind).toBe('ATTENDING')
    expect(result!.markdown).toContain('主治医师紧急事项提醒')
    expect(result!.markdown).toContain('未签收危急值（1 条）')
    expect(result!.markdown).toContain('待审签病历（1 份）')
    expect(result!.actions.map((a) => a.navigateTo)).toEqual([
      '/handover?status=UNACKED',
      '/emr?category=INPATIENT&encounterId=enc-1&recordId=r-sign',
    ])
    expect(result!.actions[1].label).toBe('电子病历（去审签）')
    expect(result!.actions[1].payload).toEqual({ encounterId: 'enc-1', recordId: 'r-sign' })
  })

  it('主任医师：播报危急值 + 满床/急诊待裁决入院申请 + 待终审签病历', () => {
    const result = buildProactiveUrgentBriefing({
      roles: ['CHIEF'],
      workspace: 'INPATIENT',
      criticalAlerts: [makeCritical()],
      submittedApplications: [makeApplication({ priority: 'ELECTIVE', sourceType: 'OUTPATIENT', greenChannel: false })],
      emptyBedCount: 0,
      qcRows: [makeQcRow({ recordId: 'r-chief', status: 'PENDING_SIGN' })],
      now: NOW,
    })

    expect(result).not.toBeNull()
    expect(result!.roleKind).toBe('CHIEF')
    expect(result!.markdown).toContain('主任医师紧急事项提醒')
    expect(result!.markdown).toContain('待裁决入院申请（1 份）')
    expect(result!.markdown).toContain('超限加床')
    expect(result!.markdown).toContain('待终审签病历（1 份）')
    expect(result!.actions.map((a) => a.navigateTo)).toEqual([
      '/handover?status=UNACKED',
      '/admissions',
      '/emr?category=INPATIENT&encounterId=enc-1&recordId=r-chief',
    ])
    expect(result!.actions[2].label).toBe('电子病历（去终审）')
    expect(result!.actions[2].payload).toEqual({ encounterId: 'enc-1', recordId: 'r-chief' })
  })

  it('电子病历入口精准定位首条病历（带 encounterId/recordId 与 payload），缺失字段安全回退 /emr', () => {
    const missingRecord = buildProactiveUrgentBriefing({
      roles: ['ATTENDING'],
      workspace: 'INPATIENT',
      qcRows: [makeQcRow({ recordId: '', status: 'PENDING_SIGN' })],
      now: NOW,
    })!
    expect(missingRecord.actions).toHaveLength(1)
    expect(missingRecord.actions[0].navigateTo).toBe('/emr')
    expect(missingRecord.actions[0].payload).toEqual({})

    const missingEncounter = buildProactiveUrgentBriefing({
      roles: ['RESIDENT'],
      workspace: 'INPATIENT',
      qcRows: [makeQcRow({ encounterId: '  ', recordId: 'r-x', status: 'RETURNED_QC' })],
      now: NOW,
    })!
    expect(missingEncounter.actions[0].navigateTo).toBe('/emr')
    expect(missingEncounter.actions[0].payload).toEqual({})

    const encoded = buildProactiveUrgentBriefing({
      roles: ['RESIDENT'],
      workspace: 'INPATIENT',
      qcRows: [makeQcRow({ encounterId: 'E 1', recordId: 'R/2', status: 'RETURNED_QC', title: '病程记录 1' })],
      now: NOW,
    })!
    expect(encoded.actions[0].navigateTo).toBe('/emr?category=INPATIENT&encounterId=E%201&recordId=R%2F2')
    expect(encoded.actions[0].payload).toEqual({ encounterId: 'E 1', recordId: 'R/2' })

    // 同时存在待审签与质控退回时，两个入口各自定位到对应首条病历
    const both = buildProactiveUrgentBriefing({
      roles: ['ATTENDING'],
      workspace: 'INPATIENT',
      qcRows: [
        makeQcRow({ recordId: 'r-returned', status: 'RETURNED_QC', qcReturnReason: '缺签名' }),
        makeQcRow({ recordId: 'r-pending', status: 'PENDING_SIGN', title: '首次病程记录' }),
      ],
      now: NOW,
    })!
    expect(both.actions.map((a) => a.navigateTo)).toEqual([
      '/emr?category=INPATIENT&encounterId=enc-1&recordId=r-pending',
      '/emr?category=INPATIENT&encounterId=enc-1&recordId=r-returned',
    ])
    expect(both.actions[0].label).toBe('电子病历（去审签）')
    expect(both.actions[1].label).toBe('电子病历（去整改）')
  })

  it('护士长：播报急诊/满床待接收申请 + 危急值催办 + 待校对 STAT 医嘱 + 逾期护理任务', () => {
    const result = buildProactiveUrgentBriefing({
      roles: ['HEAD_NURSE'],
      workspace: 'INPATIENT',
      criticalAlerts: [makeCritical()],
      submittedApplications: [makeApplication()],
      emptyBedCount: 2,
      pendingVerifyOrders: [makeOrder()],
      nursingTasks: [makeTask()],
      now: NOW,
    })

    expect(result).not.toBeNull()
    expect(result!.roleKind).toBe('HEAD_NURSE')
    expect(result!.markdown).toContain('护士长病区紧急调度提醒')
    expect(result!.markdown).toContain('急诊/满床待接收申请（1 份）')
    expect(result!.markdown).toContain('病区未签收危急值催办（1 条）')
    expect(result!.markdown).toContain('待校对紧急（STAT）医嘱（1 条）')
    expect(result!.markdown).toContain('逾期未完成护理任务（1 项）')
    expect(result!.actions.map((a) => a.navigateTo)).toEqual([
      '/admissions',
      '/handover?status=UNACKED',
      '/orders',
      '/nursing',
    ])
  })

  it('责任护士：播报待校对 STAT 医嘱 + 逾期护理执行任务 + 危急值关注提醒（不播报入院申请）', () => {
    const result = buildProactiveUrgentBriefing({
      roles: ['NURSE'],
      workspace: 'INPATIENT',
      criticalAlerts: [makeCritical()],
      submittedApplications: [makeApplication()],
      pendingVerifyOrders: [makeOrder()],
      nursingTasks: [
        makeTask({ taskId: 't-overdue', plannedAt: '2026-12-25T09:00:00Z' }),
        makeTask({ taskId: 't-future', plannedAt: '2026-12-25T12:00:00Z' }),
      ],
      now: NOW,
    })

    expect(result).not.toBeNull()
    expect(result!.roleKind).toBe('NURSE')
    expect(result!.markdown).toContain('责任护士紧急执行提醒')
    expect(result!.markdown).toContain('待校对紧急（STAT）医嘱（1 条）')
    expect(result!.markdown).toContain('逾期护理执行任务（1 项）')
    expect(result!.markdown).toContain('病区未签收危急值（1 条）')
    expect(result!.markdown).not.toContain('待接收申请')
    expect(result!.actions.map((a) => a.navigateTo)).toEqual([
      '/orders',
      '/nursing',
      '/handover?status=UNACKED',
    ])
  })

  it('质控员：仅播报门控阻断或超时高危病历', () => {
    const result = buildProactiveUrgentBriefing({
      roles: ['QC_OFFICER'],
      workspace: 'INPATIENT',
      criticalAlerts: [makeCritical()],
      qcRows: [
        makeQcRow({ recordId: 'r-ok', status: 'SIGNED', unresolvedConflicts: 0 }),
        makeQcRow({ recordId: 'r-conflict', status: 'DRAFT', unresolvedConflicts: 2, title: '出院小结' }),
      ],
      now: NOW,
    })

    expect(result).not.toBeNull()
    expect(result!.roleKind).toBe('QC_OFFICER')
    expect(result!.markdown).toContain('质控高危文书门控提醒')
    expect(result!.markdown).toContain('门控阻断/超时病历（1 份）')
    expect(result!.markdown).toContain('冲突 2 项')
    expect(result!.markdown).not.toContain('未签收危急值')
    expect(result!.actions.map((a) => a.navigateTo)).toEqual(['/qc'])
  })

  it('满床作用域：仅当传入病区口径可用床位数为 0 才判定满床，undefined 不虚报', () => {
    const elective = makeApplication({
      priority: 'ELECTIVE', sourceType: 'OUTPATIENT', greenChannel: false,
    })
    const full = buildProactiveUrgentBriefing({
      roles: ['HEAD_NURSE'],
      workspace: 'INPATIENT',
      submittedApplications: [elective],
      emptyBedCount: 0,
      now: NOW,
    })
    expect(full).not.toBeNull()
    expect(full!.markdown).toContain('当前病区已满床')
    expect(full!.markdown).toContain('待接收申请（1 份）')

    // 病区目录/床位未加载时为空 undefined，不虚报满床也不播报普通择期申请
    const unknown = buildProactiveUrgentBriefing({
      roles: ['HEAD_NURSE'],
      workspace: 'INPATIENT',
      submittedApplications: [elective],
      emptyBedCount: undefined,
      now: NOW,
    })
    expect(unknown).toBeNull()

    // 病区仍有空床时仅播报急诊/加急申请，不出现满床文案
    const available = buildProactiveUrgentBriefing({
      roles: ['HEAD_NURSE'],
      workspace: 'INPATIENT',
      submittedApplications: [makeApplication()],
      emptyBedCount: 2,
      now: NOW,
    })
    expect(available).not.toBeNull()
    expect(available!.markdown).not.toContain('已满床')
    expect(available!.markdown).toContain('急诊/加急入院申请待接收分床')

    // CHIEF 同样遵守病区口径：满床时普通择期申请升级为待裁决，undefined 不升级
    const chiefFull = buildProactiveUrgentBriefing({
      roles: ['CHIEF'], workspace: 'INPATIENT', submittedApplications: [elective], emptyBedCount: 0, now: NOW,
    })
    expect(chiefFull!.markdown).toContain('超限加床')
    const chiefUnknown = buildProactiveUrgentBriefing({
      roles: ['CHIEF'], workspace: 'INPATIENT', submittedApplications: [elective], emptyBedCount: undefined, now: NOW,
    })
    expect(chiefUnknown).toBeNull()
  })

  it('指纹升级：危急值超时升级/满床变化会改变指纹，允许再次提醒', () => {
    const base = buildProactiveUrgentBriefing({
      roles: ['RESIDENT'],
      workspace: 'INPATIENT',
      criticalAlerts: [makeCritical({ alertId: 'c1', escalated: false })],
      now: NOW,
    })!
    const escalated = buildProactiveUrgentBriefing({
      roles: ['RESIDENT'],
      workspace: 'INPATIENT',
      criticalAlerts: [makeCritical({ alertId: 'c1', escalated: true })],
      now: NOW,
    })!
    expect(escalated.fingerprint).not.toBe(base.fingerprint)
    markProactiveNoticeSeen('u-escalate', base.fingerprint)
    expect(hasSeenProactiveNotice('u-escalate', base.fingerprint)).toBe(true)
    expect(hasSeenProactiveNotice('u-escalate', escalated.fingerprint)).toBe(false)

    const urgentApp = makeApplication()
    const normal = buildProactiveUrgentBriefing({
      roles: ['HEAD_NURSE'], workspace: 'INPATIENT', submittedApplications: [urgentApp], emptyBedCount: 2, now: NOW,
    })!
    const full = buildProactiveUrgentBriefing({
      roles: ['HEAD_NURSE'], workspace: 'INPATIENT', submittedApplications: [urgentApp], emptyBedCount: 0, now: NOW,
    })!
    expect(full.fingerprint).not.toBe(normal.fingerprint)
    expect(full.fingerprint).toContain(':FULL')
  })

  it('WorkbenchHomeView 使用可见病区 AVAILABLE 床位口径，并在 refreshAll 强制刷新 qcForSign', () => {
    const home = readFileSync(resolve(__dirname, '../views/WorkbenchHomeView.vue'), 'utf8')
    expect(home).toContain('const visibleWardAvailableBeds = computed<number | undefined>')
    expect(home).toContain('if (wards.length === 0 || beds.length === 0)')
    expect(home).toContain("String(bed.status ?? '').toUpperCase() === 'AVAILABLE'")
    expect(home).toContain('emptyBedCount: visibleWardAvailableBeds.value')
    expect(home).toContain('const needsQcSignData = computed')
    expect(home).toContain('await ensureQcSignLoaded()')
    expect(home).toContain('forceReloadQc: false')
    expect(home).toContain('criticalAlertsLoadFailed')
    expect(home).toContain('criticalAlertsFailed: criticalAlertsLoadFailed.value')
    expect(home).toContain("if (navQc.value)")
    expect(home).toContain('qcPanelRef.value?.refresh()')
    // 保留契约测试要求的导入与加载顺序
    expect(home).toContain("import { listCriticalValues } from '@/api/clinicalSafety'")
    expect(home.indexOf('await loadCriticalAlerts()')).toBeLessThan(home.indexOf('qcPanelRef.value?.refresh()'))
  })

  it('HandoverSafetyView 监听 ai-prefill 并支持空 status 重置筛选', () => {
    const handover = readFileSync(resolve(__dirname, '../views/HandoverSafetyView.vue'), 'utf8')
    expect(handover).toContain("window.addEventListener('ai-prefill'")
    expect(handover).toContain("window.removeEventListener('ai-prefill'")
    expect(handover).toContain("sessionStorage.getItem('ai-pending-prefill')")
    expect(handover).toContain("path !== '/handover'")
    expect(handover).toContain("new URLSearchParams(queryString).get('status')")
    expect(handover).toContain('applyStatusFilter(normalized, true)')
    expect(handover).toContain("normalized === '' || normalized === 'UNACKED' || normalized === 'CLOSED'")
    expect(handover).toContain('onBeforeUnmount')
  })

  it('指纹去重：同用户同指纹仅提醒一次，新增项后指纹变化可再次提醒', () => {
    const first = buildProactiveUrgentBriefing({
      roles: ['RESIDENT'],
      workspace: 'INPATIENT',
      criticalAlerts: [makeCritical({ alertId: 'c1' })],
      now: NOW,
    })!
    expect(hasSeenProactiveNotice('u1', first.fingerprint)).toBe(false)
    markProactiveNoticeSeen('u1', first.fingerprint)
    expect(hasSeenProactiveNotice('u1', first.fingerprint)).toBe(true)
    expect(hasSeenProactiveNotice('u2', first.fingerprint)).toBe(false)

    const second = buildProactiveUrgentBriefing({
      roles: ['RESIDENT'],
      workspace: 'INPATIENT',
      criticalAlerts: [makeCritical({ alertId: 'c1' }), makeCritical({ alertId: 'c2' })],
      now: NOW,
    })!
    expect(second.fingerprint).not.toBe(first.fingerprint)
    expect(hasSeenProactiveNotice('u1', second.fingerprint)).toBe(false)
  })
})

describe('usePersonalAssistant 主动紧急播报弹出与入口跳转', () => {
  beforeEach(() => {
    resetProactiveNoticeSeen()
    clearActiveProactiveBriefing()
    vi.stubGlobal('sessionStorage', memoryStorage())
    vi.stubGlobal('window', new EventTarget())
    routerMock.push.mockClear()
    vi.spyOn(emrApi, 'fetchEmrPatients').mockResolvedValue([])
    vi.spyOn(assistantApi, 'fetchAssistantSessions').mockResolvedValue([])
  })

  afterEach(() => {
    vi.restoreAllMocks()
    vi.unstubAllGlobals()
  })

  function mountAssistant(
    workspace: 'INPATIENT' | 'OUTPATIENT',
    options: { pinia?: ReturnType<typeof createPinia>; configureAuth?: boolean } = {},
  ) {
    const pinia = options.pinia ?? createPinia()
    setActivePinia(pinia)
    if (options.configureAuth !== false) {
      const auth = useAuthStore()
      auth.setSession({
        userId: workspace === 'INPATIENT' ? 'doc-1' : 'doc-out',
        username: workspace === 'INPATIENT' ? 'demo_resident' : 'demo_outpatient',
        roles: workspace === 'INPATIENT' ? ['DOCTOR', 'RESIDENT'] : ['DOCTOR'],
        token: 'tok',
        wardIds: ['101'],
        workspace,
      })
    }

    let api!: ReturnType<typeof usePersonalAssistant>
    const Host = defineComponent({
      setup() {
        api = usePersonalAssistant()
        return () => h('div')
      },
    })
    const app = minimalRenderer.createApp(Host)
    app.use(pinia)
    const container = hostNode()
    app.mount(container)
    return { app, api, pinia }
  }

  it('住院工作站收到主动提醒时自动打开浮窗、插入播报并支持多入口跳转', async () => {
    const { app, api } = mountAssistant('INPATIENT')
    await nextTick()

    expect(api.open.value).toBe(false)

    const notice = buildProactiveUrgentBriefing({
      userId: 'doc-1',
      roles: ['DOCTOR', 'RESIDENT'],
      workspace: 'INPATIENT',
      criticalAlerts: [makeCritical()],
      qcRows: [makeQcRow({ recordId: 'r-ret', status: 'RETURNED_QC', qcReturnReason: '缺签名' })],
      now: NOW,
    })!

    const accepted = dispatchProactiveNotice(notice)
    await nextTick()

    expect(accepted).toBe(true)
    expect(api.open.value).toBe(true)
    expect(api.hasUserTurn.value).toBe(false)
    // 主动播报进入跨路由共享卡片，不混入局部 turns / pendingAction
    expect(api.turns.value).toHaveLength(0)
    expect(api.pendingAction.value).toBeNull()
    expect(api.proactiveActions.value).toEqual([])
    expect(api.activeProactiveCard.value?.title).toContain('住院医师')
    expect(api.activeProactiveCard.value?.markdown).toContain('血钾')
    expect(api.activeProactiveCard.value?.markdown).toContain('缺签名')
    expect(api.activeProactiveCard.value?.actions.map((a: { navigateTo: string }) => a.navigateTo))
      .toEqual(['/handover?status=UNACKED', '/emr?category=INPATIENT&encounterId=enc-1&recordId=r-ret'])

    await api.runProactiveAction(api.activeProactiveCard.value!.actions[0])
    expect(routerMock.push).toHaveBeenCalledWith('/handover?status=UNACKED')
    expect(api.activeProactiveCard.value?.actions.map((a: { navigateTo: string }) => a.navigateTo))
      .toEqual(['/emr?category=INPATIENT&encounterId=enc-1&recordId=r-ret'])

    app.unmount()
  })

  it('userId 不匹配、正在恢复历史会话或正在生成时不接受主动播报', async () => {
    const { app, api } = mountAssistant('INPATIENT')
    await nextTick()

    const otherUserNotice = buildProactiveUrgentBriefing({
      userId: 'other-doc',
      roles: ['RESIDENT'],
      workspace: 'INPATIENT',
      criticalAlerts: [makeCritical()],
      now: NOW,
    })!
    expect(dispatchProactiveNotice(otherUserNotice)).toBe(false)
    expect(api.turns.value).toHaveLength(0)
    expect(api.activeProactiveCard.value).toBeNull()

    api.loading.value = true
    const notice = buildProactiveUrgentBriefing({
      userId: 'doc-1',
      roles: ['RESIDENT'],
      workspace: 'INPATIENT',
      criticalAlerts: [makeCritical()],
      now: NOW,
    })!

    expect(dispatchProactiveNotice(notice)).toBe(false)
    expect(api.turns.value).toHaveLength(0)
    expect(api.activeProactiveCard.value).toBeNull()

    api.loading.value = false
    api.pendingAction.value = {
      type: 'prefill',
      navigateTo: '/emr',
      label: '草稿',
      confirmToken: 'tok-123',
      payload: { form: 'emr-draft' },
    }
    expect(dispatchProactiveNotice(notice)).toBe(false)
    expect(api.turns.value).toHaveLength(0)
    expect(api.activeProactiveCard.value).toBeNull()

    app.unmount()
  })

  it('collectAndEmitProactiveBriefing：过期丢弃且概览失败不虚报满床', async () => {
    const { app, api } = mountAssistant('INPATIENT')
    await nextTick()

    vi.spyOn(admissionApi, 'fetchApplications').mockResolvedValue({
      items: [makeApplication({ priority: 'ELECTIVE', sourceType: 'OUTPATIENT', greenChannel: false })],
      total: 1,
      page: 1,
      size: 20,
      pages: 1,
    })

    // 概览失败时 emptyBedCount 为 undefined，普通择期申请不应触发「病区满床」误报
    const emittedUnknownBeds = await collectAndEmitProactiveBriefing({
      userId: 'doc-1',
      roles: ['CHIEF'],
      workspace: 'INPATIENT',
      wardIds: ['101'],
      encounterIds: [],
      emptyBedCount: undefined,
      criticalAlerts: [],
      getQcRows: () => [],
    })
    expect(emittedUnknownBeds).toBe(false)
    expect(api.turns.value).toHaveLength(0)
    expect(api.activeProactiveCard.value).toBeNull()

    // 过期请求（isStale=true）直接丢弃，不弹出也不写已读指纹
    const emittedStale = await collectAndEmitProactiveBriefing({
      userId: 'doc-1',
      roles: ['RESIDENT'],
      workspace: 'INPATIENT',
      wardIds: ['101'],
      encounterIds: [],
      criticalAlerts: [makeCritical()],
      getQcRows: () => [],
      isStale: () => true,
    })
    expect(emittedStale).toBe(false)
    expect(api.turns.value).toHaveLength(0)
    expect(api.activeProactiveCard.value).toBeNull()

    app.unmount()
  })

  it('初始关闭且存在 savedSession 时，loadPatients 期间收到播报后保留播报且不被历史会话覆盖', async () => {
    const patientsGate = deferred<Awaited<ReturnType<typeof emrApi.fetchEmrPatients>>>()
    vi.mocked(emrApi.fetchEmrPatients).mockReturnValue(patientsGate.promise)
    sessionStorage.setItem('ai-assistant-session', 'saved-session')
    const openSessionSpy = vi.spyOn(assistantApi, 'openAssistantSession').mockResolvedValue({
      reply: '历史回答', history: [{ role: 'assistant', text: '历史回答' }], sessionId: 'saved-session',
    } as never)
    const { app, api } = mountAssistant('INPATIENT')
    await nextTick()

    const notice = buildProactiveUrgentBriefing({
      userId: 'doc-1',
      roles: ['RESIDENT'],
      workspace: 'INPATIENT',
      criticalAlerts: [makeCritical()],
      now: NOW,
    })!
    const accepted = await collectAndEmitProactiveBriefing({
      userId: 'doc-1',
      roles: ['RESIDENT'],
      workspace: 'INPATIENT',
      wardIds: ['101'],
      encounterIds: [],
      criticalAlerts: [makeCritical()],
      getQcRows: () => [],
    })
    expect(accepted).toBe(true)
    expect(api.open.value).toBe(true)
    expect(api.activeProactiveCard.value?.markdown).toContain('住院医师紧急事项提醒')
    expect(api.turns.value).toHaveLength(0)

    patientsGate.resolve([])
    await Promise.resolve()
    await Promise.resolve()
    await nextTick()
    expect(openSessionSpy).not.toHaveBeenCalled()
    expect(api.activeProactiveCard.value?.markdown).toContain('住院医师紧急事项提醒')
    expect(api.turns.value).toHaveLength(0)
    expect(api.sessionId.value).toBe('')
    expect(hasSeenProactiveNotice('doc-1', notice.fingerprint)).toBe(true)
    app.unmount()
  })

  it('面板初始打开且存在 savedSession 时，初始恢复期间收到的主动播报暂存并在恢复完成后自动补发且标已读', async () => {
    const patientsGate = deferred<Awaited<ReturnType<typeof emrApi.fetchEmrPatients>>>()
    const sessionGate = deferred<Awaited<ReturnType<typeof assistantApi.openAssistantSession>>>()
    vi.mocked(emrApi.fetchEmrPatients).mockReturnValue(patientsGate.promise)
    const openSessionSpy = vi.spyOn(assistantApi, 'openAssistantSession').mockReturnValue(sessionGate.promise)
    sessionStorage.setItem('ai-assistant-open', '1')
    sessionStorage.setItem('ai-assistant-session', 'saved-session-open')
    const { app, api } = mountAssistant('INPATIENT')
    await nextTick()

    const notice = buildProactiveUrgentBriefing({
      userId: 'doc-1',
      roles: ['RESIDENT'],
      workspace: 'INPATIENT',
      criticalAlerts: [makeCritical({ alertId: 'c-hydrate', itemName: '血钾' })],
      qcRows: [makeQcRow({ recordId: 'r-ret-h', status: 'RETURNED_QC', qcReturnReason: '缺主诉' })],
      now: NOW,
    })!
    // 初始恢复期间（loadPatients/switchSession 进行中）：暂存不立即写入，也不标已读
    expect(dispatchProactiveNotice(notice)).toBe(false)
    expect(api.turns.value).toHaveLength(0)
    expect(api.activeProactiveCard.value).toBeNull()
    expect(hasSeenProactiveNotice('doc-1', notice.fingerprint)).toBe(false)

    patientsGate.resolve([])
    await vi.waitFor(() => expect(openSessionSpy).toHaveBeenCalledWith('saved-session-open'))
    expect(api.turns.value).toHaveLength(0)
    expect(api.activeProactiveCard.value).toBeNull()
    expect(hasSeenProactiveNotice('doc-1', notice.fingerprint)).toBe(false)

    sessionGate.resolve({
      reply: '历史回答',
      history: [
        { role: 'user', text: '之前的问题' },
        { role: 'assistant', text: '历史回答' },
      ],
      sessionId: 'saved-session-open',
    } as never)
    await vi.waitFor(() => expect(api.activeProactiveCard.value).not.toBeNull())
    expect(api.turns.value.map((t: { text: string }) => t.text)).toEqual(['之前的问题', '历史回答'])
    expect(api.activeProactiveCard.value?.markdown).toContain('住院医师紧急事项提醒')
    expect(api.activeProactiveCard.value?.actions.map((a: { navigateTo: string }) => a.navigateTo))
      .toEqual(['/handover?status=UNACKED', '/emr?category=INPATIENT&encounterId=enc-1&recordId=r-ret-h'])
    expect(api.pendingAction.value).toBeNull()
    expect(hasSeenProactiveNotice('doc-1', notice.fingerprint)).toBe(true)
    app.unmount()
  })

  it('手动 switchSession 异步进行中收到主动播报返回 accepted=false，不写入且不误标已读', async () => {
    const sessionGate = deferred<Awaited<ReturnType<typeof assistantApi.openAssistantSession>>>()
    vi.spyOn(assistantApi, 'openAssistantSession').mockReturnValue(sessionGate.promise)
    const { app, api } = mountAssistant('INPATIENT')
    await nextTick()

    const switching = api.switchSession('manual-session')
    await nextTick()
    const notice = buildProactiveUrgentBriefing({
      userId: 'doc-1',
      roles: ['RESIDENT'],
      workspace: 'INPATIENT',
      criticalAlerts: [makeCritical({ alertId: 'c-race', itemName: '血钾' })],
      now: NOW,
    })!
    expect(dispatchProactiveNotice(notice)).toBe(false)
    expect(api.turns.value).toHaveLength(0)
    expect(hasSeenProactiveNotice('doc-1', notice.fingerprint)).toBe(false)

    sessionGate.resolve({
      reply: '历史回答',
      history: [{ role: 'assistant', text: '历史回答' }],
      sessionId: 'manual-session',
    } as never)
    await switching
    await nextTick()
    expect(api.turns.value.map((t: { text: string }) => t.text)).toEqual(['历史回答'])
    expect(api.turns.value.some((t: { text: string }) => t.text.includes('紧急'))).toBe(false)
    expect(api.activeProactiveCard.value).toBeNull()
    expect(hasSeenProactiveNotice('doc-1', notice.fingerprint)).toBe(false)
    app.unmount()
  })

  it('刷新新增病历：collectAndEmitProactiveBriefing 读取更新后的 qcRows 生成新指纹并再次播报', async () => {
    const { app, api } = mountAssistant('INPATIENT')
    await nextTick()
    let rows: QcRow[] = [makeQcRow({ recordId: 'r-ret-1', status: 'RETURNED_QC', qcReturnReason: '缺签名' })]
    const first = await collectAndEmitProactiveBriefing({
      userId: 'doc-1',
      roles: ['ATTENDING'],
      workspace: 'INPATIENT',
      wardIds: ['101'],
      encounterIds: [],
      criticalAlerts: [],
      getQcRows: () => rows,
    })
    expect(first).toBe(true)
    expect(api.activeProactiveCard.value?.markdown).toContain('缺签名')

    const ensure = vi.fn(async () => {
      rows = [...rows, makeQcRow({ recordId: 'r-ret-2', status: 'RETURNED_QC', qcReturnReason: '主诉缺失' })]
    })
    const second = await collectAndEmitProactiveBriefing({
      userId: 'doc-1',
      roles: ['ATTENDING'],
      workspace: 'INPATIENT',
      wardIds: ['101'],
      encounterIds: [],
      criticalAlerts: [],
      getQcRows: () => rows,
      ensureQcRowsLoaded: ensure,
      forceReloadQc: true,
    })
    expect(ensure).toHaveBeenCalledTimes(1)
    expect(second).toBe(true)
    expect(api.turns.value).toHaveLength(0)
    expect(api.activeProactiveCard.value?.markdown).toContain('主诉缺失')
    expect(api.activeProactiveCard.value?.markdown).toContain('缺签名')
    app.unmount()
  })

  it('跨路由保留紧急卡片：点击第 1 个入口后卸载重挂载仍保留第 2 个入口，逐项消费后自动清空', async () => {
    const first = mountAssistant('INPATIENT')
    await nextTick()
    const notice = buildProactiveUrgentBriefing({
      userId: 'doc-1',
      roles: ['DOCTOR', 'RESIDENT'],
      workspace: 'INPATIENT',
      criticalAlerts: [makeCritical({ alertId: 'c-persist', itemName: '血钾' })],
      qcRows: [makeQcRow({ recordId: 'r-persist', status: 'RETURNED_QC', qcReturnReason: '缺签名' })],
      now: NOW,
    })!
    expect(dispatchProactiveNotice(notice)).toBe(true)
    expect(first.api.activeProactiveCard.value?.actions.map((a: { navigateTo: string }) => a.navigateTo))
      .toEqual(['/handover?status=UNACKED', '/emr?category=INPATIENT&encounterId=enc-1&recordId=r-persist'])

    await first.api.runProactiveAction(first.api.activeProactiveCard.value!.actions[0])
    expect(routerMock.push).toHaveBeenCalledWith('/handover?status=UNACKED')
    expect(first.api.activeProactiveCard.value?.actions.map((a: { navigateTo: string }) => a.navigateTo))
      .toEqual(['/emr?category=INPATIENT&encounterId=enc-1&recordId=r-persist'])
    expect(first.api.activeProactiveCard.value?.markdown).toContain('血钾')

    // 模拟路由跳转：旧页面组件卸载，目标页挂载新的 UnifiedAiAssistant/usePersonalAssistant 实例
    first.app.unmount()
    vi.spyOn(assistantApi, 'openAssistantSession').mockResolvedValue({
      reply: '查看患者信息的历史回答',
      history: [
        { role: 'user', text: '查看患者信息' },
        { role: 'assistant', text: '查看患者信息的历史回答' },
      ],
      sessionId: 'history-session',
    } as never)
    // 模拟路由切页重建组件：复用同一登录态（不重新 setSession，避免触发重新登录缓存清理策略）
    const second = mountAssistant('INPATIENT', { pinia: first.pinia, configureAuth: false })
    await nextTick()
    // 新实例加载历史会话也不会覆盖跨路由共享的紧急卡片
    await second.api.switchSession('history-session')
    await nextTick()
    expect(second.api.turns.value.map((t: { text: string }) => t.text)).toEqual(['查看患者信息', '查看患者信息的历史回答'])
    expect(second.api.activeProactiveCard.value?.title).toContain('住院医师')
    expect(second.api.activeProactiveCard.value?.markdown).toContain('血钾')
    expect(second.api.activeProactiveCard.value?.actions.map((a: { navigateTo: string }) => a.navigateTo))
      .toEqual(['/emr?category=INPATIENT&encounterId=enc-1&recordId=r-persist'])

    // 继续点击第 2 个入口：所有动作处理完毕，卡片自动清空
    await second.api.runProactiveAction(second.api.activeProactiveCard.value!.actions[0])
    expect(routerMock.push).toHaveBeenCalledWith('/emr?category=INPATIENT&encounterId=enc-1&recordId=r-persist')
    expect(second.api.activeProactiveCard.value).toBeNull()
    second.app.unmount()
  })

  it('切换 userId / 门诊 / 管理员时不泄露共享紧急卡片', async () => {
    const { app, api } = mountAssistant('INPATIENT')
    await nextTick()
    const notice = buildProactiveUrgentBriefing({
      userId: 'doc-1',
      roles: ['DOCTOR', 'RESIDENT'],
      workspace: 'INPATIENT',
      criticalAlerts: [makeCritical()],
      now: NOW,
    })!
    expect(dispatchProactiveNotice(notice)).toBe(true)
    expect(api.activeProactiveCard.value).not.toBeNull()

    // 直接修改响应式 auth 状态模拟计算属性校验（不触发 setSession 的缓存清理策略）
    const setAuthState = (overrides: Record<string, unknown>) => {
      const store = api.auth as unknown as Record<string, unknown>
      Object.assign(store, {
        userId: 'doc-1',
        username: 'demo_resident',
        roles: ['DOCTOR', 'RESIDENT'],
        token: 'tok',
        workspace: 'INPATIENT',
        ...overrides,
      })
    }
    // 不同 userId：不可见，不泄露其他用户播报
    setAuthState({ userId: 'doc-2', username: 'demo_other' })
    expect(api.activeProactiveCard.value).toBeNull()
    // 恢复本人住院角色可见
    setAuthState({})
    expect(api.activeProactiveCard.value?.userId).toBe('doc-1')
    // 门诊工作站不可见
    setAuthState({ workspace: 'OUTPATIENT' })
    expect(api.activeProactiveCard.value).toBeNull()
    // 管理员不可见
    setAuthState({ roles: ['ADMIN'] })
    expect(api.activeProactiveCard.value).toBeNull()
    // 恢复后仍可见，可手动关闭
    setAuthState({})
    expect(api.activeProactiveCard.value).not.toBeNull()
    api.dismissProactiveCard()
    expect(api.activeProactiveCard.value).toBeNull()
    app.unmount()
  })

  it('UnifiedAiAssistant 渲染独立主动紧急播报卡片（标题/关闭/安全 Markdown/剩余入口/减弱动效）', () => {
    const source = readFileSync(resolve(__dirname, '../components/UnifiedAiAssistant.vue'), 'utf8')
    expect(source).toContain('activeProactiveCard')
    expect(source).toContain('class="ai-proactive-card"')
    expect(source).toContain('aria-label="关闭紧急提醒"')
    expect(source).toContain('@click="dismissProactiveCard"')
    expect(source).toContain('renderSafeMarkdown(sanitizeDisplayText(activeProactiveCard.markdown))')
    expect(source).toContain('v-for="action in activeProactiveCard.actions"')
    expect(source).toContain('@click="runProactiveAction(action)"')
    expect(source).toContain('turns.length === 0 && !loading && !activeProactiveCard')
    expect(source).toContain('prefers-reduced-motion: reduce')
  })

  it('auth.clearSession() 清空已读指纹与共享紧急卡片', async () => {
    const { app, api } = mountAssistant('INPATIENT')
    await nextTick()
    const notice = buildProactiveUrgentBriefing({
      userId: 'doc-1',
      roles: ['DOCTOR', 'RESIDENT'],
      workspace: 'INPATIENT',
      criticalAlerts: [makeCritical({ alertId: 'c-logout', itemName: '血钾' })],
      now: NOW,
    })!
    expect(dispatchProactiveNotice(notice)).toBe(true)
    markProactiveNoticeSeen('doc-1', notice.fingerprint)
    expect(hasSeenProactiveNotice('doc-1', notice.fingerprint)).toBe(true)
    expect(api.activeProactiveCard.value).not.toBeNull()
    expect(useActiveProactiveBriefing().value?.userId).toBe('doc-1')

    api.auth.clearSession()
    expect(hasSeenProactiveNotice('doc-1', notice.fingerprint)).toBe(false)
    expect(useActiveProactiveBriefing().value).toBeNull()
    expect(api.activeProactiveCard.value).toBeNull()
    app.unmount()
  })

  it('auth.setSession() 重新登录或切换角色清空指纹与旧卡片，同批未签收危急值可再次自动弹出', async () => {
    const { app, api } = mountAssistant('INPATIENT')
    await nextTick()
    const notice = buildProactiveUrgentBriefing({
      userId: 'doc-1',
      roles: ['DOCTOR', 'RESIDENT'],
      workspace: 'INPATIENT',
      criticalAlerts: [makeCritical({ alertId: 'c-relogin', itemName: '血钾' })],
      now: NOW,
    })!
    expect(dispatchProactiveNotice(notice)).toBe(true)
    markProactiveNoticeSeen('doc-1', notice.fingerprint)
    expect(hasSeenProactiveNotice('doc-1', notice.fingerprint)).toBe(true)
    expect(api.activeProactiveCard.value).not.toBeNull()

    // 同用户重新登录：清空已读指纹与旧卡片
    api.auth.setSession({
      userId: 'doc-1',
      username: 'demo_resident',
      roles: ['DOCTOR', 'RESIDENT'],
      token: 'tok-relogin',
      wardIds: ['101'],
      workspace: 'INPATIENT',
    })
    expect(hasSeenProactiveNotice('doc-1', notice.fingerprint)).toBe(false)
    expect(useActiveProactiveBriefing().value).toBeNull()
    expect(api.activeProactiveCard.value).toBeNull()

    // 重新登录后同批危急值可再次自动弹出（不会被旧指纹去重拦截）
    expect(dispatchProactiveNotice(notice)).toBe(true)
    markProactiveNoticeSeen('doc-1', notice.fingerprint)
    expect(api.activeProactiveCard.value?.markdown).toContain('血钾')
    expect(hasSeenProactiveNotice('doc-1', notice.fingerprint)).toBe(true)

    // 切换角色（例如切换为护士长）：再次清空指纹与旧卡片
    api.auth.setSession({
      userId: 'doc-1',
      username: 'demo_head_nurse',
      roles: ['HEAD_NURSE'],
      token: 'tok-role-switch',
      wardIds: ['101'],
      workspace: 'INPATIENT',
    })
    expect(hasSeenProactiveNotice('doc-1', notice.fingerprint)).toBe(false)
    expect(useActiveProactiveBriefing().value).toBeNull()
    expect(api.activeProactiveCard.value).toBeNull()
    app.unmount()
  })

  it('所有紧急项处理完毕采集为空时自动清空当前用户旧卡片，且不影响其他 userId 卡片', async () => {
    const { app, api } = mountAssistant('INPATIENT')
    await nextTick()
    const notice = buildProactiveUrgentBriefing({
      userId: 'doc-1',
      roles: ['DOCTOR', 'RESIDENT'],
      workspace: 'INPATIENT',
      criticalAlerts: [makeCritical({ alertId: 'c-resolved', itemName: '血钾' })],
      now: NOW,
    })!
    expect(dispatchProactiveNotice(notice)).toBe(true)
    expect(api.activeProactiveCard.value).not.toBeNull()

    // 当前用户已无未处理紧急项：采集 notice===null 自动消卡
    const emittedEmpty = await collectAndEmitProactiveBriefing({
      userId: 'doc-1',
      roles: ['RESIDENT'],
      workspace: 'INPATIENT',
      wardIds: ['101'],
      encounterIds: [],
      criticalAlerts: [],
      getQcRows: () => [],
    })
    expect(emittedEmpty).toBe(false)
    expect(useActiveProactiveBriefing().value).toBeNull()
    expect(api.activeProactiveCard.value).toBeNull()

    // 其他 userId 的旧卡片不受当前用户空采集影响
    const otherNotice = buildProactiveUrgentBriefing({
      userId: 'other-doc',
      roles: ['RESIDENT'],
      workspace: 'INPATIENT',
      criticalAlerts: [makeCritical({ alertId: 'c-other', itemName: '血钾' })],
      now: NOW,
    })!
    setActiveProactiveBriefing(otherNotice)
    expect(useActiveProactiveBriefing().value?.userId).toBe('other-doc')
    const emittedForDoc1 = await collectAndEmitProactiveBriefing({
      userId: 'doc-1',
      roles: ['RESIDENT'],
      workspace: 'INPATIENT',
      wardIds: ['101'],
      encounterIds: [],
      criticalAlerts: [],
      getQcRows: () => [],
    })
    expect(emittedForDoc1).toBe(false)
    expect(useActiveProactiveBriefing().value?.userId).toBe('other-doc')
    expect(api.activeProactiveCard.value).toBeNull()
    app.unmount()
  })

  it('已有卡片时采集接口 reject 或 criticalAlertsFailed=true 保留原卡片与已读指纹，不误清', async () => {
    const { app, api } = mountAssistant('INPATIENT')
    await nextTick()
    const alert = makeCritical({ alertId: 'c-keep', itemName: '血钾' })
    const created = await collectAndEmitProactiveBriefing({
      userId: 'doc-1',
      roles: ['RESIDENT'],
      workspace: 'INPATIENT',
      wardIds: ['101'],
      encounterIds: [],
      criticalAlerts: [alert],
      getQcRows: () => [],
    })
    expect(created).toBe(true)
    const originalFp = useActiveProactiveBriefing().value?.fingerprint
    expect(originalFp).toBeTruthy()
    expect(hasSeenProactiveNotice('doc-1', originalFp!)).toBe(true)
    expect(api.activeProactiveCard.value?.markdown).toContain('血钾')

    // criticalAlertsFailed=true：即使 criticalAlerts 为空（build notice=null）也不得清卡/清指纹
    const failedFlag = await collectAndEmitProactiveBriefing({
      userId: 'doc-1',
      roles: ['RESIDENT'],
      workspace: 'INPATIENT',
      wardIds: ['101'],
      encounterIds: [],
      criticalAlerts: [],
      criticalAlertsFailed: true,
      getQcRows: () => [],
    })
    expect(failedFlag).toBe(false)
    expect(useActiveProactiveBriefing().value?.fingerprint).toBe(originalFp)
    expect(api.activeProactiveCard.value?.markdown).toContain('血钾')
    expect(hasSeenProactiveNotice('doc-1', originalFp!)).toBe(true)

    // 采集接口 rejected（ensureQcRowsLoaded 失败）同样视为采集不完整，保留原卡片
    const ensureReject = vi.fn(() => Promise.reject(new Error('qc down')))
    const rejected = await collectAndEmitProactiveBriefing({
      userId: 'doc-1',
      roles: ['RESIDENT'],
      workspace: 'INPATIENT',
      wardIds: ['101'],
      encounterIds: [],
      criticalAlerts: [],
      getQcRows: () => [],
      ensureQcRowsLoaded: ensureReject,
      forceReloadQc: true,
    })
    expect(ensureReject).toHaveBeenCalledTimes(1)
    expect(rejected).toBe(false)
    expect(useActiveProactiveBriefing().value?.fingerprint).toBe(originalFp)
    expect(api.activeProactiveCard.value?.markdown).toContain('血钾')
    expect(hasSeenProactiveNotice('doc-1', originalFp!)).toBe(true)
    app.unmount()
  })

  it('全部采集成功且确实无紧急项时清卡并清指纹，后续同指纹再次出现可重新弹出', async () => {
    const { app, api } = mountAssistant('INPATIENT')
    await nextTick()
    const alert = makeCritical({ alertId: 'c-recover', itemName: '血钾' })
    const first = await collectAndEmitProactiveBriefing({
      userId: 'doc-1',
      roles: ['RESIDENT'],
      workspace: 'INPATIENT',
      wardIds: ['101'],
      encounterIds: [],
      criticalAlerts: [alert],
      getQcRows: () => [],
    })
    expect(first).toBe(true)
    const fingerprint = useActiveProactiveBriefing().value?.fingerprint
    expect(fingerprint).toBeTruthy()
    expect(hasSeenProactiveNotice('doc-1', fingerprint!)).toBe(true)

    // 全部成功且无未处理紧急项：清卡同时清该用户指纹
    const empty = await collectAndEmitProactiveBriefing({
      userId: 'doc-1',
      roles: ['RESIDENT'],
      workspace: 'INPATIENT',
      wardIds: ['101'],
      encounterIds: [],
      criticalAlerts: [],
      getQcRows: () => [],
    })
    expect(empty).toBe(false)
    expect(useActiveProactiveBriefing().value).toBeNull()
    expect(api.activeProactiveCard.value).toBeNull()
    expect(hasSeenProactiveNotice('doc-1', fingerprint!)).toBe(false)

    // 后续同指纹紧急项再次出现时不被旧指纹抑制，可重新弹出
    const again = await collectAndEmitProactiveBriefing({
      userId: 'doc-1',
      roles: ['RESIDENT'],
      workspace: 'INPATIENT',
      wardIds: ['101'],
      encounterIds: [],
      criticalAlerts: [alert],
      getQcRows: () => [],
    })
    expect(again).toBe(true)
    expect(api.activeProactiveCard.value?.markdown).toContain('血钾')
    expect(useActiveProactiveBriefing().value?.fingerprint).toBe(fingerprint)
    expect(hasSeenProactiveNotice('doc-1', fingerprint!)).toBe(true)
    app.unmount()
  })

  it('部分采集失败时即使采集到新紧急项也不覆盖当前用户已有完整卡片', async () => {
    const { app, api } = mountAssistant('INPATIENT')
    await nextTick()
    const rows: QcRow[] = [makeQcRow({ recordId: 'r-complete', status: 'RETURNED_QC', qcReturnReason: '缺签名' })]
    const first = await collectAndEmitProactiveBriefing({
      userId: 'doc-1',
      roles: ['ATTENDING'],
      workspace: 'INPATIENT',
      wardIds: ['101'],
      encounterIds: [],
      criticalAlerts: [makeCritical({ alertId: 'c-old', itemName: '血钾' })],
      getQcRows: () => rows,
    })
    expect(first).toBe(true)
    const originalFp = useActiveProactiveBriefing().value?.fingerprint
    expect(api.activeProactiveCard.value?.markdown).toContain('血钾')
    expect(api.activeProactiveCard.value?.markdown).toContain('缺签名')

    // 部分失败（QC 刷新失败）但危急值采集到新项（notice 非空）：不得覆盖已有完整卡片
    const ensureReject = vi.fn(() => Promise.reject(new Error('qc partial down')))
    const partial = await collectAndEmitProactiveBriefing({
      userId: 'doc-1',
      roles: ['ATTENDING'],
      workspace: 'INPATIENT',
      wardIds: ['101'],
      encounterIds: [],
      criticalAlerts: [makeCritical({ alertId: 'c-new', itemName: '肌钙蛋白I' })],
      getQcRows: () => rows,
      ensureQcRowsLoaded: ensureReject,
      forceReloadQc: true,
    })
    expect(ensureReject).toHaveBeenCalledTimes(1)
    expect(partial).toBe(false)
    expect(useActiveProactiveBriefing().value?.fingerprint).toBe(originalFp)
    expect(api.activeProactiveCard.value?.markdown).toContain('血钾')
    expect(api.activeProactiveCard.value?.markdown).toContain('缺签名')
    expect(api.activeProactiveCard.value?.markdown).not.toContain('肌钙蛋白I')
    expect(hasSeenProactiveNotice('doc-1', originalFp!)).toBe(true)
    app.unmount()
  })

  it('门诊工作站收到主动提醒时不弹出', async () => {
    const { app, api } = mountAssistant('OUTPATIENT')
    await nextTick()

    const notice = buildProactiveUrgentBriefing({
      roles: ['RESIDENT'],
      workspace: 'INPATIENT',
      criticalAlerts: [makeCritical()],
      now: NOW,
    })!

    expect(dispatchProactiveNotice(notice)).toBe(false)
    expect(api.open.value).toBe(false)
    expect(api.turns.value).toHaveLength(0)

    app.unmount()
  })
})

describe('危急值/入院队列统一排序（第二批）', () => {
  beforeEach(() => {
    resetProactiveNoticeSeen()
    clearActiveProactiveBriefing()
    vi.stubGlobal('window', new EventTarget())
  })

  afterEach(() => {
    vi.restoreAllMocks()
    vi.unstubAllGlobals()
  })

  it('危急值：已升级/超时未签收优先 → 截止升序 → 上报升序，与后端队列一致', () => {
    const sorted = sortCriticalAlerts([
      makeCritical({ alertId: '1', escalated: false, reportedAt: '2026-12-25T09:50:00Z', deadlineAt: '2026-12-25T12:00:00Z' }),
      makeCritical({ alertId: '5', escalated: false, reportedAt: '2026-12-25T09:55:00Z', deadlineAt: '2026-12-25T11:00:00Z' }),
      makeCritical({ alertId: '3', escalated: false, reportedAt: '2026-12-25T09:00:00Z', deadlineAt: '2026-12-25T09:50:00Z' }),
      makeCritical({ alertId: '6', escalated: false, reportedAt: '2026-12-25T09:40:00Z', deadlineAt: '2026-12-25T11:00:00Z' }),
      makeCritical({ alertId: '2', escalated: true, reportedAt: '2026-12-25T08:00:00Z', deadlineAt: '2026-12-25T09:30:00Z' }),
      makeCritical({ alertId: '9', status: 'ACKED', escalated: true, deadlineAt: '2026-12-25T07:00:00Z' }),
    ], NOW)
    // 2 已升级 → 3 超时未升级 → 6/5 同截止按上报升序 → 1；已签收不进播报
    expect(sorted.map((item) => item.alertId)).toEqual(['2', '3', '6', '5', '1'])
  })

  it('入院申请：绿通 → 急诊 → 加急 → 普通，同级提交升序', () => {
    const base = { status: 'SUBMITTED', greenChannel: false }
    const sorted = sortAdmissionApplications([
      makeApplication({ ...base, applicationId: 'normal-early', sourceType: 'OUTPATIENT', priority: 'NORMAL', submittedAt: '2026-12-25T08:00:00Z', createdAt: '2026-12-25T08:00:00Z' }),
      makeApplication({ ...base, applicationId: 'green', sourceType: 'EMERGENCY', priority: 'NORMAL', greenChannel: true, submittedAt: '2026-12-25T09:00:00Z', createdAt: '2026-12-25T09:00:00Z' }),
      makeApplication({ ...base, applicationId: 'urgent', sourceType: 'OUTPATIENT', priority: 'URGENT', submittedAt: '2026-12-25T07:00:00Z', createdAt: '2026-12-25T07:00:00Z' }),
      makeApplication({ ...base, applicationId: 'src-emergency', sourceType: 'EMERGENCY', priority: 'NORMAL', submittedAt: '2026-12-25T08:30:00Z', createdAt: '2026-12-25T08:30:00Z' }),
      makeApplication({ ...base, applicationId: 'pri-emergency', sourceType: 'INTERNAL', priority: 'EMERGENCY', submittedAt: '2026-12-25T08:45:00Z', createdAt: '2026-12-25T08:45:00Z' }),
    ])
    expect(sorted.map((item) => item.applicationId)).toEqual([
      'green', 'src-emergency', 'pri-emergency', 'urgent', 'normal-early',
    ])
  })

  it('播报采集逐页拉全量待接收申请，第二页绿通不被截断且排序后置顶', async () => {
    const urgentPage = Array.from({ length: 100 }, (_, i) => makeApplication({
      applicationId: `urgent-${i}`,
      applyNo: `ADM-U${i}`,
      sourceType: 'OUTPATIENT',
      priority: 'URGENT',
      greenChannel: false,
      submittedAt: '2026-12-25T08:00:00Z',
      createdAt: '2026-12-25T08:00:00Z',
    }))
    const green = makeApplication({
      applicationId: 'green-late',
      applyNo: 'ADM-GREEN',
      sourceType: 'EMERGENCY',
      priority: 'NORMAL',
      greenChannel: true,
      submittedAt: '2026-12-25T09:30:00Z',
      createdAt: '2026-12-25T09:30:00Z',
    })
    const fetchSpy = vi.spyOn(admissionApi, 'fetchApplications').mockImplementation(async (query) => {
      const page = query?.page ?? 1
      return {
        items: page === 1 ? urgentPage : [green],
        total: 101,
        page,
        size: query?.size ?? 100,
        pages: 2,
      }
    })
    let capturedMarkdown = ''
    const listener = (event: Event) => {
      const detail = (event as CustomEvent).detail
      detail.accepted = true
      capturedMarkdown = detail.payload.markdown
    }
    window.addEventListener(PROACTIVE_NOTICE_EVENT, listener)
    try {
      const emitted = await collectAndEmitProactiveBriefing({
        userId: 'chief-queue-order',
        roles: ['CHIEF'],
        workspace: 'INPATIENT',
        wardIds: ['101'],
        encounterIds: [],
        emptyBedCount: 3,
        criticalAlerts: [],
        getQcRows: () => [],
      })
      expect(fetchSpy).toHaveBeenCalledTimes(2)
      expect(fetchSpy).toHaveBeenCalledWith({ status: 'SUBMITTED', page: 1, size: 100 })
      expect(fetchSpy).toHaveBeenCalledWith({ status: 'SUBMITTED', page: 2, size: 100 })
      expect(emitted).toBe(true)
      const markdown = capturedMarkdown
      expect(markdown).toContain('待裁决入院申请（101 份）')
      // 先全量排序再截取前 5：第二页的绿通必须排在第一行
      expect(markdown).toContain('1. **ADM-GREEN**')
      expect(markdown).toContain('另有 **96 份**')
    } finally {
      window.removeEventListener(PROACTIVE_NOTICE_EVENT, listener)
      fetchSpy.mockRestore()
      clearActiveProactiveBriefing()
      resetProactiveNoticeSeen()
    }
  })
})
