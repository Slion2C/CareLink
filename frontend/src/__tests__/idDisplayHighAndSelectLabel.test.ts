import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'
import { allergyActionLabel, emrSectionLabel } from '../utils/labels'

function src(rel: string): string {
  return readFileSync(resolve(__dirname, '..', rel), 'utf8')
}

describe('编号展示高严重 + 下拉选中态 label', () => {
  it('过敏审计动作与病历章节码中文化，未知码不裸露', () => {
    expect(allergyActionLabel('CREATE')).toBe('新增过敏记录')
    expect(allergyActionLabel('REVIEW_CONFIRMED')).toBe('复核确认过敏')
    expect(allergyActionLabel('REVIEW_NONE_KNOWN')).toBe('复核为无已知过敏')
    expect(allergyActionLabel('WHATEVER_CODE')).toBe('过敏档案变更')
    expect(emrSectionLabel('HPI')).toBe('现病史')
    expect(emrSectionLabel('treatmentPlan')).toBe('处理计划')
    expect(emrSectionLabel('chiefComplaint')).toBe('主诉')
    expect(emrSectionLabel('unknownSection')).toBe('病历章节')
    expect(emrSectionLabel('现病史')).toBe('现病史')
  })

  it('高严重：病房号/归档令牌/生成任务/内容哈希/预选卡/审计/隔离', () => {
    const adv = src('components/AdvancedConfigPanels.vue')
    expect(adv).toContain('room.roomNo')
    expect(adv).not.toContain('{{ room.roomNo }}（{{ room.roomId }}）')

    const emr = src('views/EmrWorkbenchView.vue')
    expect(emr).not.toContain('确认令牌 {{')
    expect(emr).not.toContain('工具调用 {{ editor.toolCallId')
    expect(emr).toContain('emrSectionLabel(item.sectionCode)')

    expect(src('components/outpatient/OutpatientCopilotAside.vue'))
      .not.toContain('generation.value.generationId')
    expect(src('components/emr/EmrFullRecordDrawer.vue')).not.toContain('内容哈希')

    const orders = src('views/OrderManagementView.vue')
    expect(orders).toContain('presetPatientTitle')
    expect(orders).toContain('fetchEncounter(encounterId)')
    expect(orders).not.toContain('当前指定住院 {{ orders.selectedEncounterId.value }}')

    const allergy = src('components/outpatient/OutpatientAllergyPanel.vue')
    expect(allergy).toContain('allergyActionLabel(row.action)')
    expect(allergy).toContain('row.actorName')
    expect(allergy).not.toContain('prop="actorUserId"')

    const admission = src('views/AdmissionListView.vue')
    expect(admission).toContain('{{ isolationText(row) }}')
    expect(admission).toContain('labelOf(row.isolationType)')
  })

  it('下拉选中态永远显示 label：失效值兜底选项/清理', () => {
    // 床位看板切病区清旧患者 + 兜底
    const bed = src('views/BedBoardView.vue')
    expect(bed).toContain('label="请选择患者"')
    expect(bed).toMatch(/async function changeWard[\s\S]*?selectedEncounterId\.value = ''/)

    // AI 抽屉医嘱预审切患者清旧 orderId、按钮按选中医嘱校验；文书类型兜底中文
    const drawer = src('components/AiAssistantDrawer.vue')
    expect(drawer).toContain('watch(() => emr.encounterId')
    expect(drawer).toContain(':disabled="!selectedOrder"')
    expect(drawer).toContain(':label="labelOf(recordType)"')

    // 助手患者加载前/失败兜底
    expect(src('components/UnifiedAiAssistant.vue')).toContain('已选患者（加载中）')

    // 护理评估患者/护理级别兜底
    const care = src('components/nursing/CareAssessmentPanel.vue')
    expect(care).toContain('label="请选择在院患者"')
    expect(care).toContain('当前护理级别')

    // 入院科室硬编码三科室外兜底
    expect(src('views/AdmissionListView.vue')).toContain("'本科室'")

    // 配置模板门诊文书类型 + 新建病历模板失效校验
    const config = src('views/ConfigManagementView.vue')
    expect(config).toContain('OUTPATIENT_INITIAL')
    expect(config).toContain('OUTPATIENT_FOLLOWUP')
    expect(src('views/EmrWorkbenchView.vue'))
      .toContain('visibleTemplates.value.some((item) => item.templateId === templateId.value)')

    // 派工自定义班次码不裸露
    expect(src('views/NursingWorkbenchView.vue')).toContain('label="自定义班次"')

    // 病区名兜底不带编号
    const wardNames = src('composables/useWardNames.ts')
    expect(wardNames).not.toContain('`病区 ${id}`')
    expect(wardNames).toContain("|| '病区'")
  })
})
