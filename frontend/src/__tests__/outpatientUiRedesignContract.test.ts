import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'
import {
  emptyPhysicalExam,
  parsePhysicalExam,
  serializePhysicalExam,
} from '../utils/physicalExam'

/**
 * AGY 门诊问诊前端重设计红灯契约测试（严禁编码实现方删改断言）：
 * 1. physicalExam.ts 必须遵守“未测量/未检查项留空，绝不自动填写正常”的医院记录口径，并无损解析非结构化自由文本；
 * 2. 「沉静诊室」设计令牌与 Element Plus 主题映射必须完整落盘并在 main.ts 引入；
 * 3. OutpatientLoginView（双栏品牌页）、OutpatientStationView（三栏接诊工作台 + 4步进度条 + 内嵌问病 + 过敏风控抽屉）、
 *    ConsultationView（结构化体格检查编辑器 + 轨道锁定）必须满足结构与安全红线（0 storageUri / 0 baseURL:''）。
 */
describe('Outpatient & Consultation UI Redesign Contract', () => {
  const srcRoot = resolve(__dirname, '..')

  it('serializes and parses structured physical exam without fabricating normal defaults', () => {
    const empty = emptyPhysicalExam()
    const serializedEmpty = serializePhysicalExam(empty)
    expect(serializedEmpty).toBe('')
    expect(serializedEmpty).not.toContain('正常')

    const partial = {
      ...empty,
      temperature: '37.8',
      pulse: '88',
      systolic: '126',
      diastolic: '82',
      spo2: '98',
      focused: '双肺呼吸音粗，未闻及明显干湿啰音',
    }
    const text = serializePhysicalExam(partial)
    expect(text).toContain('体温 37.8 ℃')
    expect(text).toContain('脉搏 88 次/分')
    expect(text).toContain('血压 126/82 mmHg')
    expect(text).toContain('SpO₂ 98%')
    expect(text).toContain('重点查体：双肺呼吸音粗，未闻及明显干湿啰音')
    expect(text).not.toContain('呼吸 ')
    expect(text).not.toContain('疼痛评分')
    expect(text).not.toContain('一般情况')

    const reparsed = parsePhysicalExam(text)
    expect(reparsed.temperature).toBe('37.8')
    expect(reparsed.pulse).toBe('88')
    expect(reparsed.systolic).toBe('126')
    expect(reparsed.diastolic).toBe('82')
    expect(reparsed.spo2).toBe('98')
    expect(reparsed.respiration).toBe('')
    expect(reparsed.pain).toBe('')
    expect(reparsed.general).toBe('')
    expect(reparsed.focused).toBe('双肺呼吸音粗，未闻及明显干湿啰音')

    // 自由文本应无损保留到 focused 字段
    const legacyFreeText = parsePhysicalExam('神清语明，咽部轻度充血，扁桃体无肿大')
    expect(legacyFreeText.focused).toBe('神清语明，咽部轻度充血，扁桃体无肿大')
    expect(legacyFreeText.temperature).toBe('')
  })

  it('installs Calm Clinic design tokens and Element Plus theme overrides', () => {
    const tokens = readFileSync(resolve(srcRoot, 'assets/styles/tokens.css'), 'utf8')
    expect(tokens).toContain('--accent:')
    expect(tokens).toContain('--accent-soft:')
    expect(tokens).toContain('--accent-light:')
    expect(tokens).toContain('--fg-soft:')
    expect(tokens).toContain('--warning:')
    expect(tokens).toContain('--info:')
    expect(tokens).toContain('--sidebar-w:')
    expect(tokens).toContain('--radius-lg:')

    const overrides = readFileSync(resolve(srcRoot, 'assets/styles/element-overrides.scss'), 'utf8')
    expect(overrides).toContain('--el-color-primary:')
    expect(overrides).toContain('--el-bg-color-page:')
    expect(overrides).toContain('--el-border-color:')

    const mainTs = readFileSync(resolve(srcRoot, 'main.ts'), 'utf8')
    expect(mainTs).toContain('element-overrides.scss')
  })

  it('delivers 3-column OutpatientStationView, split OutpatientLoginView, PhysicalExamEditor, and zero storageUri', () => {
    const loginView = readFileSync(resolve(srcRoot, 'views/OutpatientLoginView.vue'), 'utf8')
    expect(loginView).toContain('login-split')
    expect(loginView).toContain('brand-side')
    expect(loginView).toContain('OUTPATIENT_DOCTOR_ROLES')
    expect(loginView).toContain('前往住院工作站登录')

    const stationView = readFileSync(resolve(srcRoot, 'views/OutpatientStationView.vue'), 'utf8')
    expect(stationView).toContain('OutpatientQueueSidebar')
    expect(stationView).toContain('OutpatientConsultationSection')
    expect(stationView).toContain('OutpatientCopilotAside')
    expect(stationView).toContain('OutpatientAllergyPanel')
    expect(stationView).toContain('OutpatientExamPanel')
    expect(stationView).toContain('OutpatientPrescriptionPanel')
    expect(stationView).toContain('visit-stepper')
    expect(stationView).toContain('callStation.dispose()')
    expect(stationView).toContain('allergyStation.dispose()')
    expect(stationView).toContain('examStation.dispose()')
    expect(stationView).toContain('prescriptionStation.dispose()')

    const consultView = readFileSync(resolve(srcRoot, 'views/ConsultationView.vue'), 'utf8')
    expect(consultView).toContain('PhysicalExamEditor')
    expect(consultView).toContain('v-if="!page.lockedTrack.value"')

    const physicalEditor = readFileSync(resolve(srcRoot, 'components/consultation/PhysicalExamEditor.vue'), 'utf8')
    expect(physicalEditor).toContain('parsePhysicalExam')
    expect(physicalEditor).toContain('serializePhysicalExam')
    expect(physicalEditor).toContain('体温')
    expect(physicalEditor).toContain('血压')
    expect(physicalEditor).toContain('SpO')

    const checkedRelPaths = [
      'utils/physicalExam.ts',
      'components/consultation/PhysicalExamEditor.vue',
      'components/outpatient/OutpatientQueueSidebar.vue',
      'components/outpatient/OutpatientConsultationSection.vue',
      'components/outpatient/OutpatientCopilotAside.vue',
      'components/outpatient/OutpatientAllergyPanel.vue',
      'components/outpatient/OutpatientExamPanel.vue',
      'components/outpatient/OutpatientPrescriptionPanel.vue',
      'views/OutpatientStationView.vue',
      'views/OutpatientLoginView.vue',
      'views/ConsultationView.vue',
    ]
    for (const rel of checkedRelPaths) {
      const text = readFileSync(resolve(srcRoot, rel), 'utf8')
      expect(text).not.toContain('storageUri')
      expect(text).not.toContain('storage_uri')
      expect(text).not.toContain("baseURL: ''")
    }
  })
})
