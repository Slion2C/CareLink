import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import type { Encounter } from '../api/encounters'
import { filterDischargePatientCards } from '../components/discharge/dischargePatientCards'

/**
 * AGY 出院准备与结算页患者卡片契约测试：
 * 1) 新增 filterDischargePatientCards 纯函数，按住院号/患者编号/诊断/病区/床位/医生关键词及病区筛选，不修改入参；
 * 2) DischargeSettlementView 将原「患者选择」下拉框与原始雪花 ID 行替换为可筛选的患者卡片（与住院医嘱患者卡片一致），
 *    点击卡片切换当前患者并刷新出院快照，保留刷新当前患者/刷新付款状态按钮；
 * 3) 保留既有出院流程写操作、权限、公共收银台指引、/emr 与 /orders 跳转及静态安全边界（无直接 api import、无禁用词）。
 * 严禁编码实现方删改断言。
 */

function encounterOf(overrides: Partial<Encounter> = {}): Encounter {
  return {
    encounterId: '5001',
    inpatientNo: 'IP202612210001',
    applicationId: '4001',
    patientId: '10001',
    status: 'IN_HOSPITAL',
    admittingDepartmentId: '1001',
    wardId: 'W01',
    roomId: 'R101',
    bedId: 'B101',
    attendingDoctorId: '3001',
    residentDoctorId: '3002',
    admissionType: 'INTERNAL',
    admissionDiagnosisName: '社区获得性肺炎',
    admissionTime: '2026-12-21T01:00:00Z',
    version: 1,
    createdAt: '2026-12-21T00:00:00Z',
    ...overrides,
  }
}

