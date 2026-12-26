import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'
import {
  DEPARTMENT_OPTIONS,
  DOCTOR_OPTIONS,
  DRUG_OPTIONS,
  NURSE_OPTIONS,
  SPECIALTY_OPTIONS,
  departmentLabel,
  doctorLabel,
} from '../utils/clinicalDictionaries'

function read(path: string): string {
  return readFileSync(resolve(process.cwd(), path), 'utf8')
}

describe('clinical dictionaries back the ID selectors with display names', () => {
  it('exposes named departments, doctors, nurses, drugs and specialties', () => {
    expect(DEPARTMENT_OPTIONS).toContainEqual({ value: '1001', label: '心内科' })
    expect(departmentLabel('1004')).toBe('药房')
    expect(doctorLabel('3001')).toContain('王建军')
    expect(DOCTOR_OPTIONS.every((option) => option.label.includes(' · '))).toBe(true)
    expect(NURSE_OPTIONS.map((option) => option.label)).toEqual(
      expect.arrayContaining([expect.stringContaining('吴秀英'), expect.stringContaining('周丽娟')]),
    )
    expect(DRUG_OPTIONS.length).toBeGreaterThanOrEqual(5)
    expect(DRUG_OPTIONS.every((option) => option.usage.length > 0)).toBe(true)
    expect(SPECIALTY_OPTIONS.map((option) => option.value)).toContain('心血管')
  })
})

describe('technical ID hand inputs are replaced by selectors', () => {
  it('workbench uses doctor/specialty/care-level/bed selectors', () => {
    const view = read('src/views/WorkbenchHomeView.vue')
    expect(view).toContain('doctorOptions')
    expect(view).toContain('SPECIALTY_OPTIONS')
    expect(view).toContain('fetchCareLevels')
    expect(view).toContain('availableBedOptions')
    expect(view).not.toContain('placeholder="医生编号"')
    expect(view).not.toContain('placeholder="专科编码')
    expect(view).not.toContain('placeholder="目标床位编号"')
  })

  it('nursing, outpatient and admission flows select people and documents by name', () => {
    const nursing = read('src/views/NursingWorkbenchView.vue')
    expect(nursing).toContain('nurseOptions')
    expect(nursing).not.toContain('placeholder="责任护士编号"')
    const prescription = read('src/components/outpatient/OutpatientPrescriptionPanel.vue')
    expect(prescription).toContain('DRUG_OPTIONS')
    expect(prescription).toContain('station.prescriptions.value')
    expect(prescription).not.toContain('placeholder="药品编号"')
    const exam = read('src/components/outpatient/OutpatientExamPanel.vue')
    expect(exam).toContain('station.catalogItems.value')
    expect(exam).toContain('station.ordersHistory.value')
    expect(exam).not.toContain('placeholder="项目编号"')
    const allergy = read('src/components/outpatient/OutpatientAllergyPanel.vue')
    expect(allergy).not.toContain('placeholder="患者 ID"')
    const admission = read('src/views/AdmissionListView.vue')
    expect(admission).toContain('queuePatientOptions')
    expect(admission).toContain('wardOptions')
    expect(admission).not.toContain('placeholder="患者编号"')
  })

  it('top bar shows a real name and workstation switching without sandbox wording', () => {
    const shell = read('src/components/AppShell.vue')
    expect(shell).toContain('切换岗位')
    expect(shell).toContain('联调工具')
    expect(shell).not.toContain('测试沙箱')
    expect(shell).not.toContain('演示角色')
  })
})
