import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'

const srcRoot = resolve(__dirname, '..')

describe('outpatient clinical 5-step workflow order contract', () => {
  it('orders outpatient station steps as queue -> consultation -> exam -> prescription -> emr', () => {
    const composable = readFileSync(resolve(srcRoot, 'components/outpatient/useOutpatientStation.ts'), 'utf8')
    const idxQueue = composable.indexOf("{ id: 'queue', index: '1', label: '候诊叫号'")
    const idxConsult = composable.indexOf("{ id: 'consultation', index: '2', label: '问病记录'")
    const idxExam = composable.indexOf("{ id: 'exam', index: '3', label: '检查检验'")
    const idxRx = composable.indexOf("{ id: 'prescription', index: '4', label: '门诊处方'")
    const idxEmr = composable.indexOf("{ id: 'emr', index: '5', label: '生成病历'")

    expect(idxQueue).toBeGreaterThan(-1)
    expect(idxConsult).toBeGreaterThan(idxQueue)
    expect(idxExam).toBeGreaterThan(idxConsult)
    expect(idxRx).toBeGreaterThan(idxExam)
    expect(idxEmr).toBeGreaterThan(idxRx)
  })

  it('mounts OutpatientEmrGeneratePanel at step 5 and provides step navigation in OutpatientStationView', () => {
    const station = readFileSync(resolve(srcRoot, 'views/OutpatientStationView.vue'), 'utf8')
    expect(station).toContain('OutpatientEmrGeneratePanel')
    expect(station).toContain("activeStep === 'emr'")
    expect(station).toContain('下一步：开具门诊处方')
    expect(station).toContain('下一步：综合生成 AI 病历')

    const emrPanel = readFileSync(resolve(srcRoot, 'components/outpatient/OutpatientEmrGeneratePanel.vue'), 'utf8')
    expect(emrPanel).toContain('第 5 步 · 综合生成 AI 门诊病历')
    expect(emrPanel).toContain('综合生成 AI 门诊病历')
    expect(emrPanel).toContain('查看完整病历与证据链')
    expect(emrPanel).toContain('EmrFullRecordDrawer')
  })

  it('OutpatientExamPanel displays check-in status and result detail dialog without doctor-side check-in action', () => {
    const examPanel = readFileSync(resolve(srcRoot, 'components/outpatient/OutpatientExamPanel.vue'), 'utf8')
    expect(examPanel).toContain('签到状态')
    expect(examPanel).toContain('查看结果')
    expect(examPanel).toContain('检查检验分项状态与结果')
    expect(examPanel).toContain('viewHistoryOrder')
    expect(examPanel).toContain('当前查看')
    expect(examPanel).toContain('scrollIntoView')
    expect(examPanel).not.toContain('doCheckIn(')
    expect(examPanel).not.toContain('分项签到')
  })

  it('OutpatientPrescriptionPanel supports live drug catalog search backed by /prescriptions/drugs and selectable exam orders', () => {
    const rxApi = readFileSync(resolve(srcRoot, 'api/outpatientPrescription.ts'), 'utf8')
    expect(rxApi).toContain("'/prescriptions/drugs'")
    expect(rxApi).toContain('fetchDrugCatalog')

    const rxPanel = readFileSync(resolve(srcRoot, 'components/outpatient/OutpatientPrescriptionPanel.vue'), 'utf8')
    expect(rxPanel).toContain('searchDrugCatalog')
    expect(rxPanel).toContain('drugKeyword')
    expect(rxPanel).toContain('drugCatalog')
    expect(rxPanel).toContain('examOrders')
  })
})
