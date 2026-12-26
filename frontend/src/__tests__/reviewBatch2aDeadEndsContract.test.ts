import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'

const SRC_ROOT = resolve(__dirname, '..')

describe('Batch 2A：全站必报 400/403/409 死胡同清零契约', () => {
  it('B-02：门诊已确认过敏明细表不再提供必报 409 的更正按钮，复核下拉按 decision 过滤', () => {
    const src = readFileSync(resolve(SRC_ROOT, 'components/outpatient/OutpatientAllergyPanel.vue'), 'utf8')
    const confirmedStart = src.indexOf('header="已确认过敏明细"')
    const pendingStart = src.indexOf('header="待核 / 排除明细"')
    expect(confirmedStart).toBeGreaterThan(-1)
    expect(pendingStart).toBeGreaterThan(confirmedStart)
    const confirmedBlock = src.slice(confirmedStart, pendingStart)
    expect(confirmedBlock).toContain("inlineReview(row, 'PENDING')")
    expect(confirmedBlock).not.toContain('openUpdate(row)')
    expect(src.split(/\r?\n/).length).toBeLessThanOrEqual(500)
  })

  it('B-04：门诊工作站直接进 /emr 点新建病历不再死锁，可打开弹窗选候诊患者带入挂号单', () => {
    const viewSrc = readFileSync(resolve(SRC_ROOT, 'views/EmrWorkbenchView.vue'), 'utf8')
    const openStart = viewSrc.indexOf('function openCreateDialog()')
    const createStart = viewSrc.indexOf('async function createRecord()')
    const openBlock = viewSrc.slice(openStart, createStart)
    expect(openBlock).not.toContain("safeMessage('warning', '请先填写挂号单号')")
    expect(viewSrc.split(/\r?\n/).length).toBeLessThanOrEqual(500)
  })

  it('B-05 + m-04：床位占床按患者是否已有床自动区分 TRANSFER / ADMISSION，临时加床号上限 16 字', () => {
    const bedSrc = readFileSync(resolve(SRC_ROOT, 'views/BedBoardView.vue'), 'utf8')
    expect(bedSrc).toContain("'TRANSFER'")
    expect(bedSrc).toContain("'ADMISSION'")
    expect(bedSrc).not.toContain("requireText(tempBedForm.bedNo, '床位号', 32)")
    const stateSrc = readFileSync(resolve(SRC_ROOT, 'components/beds/useBedBoardViewState.ts'), 'utf8')
    expect(stateSrc).not.toContain("requireText(tempBedForm.bedNo, '床位号', 32)")
    expect(bedSrc.split(/\r?\n/).length).toBeLessThanOrEqual(500)
  })

  it('M-05：医嘱 submitOrder 支持可选 comment，医生提交遇中轻度过敏交叉可弹窗填理由重试', () => {
    const apiSrc = readFileSync(resolve(SRC_ROOT, 'api/orders.ts'), 'utf8')
    expect(apiSrc).toMatch(/export function submitOrder\([^)]*comment\?: string/)
    const composableSrc = readFileSync(resolve(SRC_ROOT, 'composables/useOrders.ts'), 'utf8')
    expect(composableSrc).toMatch(/async function submitOrder\([^)]*comment\?: string/)
    const mgmtSrc = readFileSync(resolve(SRC_ROOT, 'components/orders/useOrderManagement.ts'), 'utf8')
    expect(mgmtSrc).toContain('orders.submitOrder(order,')
  })

  it('M-06 + M-07 + m-03：EMR 冲突支持不采纳填理由、门诊收住院传 auth.departmentId、费用调整联动重算金额', () => {
    const editorSrc = readFileSync(resolve(SRC_ROOT, 'composables/useEmrEditor.ts'), 'utf8')
    expect(editorSrc).toMatch(/async function resolveConflict\([^)]*note\?: string/)
    const mainSrc = readFileSync(resolve(SRC_ROOT, 'components/emr/EmrWorkbenchMain.vue'), 'utf8')
    expect(mainSrc).toContain('不采纳')
    expect(mainSrc.split(/\r?\n/).length).toBeLessThanOrEqual(500)

    const stationSrc = readFileSync(resolve(SRC_ROOT, 'components/outpatient/useOutpatientStation.ts'), 'utf8')
    expect(stationSrc).not.toContain('applicantDepartmentId: admitDept.value')
    expect(stationSrc).toContain('applicantDepartmentId: auth.departmentId')

    const dischargeSrc = readFileSync(resolve(SRC_ROOT, 'components/discharge/useDischargeSettlement.ts'), 'utf8')
    expect(dischargeSrc).toContain('.toFixed(2)')
  })
})