describe('Discharge Patient Cards Contract', () => {
  it('filterDischargePatientCards filters by inpatientNo, patientId, diagnosis, ward, bed and doctor', () => {
    const e1 = encounterOf()
    const e2 = encounterOf({
      encounterId: '5002',
      inpatientNo: 'IP202612210002',
      patientId: '10005',
      wardId: 'W02',
      bedId: 'B203',
      attendingDoctorId: '3003',
      residentDoctorId: '3004',
      admissionDiagnosisName: '支气管哮喘',
    })
    const e3 = encounterOf({
      encounterId: '5003',
      inpatientNo: 'IP202612210003',
      patientId: '10002',
      wardId: null,
      bedId: null,
      attendingDoctorId: null,
      residentDoctorId: null,
      admissionDiagnosisName: null,
    })
    const encounters = [e1, e2, e3]
    const snapshot = JSON.stringify(encounters)

    const all = filterDischargePatientCards(encounters, { keyword: '' })
    expect(all).toHaveLength(3)
    expect(all.map((item) => item.encounterId)).toEqual(['5001', '5002', '5003'])
    expect(all).not.toBe(encounters)
    expect(filterDischargePatientCards(encounters, { keyword: '   ' })).toHaveLength(3)
    expect(filterDischargePatientCards(encounters, { keyword: 'ip202612210002' }).map((e) => e.encounterId))
      .toEqual(['5002'])
    expect(filterDischargePatientCards(encounters, { keyword: '10005' }).map((e) => e.encounterId))
      .toEqual(['5002'])
    expect(filterDischargePatientCards(encounters, { keyword: '哮喘' }).map((e) => e.encounterId))
      .toEqual(['5002'])
    expect(filterDischargePatientCards(encounters, { keyword: 'w02' }).map((e) => e.encounterId))
      .toEqual(['5002'])
    expect(filterDischargePatientCards(encounters, { keyword: 'b203' }).map((e) => e.encounterId))
      .toEqual(['5002'])
    expect(filterDischargePatientCards(encounters, { keyword: '3004' }).map((e) => e.encounterId))
      .toEqual(['5002'])
    expect(filterDischargePatientCards(encounters, { keyword: '无症状匹配' })).toEqual([])
    // null 字段安全，不会把 "null" 当正文命中
    expect(filterDischargePatientCards(encounters, { keyword: 'null' })).toEqual([])
    // 空关键词/缺省 wardId 返回全部
    expect(filterDischargePatientCards(encounters, {})).toHaveLength(3)

    // 病区筛选与关键词组合
    expect(filterDischargePatientCards(encounters, { keyword: '', wardId: 'W01' }).map((e) => e.encounterId))
      .toEqual(['5001'])
    expect(filterDischargePatientCards(encounters, { keyword: '', wardId: ' w01 ' }).map((e) => e.encounterId))
      .toEqual(['5001'])
    expect(filterDischargePatientCards(encounters, { keyword: '哮喘', wardId: 'W01' })).toEqual([])
    expect(filterDischargePatientCards(encounters, { keyword: '哮喘', wardId: 'W02' }).map((e) => e.encounterId))
      .toEqual(['5002'])
    expect(filterDischargePatientCards(encounters, { keyword: '', wardId: '   ' })).toHaveLength(3)
    expect(filterDischargePatientCards(encounters, { keyword: '', wardId: 'W99' })).toEqual([])

    // 不修改原数组/元素顺序
    expect(encounters).toHaveLength(3)
    expect(JSON.stringify(encounters)).toBe(snapshot)
  })

  it('replaces the patient dropdown and raw ID row with filterable patient cards', () => {
    const view = readFileSync(resolve(__dirname, '../views/DischargeSettlementView.vue'), 'utf8')
    const helper = readFileSync(resolve(__dirname, '../components/discharge/dischargePatientCards.ts'), 'utf8')

    // 筛选纯函数接入视图
    expect(view).toContain('filterDischargePatientCards')
    expect(view).toContain('patientKeyword')
    expect(view).toContain('wardFilter')
    expect(view).toContain('wardOptions')
    expect(view).toContain('filteredEncounters')
    expect(view).toMatch(/v-model(\.trim)?="patientKeyword"/)
    expect(view).toMatch(/placeholder="[^"]*筛选患者/)
    expect(view).toContain('v-model="wardFilter"')

    // 患者卡片区块与卡片内容（与住院医嘱患者卡片一致的交互/空态）
    for (const token of [
      '患者卡片',
      '位患者',
      '没有匹配的患者卡片',
      '当前无在院患者',
      'patient-card-grid',
      'patient-card-item',
      'is-selected',
      '当前选择',
      'changeEncounter(encounter.encounterId)',
      'encounter.inpatientNo',
      'encounter.patientId',
      'encounter.admissionDiagnosisName',
      'encounter.encounterId',
      'statusLabel(encounter.status)',
      '刷新当前患者',
      '刷新付款状态',
    ]) {
      expect(view, `DischargeSettlementView 缺少 ${token}`).toContain(token)
    }
    expect(view).toContain('v-for="encounter in filteredEncounters"')
    expect(view).toMatch(/:class="\{[^}]*is-selected[^}]*encounter\.encounterId\s*===\s*selectedEncounterId/)
    expect(view).toContain("IN_HOSPITAL: '在院'")

    // 旧下拉框与原始 ID 行已移除
    expect(view).not.toContain('placeholder="选择在院患者"')
    expect(view).not.toMatch(/v-model="selectedEncounterId"/)
    expect(view).not.toContain('住院记录 {{ selectedEncounter.encounterId }}')
    expect(view).not.toContain('病区 {{ selectedEncounter.wardId')
    expect(view).not.toContain('床位 {{ selectedEncounter.bedId')

    expect(helper).toContain('export function filterDischargePatientCards')
    expect(helper).not.toMatch(/from ['"]@\/api\/client['"]/)
  })

  it('keeps existing discharge write flows, permissions and safety boundaries while using patient cards', () => {
    const view = readFileSync(resolve(__dirname, '../views/DischargeSettlementView.vue'), 'utf8')

    expect(view).toContain('useDischarge()')
    expect(view).toContain('= useRolePermissions()')
    for (const token of [
      'validatePayerUserId',
      'canInitiateDischarge',
      'canManageCharges',
      'canCompleteDischarge',
      'canCancelDischarge',
      'initiate(',
      'submitCharges(',
      'complete(',
      'cancel(',
      'generateCharges(',
      'voidCharge(',
      'adjustCharge(',
      '公共收银台',
      '刷新付款状态',
      'goEmr',
      'goOrders',
      "path: '/emr'",
      "path: '/orders'",
    ]) {
      expect(view, `DischargeSettlementView 缺少 ${token}`).toContain(token)
    }

    expect(view.includes("from '@/api") || view.includes('from "@/api')).toBe(false)
    expect(view).not.toMatch(/settlementStatus\s*[:=]\s*'SETTLED'/)
    // Phase 3 起结算页展示医保拆分，'医保' 不再禁用；其余禁用项保留
    for (const banned of ['预交金', '统筹', '个账', '试算', '二维码', 'Webhook', 'webhook', '删除']) {
      expect(view.includes(banned), `view should not mention ${banned}`).toBe(false)
    }
  })
})
