import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import type { Encounter } from '../api/encounters'
import {
  filterDischargePatientCards,
  resolveDischargeEncounterId,
} from '../components/discharge/dischargePatientCards'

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

function viewSource(): string {
  return readFileSync(resolve(__dirname, '../views/DischargeSettlementView.vue'), 'utf8')
}

function helperSource(): string {
  return readFileSync(resolve(__dirname, '../components/discharge/dischargePatientCards.ts'), 'utf8')
}

describe('Discharge patient cards behavior', () => {
  it('filters encounters by keyword and ward without mutating input or matching null as text', () => {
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

    for (const keyword of ['', '   ', undefined]) {
      const all = filterDischargePatientCards(encounters, { keyword })
      expect(all).toHaveLength(3)
      expect(all).not.toBe(encounters)
      expect(all.map((item) => item.encounterId)).toEqual(['5001', '5002', '5003'])
    }

    expect(filterDischargePatientCards(encounters, { keyword: 'ip202612210002' }).map((item) => item.encounterId))
      .toEqual(['5002'])
    expect(filterDischargePatientCards(encounters, { keyword: '10005' }).map((item) => item.encounterId))
      .toEqual(['5002'])
    expect(filterDischargePatientCards(encounters, { keyword: '哮喘' }).map((item) => item.encounterId))
      .toEqual(['5002'])
    expect(filterDischargePatientCards(encounters, { keyword: 'w02' }).map((item) => item.encounterId))
      .toEqual(['5002'])
    expect(filterDischargePatientCards(encounters, { keyword: 'b203' }).map((item) => item.encounterId))
      .toEqual(['5002'])
    expect(filterDischargePatientCards(encounters, { keyword: '3003' }).map((item) => item.encounterId))
      .toEqual(['5002'])
    expect(filterDischargePatientCards(encounters, { keyword: '3004' }).map((item) => item.encounterId))
      .toEqual(['5002'])
    expect(filterDischargePatientCards(encounters, { keyword: '无症状匹配' })).toEqual([])
    expect(filterDischargePatientCards(encounters, { keyword: 'null' })).toEqual([])
    expect(filterDischargePatientCards(encounters, { keyword: ' undefined ' })).toEqual([])

    expect(filterDischargePatientCards(encounters, { wardId: 'W01' }).map((item) => item.encounterId))
      .toEqual(['5001'])
    expect(filterDischargePatientCards(encounters, { wardId: ' w01 ' }).map((item) => item.encounterId))
      .toEqual(['5001'])
    expect(filterDischargePatientCards(encounters, { wardId: '   ' })).toHaveLength(3)
    expect(filterDischargePatientCards(encounters, { wardId: 'W99' })).toEqual([])
    expect(filterDischargePatientCards(encounters, { keyword: '哮喘', wardId: 'W01' })).toEqual([])
    expect(filterDischargePatientCards(encounters, { keyword: '哮喘', wardId: 'W02' }).map((item) => item.encounterId))
      .toEqual(['5002'])

    expect(encounters).toHaveLength(3)
    expect(encounters.map((item) => item.encounterId)).toEqual(['5001', '5002', '5003'])
    expect(JSON.stringify(encounters)).toBe(snapshot)
    expect(helperSource()).toContain("import type { Encounter } from '@/api/encounters'")
    expect(helperSource()).not.toMatch(/from ['"]@\/api\/client['"]/)
  })

  it('resolves discharge encounter by query, falls back to current/first and rejects invalid preset', () => {
    const encounters = [encounterOf({ encounterId: '5001' }), encounterOf({ encounterId: '5002' })]
    // 同页 AI navigate query 变化：切换到 query 指定患者
    expect(resolveDischargeEncounterId(encounters, '5002', '5001')).toBe('5002')
    // 无效 query 回退当前有效患者
    expect(resolveDischargeEncounterId(encounters, '500-invalid', '5001')).toBe('5001')
    // query 清空保留当前有效患者；当前为空时回退首个患者
    expect(resolveDischargeEncounterId(encounters, '', '5002')).toBe('5002')
    expect(resolveDischargeEncounterId(encounters, '', '')).toBe('5001')
    // 初始 onMounted：有效 preset 生效，无效 preset 回退首个患者不白屏
    expect(resolveDischargeEncounterId(encounters, '5002')).toBe('5002')
    expect(resolveDischargeEncounterId(encounters, '500-invalid')).toBe('5001')
    expect(resolveDischargeEncounterId([], '5001', '5002')).toBe('')
  })

  it('DischargeSettlementView watches route.query.encounterId for same-page patient switching', () => {
    const view = viewSource()
    expect(view).toContain('resolveDischargeEncounterId')
    expect(view).toMatch(/watch\(\(\) => route\.query\.encounterId/)
    expect(view).toContain("const preferred = typeof value === 'string' ? value : ''")
    expect(view).toContain('resolveDischargeEncounterId(encounters.value, preferred, selectedEncounterId.value)')
    expect(view).toContain('await changeEncounter(target)')
  })

  it('replaces the old dropdown/raw ID row with filterable selectable patient cards', () => {
    const view = viewSource()

    for (const token of [
      'filterDischargePatientCards',
      'patientKeyword',
      'wardFilter',
      'wardOptions',
      'filteredEncounters',
      '患者卡片',
      '位患者',
      'patient-card-grid',
      'patient-card-item',
      'is-selected',
      '当前选择',
      '当前无在院患者',
      '没有匹配的患者卡片',
      'changeEncounter(encounter.encounterId)',
      'encounter.inpatientNo',
      'encounter.patientId',
      'encounter.admissionDiagnosisName',
      'encounter.encounterId',
      'statusLabel(encounter.status)',
      "IN_HOSPITAL: '在院'",
      "PENDING_DISCHARGE: '待出院'",
      '刷新当前患者',
      '刷新付款状态',
    ]) {
      expect(view).toContain(token)
    }
    expect(view).toMatch(/v-model\.trim="patientKeyword"/)
    expect(view).toMatch(/placeholder="[^"]*筛选患者/)
    expect(view).toContain('v-model="wardFilter"')
    expect(view).toContain('placeholder="筛选病区"')
    expect(view).toContain('v-for="wardId in wardOptions"')
    expect(view).toContain('v-for="encounter in filteredEncounters"')
    expect(view).toMatch(/:class="\{[^}]*is-selected[^}]*encounter\.encounterId\s*===\s*selectedEncounterId/)
    expect(view).toContain('@click="changeEncounter(encounter.encounterId)"')
    expect(view).toContain('role="button"')
    expect(view).toContain('tabindex="0"')
    expect(view).toContain('@keydown.enter.prevent="changeEncounter(encounter.encounterId)"')
    expect(view).toContain('@keydown.space.prevent="changeEncounter(encounter.encounterId)"')
    expect(view).toContain(':aria-pressed="encounter.encounterId === selectedEncounterId"')
    expect(view).toContain("'is-disabled': saving")
    expect(view).toContain(':aria-disabled="saving"')
    expect(view).toContain('.patient-card-item.is-disabled')
    expect(view).toContain('cursor: not-allowed')
    expect(view).toContain("{{ filteredEncounters.length }} / {{ encounters.length }} 位患者")
    expect(view).toContain('localeCompare')
    expect(view).toMatch(/encounters\.length === 0[\s\S]{0,120}当前无在院患者/)
    expect(view).toMatch(/filteredEncounters\.length === 0[\s\S]{0,120}没有匹配的患者卡片/)

    expect(view).not.toContain('placeholder="选择在院患者"')
    expect(view).not.toMatch(/v-model="selectedEncounterId"/)
    expect(view).not.toContain('住院号 {{ selectedEncounter.inpatientNo }}')
    expect(view).not.toContain('住院记录 {{ selectedEncounter.encounterId }}')
    expect(view).not.toContain('患者 {{ selectedEncounter.patientId }}')
    expect(view).not.toContain('病区 {{ selectedEncounter.wardId')
    expect(view).not.toContain('床位 {{ selectedEncounter.bedId')
  })

  it('keeps discharge write flows, permissions, 付款刷新与收银台指引 and safety boundaries intact', () => {
    const view = viewSource()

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
      '刷新当前患者',
      '刷新付款状态',
      'doRefreshCurrent',
      'doRefreshAccount',
      'goEmr',
      'goOrders',
      "path: '/emr'",
      "path: '/orders'",
      'changeEncounter',
      'selectEncounter',
    ]) {
      expect(view).toContain(token)
    }

    const changeStart = view.indexOf('async function changeEncounter')
    const changeEnd = view.indexOf('async function doRefreshAccount', changeStart)
    expect(changeStart).toBeGreaterThanOrEqual(0)
    expect(changeEnd).toBeGreaterThan(changeStart)
    const changeBlock = view.slice(changeStart, changeEnd)
    const savingGuardAt = changeBlock.indexOf('if (saving.value)')
    const selectCallAt = changeBlock.indexOf('await selectEncounter(encounterId)')
    expect(savingGuardAt).toBeGreaterThanOrEqual(0)
    expect(selectCallAt).toBeGreaterThan(savingGuardAt)
    expect(changeBlock).toContain('return')

    const mountStart = view.indexOf('onMounted(async () => {')
    const mountEnd = view.indexOf('\n})', mountStart)
    expect(mountStart).toBeGreaterThanOrEqual(0)
    expect(mountEnd).toBeGreaterThan(mountStart)
    const mountBlock = view.slice(mountStart, mountEnd)
    expect(mountBlock).toContain('await loadEncounters()')
    expect(mountBlock).toContain("typeof route.query.encounterId === 'string'")
    expect(mountBlock).toContain('selectedEncounterId.value = target')
    expect(mountBlock).toContain('await selectEncounter(target)')

    expect(view.includes("from '@/api") || view.includes('from "@/api')).toBe(false)
    expect(view).not.toMatch(/settlementStatus\s*[:=]\s*'SETTLED'/)
    // Phase 3 起结算页展示医保拆分，'医保' 不再禁用；其余禁用项保留
    for (const banned of ['预交金', '统筹', '个账', '试算', '二维码', 'Webhook', 'webhook', '删除']) {
      expect(view.includes(banned), `view should not mention ${banned}`).toBe(false)
    }
    expect(view).toContain('刷新付款状态')
    expect(view).toContain('公共收银台')
    expect(view).toContain('<el-card shadow="never" class="discharge-card">')
    expect(view).toContain('summary-grid')
  })
})
