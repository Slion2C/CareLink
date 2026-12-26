import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import {
  filterQcRows,
  qcDefects,
  qcDueLabel,
  qcDueState,
  qcGateLabel,
  qcGateStatus,
  qcGatingSummary,
  qcLevelLabel,
  qcLevelOf,
  type QcRow,
} from '../composables/useQualityControl'
import { rolePermissions } from '../composables/useRolePermissions'

/**
 * AGY 质控门控纳入工作台契约测试：
 * 1) useQualityControl 提供门控状态、书写时效、缺陷标签、质量分级与汇总纯函数；
 * 2) /qc 质控看板补齐准时合规率、质量分布、证据门控列、缺陷标签与分级筛选，同时保留既有筛选/退回能力；
 * 3) 住院工作台内嵌 QcGatingPanel（仅 navQc 角色可见），支持刷新质控、打开病历与质控退回。
 * 严禁编码实现方删改断言。
 */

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

const returnedRow = rowOf({
  recordId: 'R-RET',
  status: 'RETURNED_QC',
  reviewStage: 'RETURNED_QC',
  unresolvedConflicts: 1,
  dueAt: '2026-12-23T05:00:00Z',
  qcStatus: 'OVERDUE',
})
const pendingRow = rowOf({
  recordId: 'R-DRAFT',
  status: 'PENDING_SIGN',
  reviewStage: 'ATTENDING_REVIEW',
  unresolvedConflicts: 0,
  dueAt: '2026-12-23T12:00:00Z',
  qcStatus: 'ON_TIME',
})
const archivedRow = rowOf({
  recordId: 'R-ARCH',
  status: 'ARCHIVED',
  reviewStage: 'ARCHIVED',
  unresolvedConflicts: 0,
  dueAt: '2026-12-23T20:00:00Z',
  qcStatus: 'ON_TIME',
})
const noDueRow = rowOf({
  recordId: 'R-NODUE',
  status: 'SIGNED',
  dueAt: null,
  qcStatus: 'ON_TIME',
})

