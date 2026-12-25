import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'

describe('EMR create patient select and assistant dropdown sync contract', () => {
  it('新建病历弹窗带本科室在院患者选择并先切换到所选患者再创建', () => {
    const view = readFileSync(resolve(__dirname, '../views/EmrWorkbenchView.vue'), 'utf8')
    expect(view).toContain('患者（本科室在院）')
    expect(view).toContain('v-model="createEncounterId"')
    expect(view).toContain('v-for="box in timelineStation.patients.value"')
    expect(view).toContain(':label="createPatientLabel(box)"')
    expect(view).toContain('await selectPatientBox(box)')
    expect(view).toContain('请选择本科室在院患者')
  })

  it('助手选患者下拉以 update:model-value 同步并在展开时刷新列表', () => {
    const view = readFileSync(resolve(__dirname, '../components/UnifiedAiAssistant.vue'), 'utf8')
    expect(view).toContain('@update:model-value="onPatientChange"')
    expect(view).toContain('@visible-change="onPatientDropdownVisible"')
    expect(view).toContain('patientsLoadSeq')
  })

  it('接收表单带住院医师候选选择与默认本科室住院医师提示', () => {
    const view = readFileSync(resolve(__dirname, '../views/AdmissionListView.vue'), 'utf8')
    expect(view).toContain('住院医师')
    expect(view).toContain('默认本科室住院医师首选，可改选；分床接收时同时指派')
    expect(view).toContain('selectedResidentDoctorId')
    expect(view).toContain('residentDoctorId')
    expect(view).toContain('已指派住院医师')
  })
})
