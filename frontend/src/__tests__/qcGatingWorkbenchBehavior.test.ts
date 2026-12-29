import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { createPinia, setActivePinia } from 'pinia'
import * as configApi from '../api/config'
import * as encounterApi from '../api/encounters'
import * as emrApi from '../api/emr'
import type { EmrConflict, EmrRecord } from '../api/emr'
import { rolePermissions } from '../composables/useRolePermissions'
import { useAuthStore } from '../stores/auth'
import {
  QC_DUE_WARNING_HOURS,
  filterQcRows,
  qcDefects,
  qcDueLabel,
  qcDueState,
  qcGateLabel,
  qcGateStatus,
  qcGatingSummary,
  qcLevelLabel,
  qcLevelOf,
  qcReturnBlockedReason,
  useQualityControl,
  type QcRow,
} from '../composables/useQualityControl'

const NOW = Date.parse('2026-12-23T08:00:00Z')

function rowOf(overrides: Partial<QcRow> = {}): QcRow {
  return {
    encounterId: 'E1',
    inpatientNo: 'IP-20261223-1001',
    patientId: '10001',
    wardId: 'W001',
    recordId: 'R1',
    recordNo: 'EMR-20261223-1201',
    recordType: 'ADMISSION',
    title: '入院记录',
    status: 'SIGNED',
    unresolvedConflicts: 0,
    version: 1,
    qcRevisionNotice: false,
    ...overrides,
  }
}

function pageOf<T>(items: T[]) {
  return { items, page: 1, size: 50, total: items.length, pages: items.length ? 1 : 0 }
}

function recordOf(overrides: Partial<EmrRecord> = {}): EmrRecord {
  return {
    recordId: 'R1',
    recordNo: 'EMR-20261223-1201',
    emrCategory: 'INPATIENT',
    encounterId: 'E1',
    registrationId: null,
    patientId: '10001',
    recordType: 'ADMISSION',
    title: '入院记录',
    recordDate: '2026-12-23',
    recordSeq: 1,
    templateId: '1',
    templateVersion: '1.0',
    authorDoctorId: '3001',
    departmentId: '1001',
    status: 'SIGNED',
    reviewStage: 'SIGNED',
    dueRule: '入院24小时完成',
    dueAt: '2026-12-24T08:00:00Z',
    qcStatus: 'ON_TIME',
    qcReturnReason: null,
    qcRevisionNotice: false,
    currentVersionId: 'V1',
    creationSource: 'MANUAL',
    signedAt: '2026-12-23T07:00:00Z',
    signedBy: '3001',
    archivedAt: null,
    version: 2,
    createdAt: '2026-12-23T06:00:00Z',
    ...overrides,
  }
}

function conflictOf(overrides: Partial<EmrConflict> = {}): EmrConflict {
  return {
    conflictId: 'C1',
    recordId: 'R1',
    versionId: 'V1',
    sectionCode: 'diagnosis',
    wrongText: '错误表述',
    sourceLabel: '检验',
    actualFact: '真实结果',
    suggestedFix: '建议修正',
    resolved: false,
    resolvedBy: null,
    resolvedAt: null,
    createdAt: '2026-12-23T06:00:00Z',
    ...overrides,
  }
}

function sourceOf(relativePath: string): string {
  return readFileSync(resolve(__dirname, relativePath), 'utf8')
}

