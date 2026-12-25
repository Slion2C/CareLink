import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { validateConsultationForAi } from '../composables/useConsultations'

/**
 * AGY 住院问诊「病情变化记录」轨道化契约测试：
 * - 住院轨道（INPATIENT）右栏为病情变化记录，不显示/不要求既往史、不显示现病史标签；
 *   必填为 病情变化(chiefComplaint) + 病情变化经过(presentIllness) + 目前诊断(initialDiagnosis)；
 * - 门诊轨道（OUTPATIENT，默认）保持原有跨栏四字段（主诉、现病史、既往史、初步诊断）契约不变。
 * 严禁编码实现方删改断言。
 */

function emptyForm() {
  return {
    chiefComplaint: '',
    presentIllness: '',
    pastHistory: '',
    physicalExam: '',
    initialDiagnosis: '',
    note: '',
  }
}

describe('Inpatient Progress Note Track Contract', () => {
  it('validates inpatient progress note fields without requiring pastHistory', () => {
    expect(validateConsultationForAi(emptyForm(), 'INPATIENT'))
      .toEqual(['病情变化', '病情变化经过', '目前诊断'])

    expect(validateConsultationForAi({
      ...emptyForm(),
      chiefComplaint: '今日咳嗽较前加重',
      presentIllness: '活动后气促，夜间不能平卧',
      initialDiagnosis: '心功能不全待排',
    }, 'INPATIENT')).toEqual([])

    // 住院不要求既往史：即使 pastHistory 为空也允许生成
    expect(validateConsultationForAi({
      ...emptyForm(),
      chiefComplaint: '今日咳嗽较前加重',
      presentIllness: '活动后气促',
      pastHistory: '',
      initialDiagnosis: '心功能不全待排',
    }, 'INPATIENT')).toEqual([])

    expect(validateConsultationForAi({
      ...emptyForm(),
      chiefComplaint: '今日咳嗽较前加重',
      presentIllness: '',
      initialDiagnosis: '心功能不全待排',
    }, 'INPATIENT')).toEqual(['病情变化经过'])

    expect(validateConsultationForAi({
      ...emptyForm(),
      chiefComplaint: '今日咳嗽较前加重',
      presentIllness: '活动后气促',
      initialDiagnosis: ' ',
    }, 'INPATIENT')).toEqual(['目前诊断'])
  })

  it('keeps outpatient four-field validation unchanged', () => {
    expect(validateConsultationForAi({
      ...emptyForm(),
      chiefComplaint: '',
      presentIllness: '有',
      pastHistory: ' ',
      initialDiagnosis: '待查',
    })).toEqual(['主诉', '既往史'])

    expect(validateConsultationForAi({
      ...emptyForm(),
      chiefComplaint: '',
      presentIllness: ' ',
      pastHistory: '',
      initialDiagnosis: ' ',
    }, 'OUTPATIENT')).toEqual(['主诉', '现病史', '既往史', '初步诊断'])

    expect(validateConsultationForAi({
      ...emptyForm(),
      chiefComplaint: '胸闷2小时',
      presentIllness: '活动后加重',
      pastHistory: '无',
      initialDiagnosis: '冠心病待查',
    }, 'OUTPATIENT')).toEqual([])
  })

  it('ConsultationView renders inpatient condition-change labels, hides past history and skips auto extraction', () => {
    const view = readFileSync(resolve(__dirname, '../views/ConsultationView.vue'), 'utf8')
    const composable = readFileSync(resolve(__dirname, '../composables/useConsultations.ts'), 'utf8')

    // 右栏按住院/门诊轨道切换标签与必填语义
    expect(view).toContain('病情变化')
    expect(view).toContain('病情变化经过')
    expect(view).toContain('目前诊断')
    expect(view).toContain('处理计划与查房意见')
    expect(view).toContain("page.category.value === 'INPATIENT' ? '病情变化' : '主诉'")
    expect(view).toContain("page.category.value === 'INPATIENT' ? '病情变化经过' : '现病史'")
    expect(view).toContain("page.category.value === 'INPATIENT' ? '目前诊断' : '初步诊断'")
    expect(view).toContain("page.category.value === 'INPATIENT' ? '处理计划与查房意见' : '问诊备注'")

    // 既往史字段/既往史 AI 框仅在门诊轨道展示，住院轨道不展示
    expect(view).toMatch(/v-if="page\.category\.value !== 'INPATIENT'"/)
    expect(view).toContain('既往史')
    expect(view).toContain('现病史')
    // 生成前缺失校验按当前轨道传参
    expect(view).toContain('validateConsultationForAi(page.form, page.category.value)')
    expect(composable).toContain('validateConsultationForAi(form, category.value)')
    // 住院轨道不再自动触发既往史 AI 提取
    expect(view).toMatch(/category\.value !== 'INPATIENT'[\s\S]{0,160}extractPastHistory/)

    // 既有能力保留
    expect(view).toContain('consultation-split')
    expect(view).toContain('history-pane')
    expect(view).toContain('current-pane')
    expect(view).toContain('结构化问诊记录')
    expect(view).toContain('PhysicalExamEditor')
    expect(view).toContain('保存问诊草稿')
    expect(view).toContain('保存并生成 AI 病历')
    expect(view).not.toContain('get_emr_history')
    expect(view).not.toContain('调用编号')
    expect(view).toContain('查看完整病历')
    expect(view).not.toContain('AI 调取历史病历填写')
  })
})