describe('QC gating workbench contract', () => {
  it('derives gate status, due state/label and defect tags from each QC row', () => {
    expect(qcGateStatus(returnedRow)).toBe('BLOCKED')
    expect(qcDueState(returnedRow, NOW)).toBe('OVERDUE')
    expect(qcDueLabel(returnedRow, NOW)).toBe('已超时 3h')
    expect(qcDefects(returnedRow, NOW)).toEqual([
      { text: '书写超时', tone: 'danger' },
      { text: '质控已退回', tone: 'danger' },
      { text: '跨源冲突 1 处', tone: 'danger' },
    ])
    expect(qcLevelOf(returnedRow, NOW)).toBe('DEFECT')

    expect(qcGateStatus(pendingRow)).toBe('REVIEW_REQUIRED')
    expect(qcDueState(pendingRow, NOW)).toBe('WARNING')
    expect(qcDueLabel(pendingRow, NOW)).toBe('剩余 4h')
    expect(qcDefects(pendingRow, NOW)).toEqual([
      { text: '证据待复核', tone: 'warning' },
      { text: '时效临期', tone: 'warning' },
    ])
    expect(qcLevelOf(pendingRow, NOW)).toBe('WARNING')

    expect(qcGateStatus(archivedRow)).toBe('READY_FOR_REVIEW')
    expect(qcDueState(archivedRow, NOW)).toBe('ON_TIME')
    expect(qcDueLabel(archivedRow, NOW)).toBe('已归档')
    expect(qcDefects(archivedRow, NOW)).toEqual([])
    expect(qcLevelOf(archivedRow, NOW)).toBe('OK')

    expect(qcGateStatus(noDueRow)).toBe('READY_FOR_REVIEW')
    expect(qcDueState(noDueRow, NOW)).toBe('ON_TIME')
    expect(qcDueLabel(noDueRow, NOW)).toBe('未设时限')
    expect(qcDefects(noDueRow, NOW)).toEqual([])
    expect(qcLevelOf(noDueRow, NOW)).toBe('OK')

    const overdueFlag = rowOf({ recordId: 'R-OVD', status: 'SIGNED', dueAt: null, qcStatus: 'OVERDUE' })
    expect(qcDueState(overdueFlag, NOW)).toBe('OVERDUE')
    expect(qcDueLabel(overdueFlag, NOW)).toBe('已超时')
    expect(qcDefects(overdueFlag, NOW)).toEqual([{ text: '书写超时', tone: 'danger' }])
    expect(qcLevelOf(overdueFlag, NOW)).toBe('DEFECT')

    const warningFlag = rowOf({
      recordId: 'R-WARN',
      status: 'DRAFT',
      reviewStage: 'RESIDENT_DRAFT',
      dueAt: null,
      qcStatus: 'WARNING',
    })
    expect(qcDueState(warningFlag, NOW)).toBe('WARNING')
    expect(qcDueLabel(warningFlag, NOW)).toBe('临期')
    expect(qcDefects(warningFlag, NOW)).toEqual([
      { text: '证据待复核', tone: 'warning' },
      { text: '时效临期', tone: 'warning' },
    ])
    expect(qcLevelOf(warningFlag, NOW)).toBe('WARNING')

    expect(qcGateLabel('READY_FOR_REVIEW')).toBe('门控通过')
    expect(qcGateLabel('REVIEW_REQUIRED')).toBe('需人工复核')
    expect(qcGateLabel('BLOCKED')).toBe('阻断拦截')
    expect(qcLevelLabel('OK')).toBe('合规通过')
    expect(qcLevelLabel('WARNING')).toBe('临期/复核')
    expect(qcLevelLabel('DEFECT')).toBe('缺陷/超时')
  })

  it('summarizes gating KPIs and quality distribution while keeping legacy filters intact', () => {
    const rows = [returnedRow, pendingRow, archivedRow, noDueRow]

    expect(qcGatingSummary(rows, NOW)).toEqual({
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

    expect(filterQcRows(rows, {
      status: '',
      keyword: '',
      onlyConflicts: false,
      level: 'DEFECT',
      now: NOW,
    }).map((row) => row.recordId)).toEqual(['R-RET'])
    expect(filterQcRows(rows, {
      status: '',
      keyword: '',
      onlyConflicts: false,
      level: 'WARNING',
      now: NOW,
    }).map((row) => row.recordId)).toEqual(['R-DRAFT'])
    expect(filterQcRows(rows, {
      status: '',
      keyword: '',
      onlyConflicts: false,
      level: 'OK',
      now: NOW,
    }).map((row) => row.recordId)).toEqual(['R-NODUE', 'R-ARCH'])

    // 既有筛选（状态/关键词/仅未解冲突）不变
    expect(filterQcRows(rows, {
      status: 'ARCHIVED',
      keyword: '',
      onlyConflicts: false,
    }).map((row) => row.recordId)).toEqual(['R-ARCH'])
    expect(filterQcRows(rows, {
      status: '',
      keyword: '入院',
      onlyConflicts: false,
    }).map((row) => row.recordId)).toEqual(['R-RET', 'R-DRAFT', 'R-NODUE', 'R-ARCH'])
    expect(filterQcRows(rows, {
      status: '',
      keyword: '',
      onlyConflicts: true,
    }).map((row) => row.recordId)).toEqual(['R-RET'])
  })

  it('enriches /qc view with gating KPIs, quality distribution, defect tags and gate columns', () => {
    const qcView = readFileSync(resolve(__dirname, '../views/QualityControlView.vue'), 'utf8')

    for (const token of [
      // 既有断言与退回链路保持
      'qcKpis(qc.rows.value)',
      'qcMatchLabel(visible.value.length)',
      'qcReturnBlockedReason',
      'qc.returnRecord',
      'canQcReturnEmr',
      'openRecord',
      // 新增质控门控内容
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
      expect(qcView, `QualityControlView 缺少 ${token}`).toContain(token)
    }
    expect(qcView).not.toMatch(/from ['"]@\/api/)
    expect(qcView).not.toContain('storageUri')
  })

  it('embeds QC gating panel in workbench for navQc roles with open-chart and qc-return flow', () => {
    const homeSource = readFileSync(resolve(__dirname, '../views/WorkbenchHomeView.vue'), 'utf8')
    const panelPath = resolve(__dirname, '../components/qc/QcGatingPanel.vue')
    const panel = readFileSync(panelPath, 'utf8')

    // 工作台内嵌且仅 navQc 角色可见
    expect(homeSource).toMatch(/import QcGatingPanel from ['"]@\/components\/qc\/QcGatingPanel\.vue['"]/)
    expect(homeSource).toMatch(/<QcGatingPanel[^>]*v-if="navQc &&/)
    expect(homeSource).toContain(':can-return="canQcReturnEmr"')
    expect(homeSource).toContain('@open="openQcRecord"')
    expect(homeSource).toContain('@open-board=')
    expect(homeSource).toContain('qcPanelRef')
    expect(homeSource).toContain('.refresh()')
    expect(homeSource).toContain('function openQcRecord(')
    expect(homeSource).toContain("path: '/emr'")
    expect(homeSource).toContain("category: 'INPATIENT'")
    expect(homeSource).toContain('row.recordId')
    // 工作台既有静态 API 模块导入（listCriticalValues 等）允许保留；仅禁止直连 axios/硬编码 baseURL
    expect(homeSource).not.toMatch(/from ['"]axios['"]/)
    expect(homeSource).not.toContain("baseURL: ''")

    // 角色可见性：医生线 + 质控员可见，护士线不显示质控门控
    expect(rolePermissions(['QC_OFFICER']).navQc).toBe(true)
    expect(rolePermissions(['RESIDENT']).navQc).toBe(true)
    expect(rolePermissions(['NURSE']).navQc).toBe(false)
    expect(rolePermissions(['NURSE']).canQcReturnEmr).toBe(false)
    expect(rolePermissions(['QC_OFFICER']).canQcReturnEmr).toBe(true)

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
      'defineExpose',
      'refresh',
      'canReturn',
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
    ]) {
      expect(panel, `QcGatingPanel 缺少 ${token}`).toContain(token)
    }
    expect(panel).not.toMatch(/from ['"]@\/api/)
    expect(panel).not.toContain('storageUri')
  })
})