describe('QC gating workbench behavior', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    vi.restoreAllMocks()
  })

  afterEach(() => {
    vi.restoreAllMocks()
  })

  it('derives gate/due/defect/level labels and gating summary at boundaries', () => {
    const returned = rowOf({
      recordId: 'R-RET',
      status: 'RETURNED_QC',
      reviewStage: 'RETURNED_QC',
      unresolvedConflicts: 2,
      dueAt: '2026-12-23T05:00:00Z',
      qcStatus: 'OVERDUE',
    })
    const pending = rowOf({
      recordId: 'R-PENDING',
      status: 'PENDING_SIGN',
      reviewStage: 'ATTENDING_REVIEW',
      dueAt: '2026-12-23T12:00:00Z',
      qcStatus: 'ON_TIME',
    })
    const archived = rowOf({
      recordId: 'R-ARCH',
      status: 'ARCHIVED',
      reviewStage: 'ARCHIVED',
      dueAt: '2026-12-23T20:00:00Z',
      qcStatus: 'ON_TIME',
    })
    const noDue = rowOf({ recordId: 'R-NODUE', dueAt: null, qcStatus: 'ON_TIME' })
    const invalidDue = rowOf({ recordId: 'R-BAD-DUE', dueAt: 'not-a-date', qcStatus: 'WARNING' })

    expect(qcGateStatus(returned)).toBe('BLOCKED')
    expect(qcGateLabel('READY_FOR_REVIEW')).toBe('门控通过')
    expect(qcGateLabel('REVIEW_REQUIRED')).toBe('需人工复核')
    expect(qcGateLabel('BLOCKED')).toBe('阻断拦截')
    expect(qcGateStatus(pending)).toBe('REVIEW_REQUIRED')
    expect(qcGateStatus(rowOf({ status: 'DRAFT', reviewStage: 'RESIDENT_DRAFT' }))).toBe('REVIEW_REQUIRED')
    expect(qcGateStatus(rowOf({ qcRevisionNotice: true }))).toBe('REVIEW_REQUIRED')
    expect(qcGateStatus(archived)).toBe('READY_FOR_REVIEW')

    expect(qcDueState(returned, NOW)).toBe('OVERDUE')
    expect(qcDueLabel(returned, NOW)).toBe('已超时 3h')
    expect(qcDueState(pending, NOW)).toBe('WARNING')
    expect(qcDueLabel(pending, NOW)).toBe('剩余 4h')
    expect(qcDueState(archived, NOW)).toBe('ON_TIME')
    expect(qcDueLabel(archived, NOW)).toBe('已归档')
    expect(qcDueState(noDue, NOW)).toBe('ON_TIME')
    expect(qcDueLabel(noDue, NOW)).toBe('未设时限')
    expect(qcDueState(invalidDue, NOW)).toBe('WARNING')
    expect(qcDueLabel(invalidDue, NOW)).toBe('临期')
    expect(qcDueLabel(rowOf({ qcStatus: 'OVERDUE', dueAt: null }), NOW)).toBe('已超时')

    // qcStatus=OVERDUE 优先于未来 dueAt，绝不能展示“剩余 Xh”
    const overdueFlagFuture = rowOf({
      recordId: 'R-OVD-FUTURE',
      status: 'SIGNED',
      dueAt: '2026-12-23T12:00:00Z',
      qcStatus: 'OVERDUE',
    })
    expect(qcDueState(overdueFlagFuture, NOW)).toBe('OVERDUE')
    expect(qcDueLabel(overdueFlagFuture, NOW)).toBe('已超时')
    expect(qcDueLabel(overdueFlagFuture, NOW)).not.toContain('剩余')

    const exactWarningMs = NOW + QC_DUE_WARNING_HOURS * 3600_000
    const exactWarning = rowOf({ dueAt: new Date(exactWarningMs).toISOString() })
    expect(qcDueState(exactWarning, NOW)).toBe('WARNING')
    expect(qcDueState(exactWarning, new Date(NOW))).toBe('WARNING')
    const justOutside = rowOf({ dueAt: new Date(exactWarningMs + 1000).toISOString() })
    expect(qcDueState(justOutside, NOW)).toBe('ON_TIME')
    expect(qcDueLabel(rowOf({ dueAt: new Date(NOW - 30 * 60_000).toISOString() }), NOW)).toBe('已超时 1h')

    expect(qcDefects(returned, NOW)).toEqual([
      { text: '书写超时', tone: 'danger' },
      { text: '质控已退回', tone: 'danger' },
      { text: '跨源冲突 2 处', tone: 'danger' },
    ])
    expect(qcDefects(pending, NOW)).toEqual([
      { text: '证据待复核', tone: 'warning' },
      { text: '时效临期', tone: 'warning' },
    ])
    expect(qcDefects(archived, NOW)).toEqual([])
    expect(qcLevelOf(returned, NOW)).toBe('DEFECT')
    expect(qcLevelOf(pending, NOW)).toBe('WARNING')
    expect(qcLevelOf(archived, NOW)).toBe('OK')
    expect(qcLevelLabel('OK')).toBe('合规通过')
    expect(qcLevelLabel('WARNING')).toBe('临期/复核')
    expect(qcLevelLabel('DEFECT')).toBe('缺陷/超时')

    const summary = qcGatingSummary([returned, pending, archived, noDue], NOW)
    expect(summary).toEqual({
      total: 4,
      onTimeRate: 75,
      overdueOrReturned: 1,
      warning: 1,
      conflictOrBlocked: 1,
      ok: 2,
      warningOnly: 1,
      defect: 1,
    })
    expect(qcGatingSummary([], NOW)).toEqual({
      total: 0,
      onTimeRate: 100,
      overdueOrReturned: 0,
      warning: 0,
      conflictOrBlocked: 0,
      ok: 0,
      warningOnly: 0,
      defect: 0,
    })
  })

  it('combines level/status/keyword/conflict filters without mutating input rows', () => {
    const rows = [
      rowOf({ recordId: 'R-RET', title: '入院记录', status: 'RETURNED_QC', reviewStage: 'RETURNED_QC', unresolvedConflicts: 1 }),
      rowOf({ recordId: 'R-DRAFT', title: '首次病程', status: 'PENDING_SIGN', reviewStage: 'ATTENDING_REVIEW' }),
      rowOf({ recordId: 'R-ARCH', title: '日常病程', status: 'ARCHIVED', reviewStage: 'ARCHIVED' }),
    ]
    const snapshot = rows.map((row) => ({ ...row }))
    const base = { status: '', keyword: '', onlyConflicts: false }

    expect(filterQcRows(rows, { ...base, keyword: '   ' }).map((row) => row.recordId))
      .toEqual(['R-RET', 'R-DRAFT', 'R-ARCH'])
    expect(filterQcRows(rows, { ...base, level: 'DEFECT' }).map((row) => row.recordId))
      .toEqual(['R-RET'])
    expect(filterQcRows(rows, {
      ...base,
      status: 'ARCHIVED',
      keyword: '日常',
      onlyConflicts: false,
      level: 'OK',
    }).map((row) => row.recordId)).toEqual(['R-ARCH'])
    expect(filterQcRows(rows, {
      ...base,
      keyword: '入院',
      onlyConflicts: true,
      level: 'DEFECT',
    }).map((row) => row.recordId)).toEqual(['R-RET'])
    expect(filterQcRows(rows, { ...base, status: 'DRAFT' })).toEqual([])
    expect(rows).toEqual(snapshot)
    expect(rows.map((row) => row.recordId)).toEqual(['R-RET', 'R-DRAFT', 'R-ARCH'])
  })

  it('enriches /qc and embeds QcGatingPanel in workbench with permissions and navigation', () => {
    const qcView = sourceOf('../views/QualityControlView.vue')
    const home = sourceOf('../views/WorkbenchHomeView.vue')

    for (const token of [
      'qcKpis(qc.rows.value)',
      'qcMatchLabel(visible.value.length)',
      'qcReturnBlockedReason',
      'qc.returnRecord',
      'canQcReturnEmr',
      'openRecord',
      'qcGatingSummary',
      'qcGateStatus(',
      'qcGateLabel(',
      'qcDueLabel(',
      'qcDefects(',
      'qcLevelLabel(',
      'levelFilter',
      '质控门控',
      '准时合规率',
      '临期预警',
      '质量分布',
      '证据门控',
      '缺陷',
      '质控退回',
    ]) {
      expect(qcView).toContain(token)
    }
    expect(qcView).not.toMatch(/from ['"]@\/api/)
    expect(qcView).not.toContain('storageUri')

    expect(home).toMatch(/import QcGatingPanel from ['"]@\/components\/qc\/QcGatingPanel\.vue['"]/)
    expect(home).toMatch(/<QcGatingPanel[^>]*v-if="navQc &&/)
    expect(home).toContain(':can-return="canQcReturnEmr"')
    expect(home).toContain('@open="openQcRecord"')
    expect(home).toContain('@open-board=')
    expect(home).toContain('qcPanelRef')
    expect(home).toContain('qcPanelRef.value?.refresh()')
    expect(home).toContain('if (navQc.value)')
    expect(home).toContain('function openQcRecord(')
    expect(home).toContain("path: '/emr'")
    expect(home).toContain("category: 'INPATIENT'")
    expect(home).toContain('row.recordId')
    expect(home).toContain('emrEditorStore.adoptTrack(\'INPATIENT\')')
    expect(home).toContain('emrEditorStore.encounterId = row.encounterId')
    expect(home).toContain("import { listCriticalValues } from '@/api/clinicalSafety'")
    expect(home).not.toMatch(/from ['"]axios['"]/)
    expect(home).not.toContain("baseURL: ''")

    const refreshStart = home.indexOf('async function refreshAll()')
    const refreshEnd = home.indexOf('onMounted(', refreshStart)
    const refreshBlock = home.slice(refreshStart, refreshEnd)
    expect(refreshBlock).toContain('if (navQc.value)')
    expect(refreshBlock).toContain('qcPanelRef.value?.refresh()')
    expect(refreshBlock.indexOf('await loadCriticalAlerts()'))
      .toBeLessThan(refreshBlock.indexOf('qcPanelRef.value?.refresh()'))

    const openStart = home.indexOf('function openQcRecord(')
    const openEnd = home.indexOf('function navigateWithEncounter', openStart)
    const openBlock = home.slice(openStart, openEnd)
    expect(openBlock).toContain('workbench.encounters.value.find')
    expect(openBlock).toContain('inpatientContext.setCurrent({')
    expect(openBlock).toContain("path: '/emr'")
    expect(openBlock).toContain("category: 'INPATIENT'")
    expect(openBlock).toContain('encounterId: row.encounterId')
    expect(openBlock).toContain('recordId: row.recordId')

    expect(rolePermissions(['QC_OFFICER']).navQc).toBe(true)
    expect(rolePermissions(['RESIDENT']).navQc).toBe(true)
    expect(rolePermissions(['NURSE']).navQc).toBe(false)
    expect(rolePermissions(['NURSE']).canQcReturnEmr).toBe(false)
    expect(rolePermissions(['QC_OFFICER']).canQcReturnEmr).toBe(true)
  })

  it('keeps QcGatingPanel return validation, permission gating, refresh exposure and SSR-safe markup', () => {
    const panel = sourceOf('../components/qc/QcGatingPanel.vue')

    for (const token of [
      'useQualityControl',
      'qcGatingSummary',
      'qcGateStatus(',
      'qcGateLabel(',
      'qcDueLabel(',
      'qcDefects(',
      'qcLevelLabel(',
      'filterQcRows',
      'qcReturnBlockedReason',
      'returnRecord(',
      'defineExpose({ refresh })',
      'async function refresh()',
      'await qc.reload()',
      'canReturn',
      'canOpenBoard',
      '质控门控',
      '准时合规率',
      '临期预警',
      '证据门控',
      '质量分布',
      '缺陷',
      '打开病历',
      '质控退回',
      '打开质控看板',
      '刷新质控',
      '未找到匹配的质控病历',
      'open-board',
      'v-if="returnTarget"',
      'v-if="canReturn && (row.status === \'SIGNED\' || row.status === \'ARCHIVED\')"',
    ]) {
      expect(panel).toContain(token)
    }
    expect(panel).not.toContain('el-dialog')
    expect(panel).not.toContain('el-progress')
    expect(panel).not.toContain('el-statistic')
    expect(panel).not.toContain('el-empty')
    expect(panel).not.toMatch(/from ['"]@\/api/)
    expect(panel).not.toContain('storageUri')

    const askStart = panel.indexOf('function askReturn(row: QcRow)')
    const askEnd = panel.indexOf('function closeReturn()', askStart)
    expect(askStart).toBeGreaterThanOrEqual(0)
    expect(askEnd).toBeGreaterThan(askStart)
    const askBlock = panel.slice(askStart, askEnd)
    expect(askBlock).toContain("if (!props.canReturn || (row.status !== 'SIGNED' && row.status !== 'ARCHIVED'))")
    expect(askBlock).toContain('return')

    const submitStart = panel.indexOf('async function submitReturn()')
    const submitEnd = panel.indexOf('function dueClass', submitStart)
    expect(submitStart).toBeGreaterThanOrEqual(0)
    expect(submitEnd).toBeGreaterThan(submitStart)
    const submitBlock = panel.slice(submitStart, submitEnd)
    const guardAt = submitBlock.indexOf("if (!props.canReturn || !target || (target.status !== 'SIGNED' && target.status !== 'ARCHIVED'))")
    const blockedAt = submitBlock.indexOf('qcReturnBlockedReason(returnReason.value)')
    const returnAt = submitBlock.indexOf('qc.returnRecord(target, returnReason.value)')
    const closeAt = submitBlock.indexOf('closeReturn()')
    expect(guardAt).toBeGreaterThanOrEqual(0)
    expect(blockedAt).toBeGreaterThan(guardAt)
    expect(returnAt).toBeGreaterThan(blockedAt)
    expect(closeAt).toBeGreaterThan(returnAt)
    expect(submitBlock).toContain("safeMessage('warning', blocked)")
    expect(submitBlock).toContain('if (blocked)')
    expect(qcReturnBlockedReason('   ')).toBe('请填写退回原因')
    expect(qcReturnBlockedReason('依据不足')).toBe('')
  })

  it('maps new QC row fields during reload without adding requests and preserves notice only when requested', async () => {
    const auth = useAuthStore()
    auth.setSession({
      userId: '3001',
      username: 'demo_resident',
      roles: ['RESIDENT'],
      token: 'tok-qc',
      wardIds: ['W1'],
      departmentId: '1001',
      workspace: 'INPATIENT',
    })
    const wardsSpy = vi.spyOn(configApi, 'fetchWards').mockResolvedValue([{
      wardId: 'W1',
      wardCode: 'W1',
      wardName: '一病区',
      departmentId: 'D1',
      genderPolicy: 'MIXED',
      isolationSupported: false,
      status: 'ACTIVE',
    }])
    const encountersSpy = vi.spyOn(encounterApi, 'fetchEncounters').mockResolvedValue(pageOf([{
      encounterId: 'E1',
      inpatientNo: 'IP1',
      applicationId: 'A1',
      patientId: 'P1',
      status: 'IN_HOSPITAL',
      admittingDepartmentId: 'D1',
      wardId: 'W1',
      bedId: 'B1',
      admissionType: 'ELECTIVE',
      admissionDiagnosisName: '社区获得性肺炎',
      version: 1,
      createdAt: '2026-12-23T00:00:00Z',
    }]))
    const recordsSpy = vi.spyOn(emrApi, 'fetchInpatientRecords')
      .mockResolvedValue(pageOf([recordOf()]))
    const conflictsSpy = vi.spyOn(emrApi, 'fetchEmrConflicts').mockResolvedValue([
      conflictOf({ conflictId: 'C1', resolved: false }),
      conflictOf({ conflictId: 'C2', resolved: true }),
    ])

    const qc = useQualityControl()
    qc.notice.value = '既有退回通知'
    await qc.reload({ keepNotice: true })
    expect(qc.loading.value).toBe(false)
    expect(qc.errorMessage.value).toBe('')
    expect(qc.notice.value).toBe('既有退回通知')
    expect(qc.rows.value).toHaveLength(1)
    expect(qc.rows.value[0]).toMatchObject({
      encounterId: 'E1',
      inpatientNo: 'IP1',
      patientId: 'P1',
      wardId: 'W1',
      bedId: 'B1',
      diagnosis: '社区获得性肺炎',
      recordId: 'R1',
      recordNo: 'EMR-20261223-1201',
      recordType: 'ADMISSION',
      title: '入院记录',
      status: 'SIGNED',
      unresolvedConflicts: 1,
      version: 2,
      qcRevisionNotice: false,
      dueRule: '入院24小时完成',
      dueAt: '2026-12-24T08:00:00Z',
      qcStatus: 'ON_TIME',
      reviewStage: 'SIGNED',
      recordDate: '2026-12-23',
      qcReturnReason: null,
      signedAt: '2026-12-23T07:00:00Z',
      archivedAt: null,
    })
    // 不再按病区逐个拉患者：后端住院列表已按读范围过滤，在院+待出院各一次
    expect(wardsSpy).not.toHaveBeenCalled()
    expect(encountersSpy).toHaveBeenCalledTimes(2)
    expect(recordsSpy).toHaveBeenCalledTimes(1)
    expect(conflictsSpy).toHaveBeenCalledTimes(1)

    await qc.reload()
    expect(qc.notice.value).toBe('')
  })

  it('医生科室未对齐且病区授权未下发时按后端责任范围加载质控病历', async () => {
    const auth = useAuthStore()
    auth.setSession({
      userId: '1003',
      username: 'demo_doctor',
      roles: ['ATTENDING', 'DOCTOR'],
      token: 'test-token',
      wardIds: [],
      departmentId: '201',
      workspace: 'INPATIENT',
    })
    vi.spyOn(configApi, 'fetchWards').mockResolvedValue([{
      wardId: 'W1',
      wardCode: 'W1',
      wardName: '心内科一病区',
      departmentId: '1001',
      genderPolicy: 'MIXED',
      isolationSupported: false,
      status: 'ACTIVE',
    }])
    const encountersSpy = vi.spyOn(encounterApi, 'fetchEncounters').mockImplementation(async (query) => (
      query?.status === 'IN_HOSPITAL'
        ? pageOf([{
          encounterId: 'E1',
          inpatientNo: 'IP1',
          applicationId: 'A1',
          patientId: 'P1',
          status: 'IN_HOSPITAL',
          admittingDepartmentId: '1001',
          wardId: 'W1',
          bedId: 'B1',
          admissionType: 'ELECTIVE',
          admissionDiagnosisName: '社区获得性肺炎',
          version: 1,
          createdAt: '2026-12-23T00:00:00Z',
        }])
        : pageOf([])
    ))
    vi.spyOn(emrApi, 'fetchInpatientRecords').mockResolvedValue(pageOf([recordOf()]))
    vi.spyOn(emrApi, 'fetchEmrConflicts').mockResolvedValue([])

    const qc = useQualityControl()
    await qc.reload()

    expect(qc.errorMessage.value).toBe('')
    expect(qc.rows.value).toHaveLength(1)
    expect(qc.rows.value[0]).toMatchObject({ encounterId: 'E1', wardId: 'W1', recordId: 'R1' })
    // 住院列表由后端按责任/病区/质控范围过滤，前端不再按登录科室筛病区
    expect(encountersSpy.mock.calls.every(([query]) => !query?.wardId)).toBe(true)
  })
})
