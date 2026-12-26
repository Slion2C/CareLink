import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import {
  SUPPLEMENT_SECTION_PRESETS,
  appendSupplementSection,
  availableSupplementSections,
  canRemoveSupplementSection,
  removeSupplementSection,
  sectionPlaceholder,
} from '../components/emr/emrSupplementSections'
import { emrSectionLabel } from '../utils/labels'
import type { EmrSection } from '../api/emr'

const SRC_ROOT = resolve(__dirname, '..')

describe('EMR 质控退回与补充章节契约', () => {
  it('labels 映射诊断依据与质控补充说明中文名', () => {
    expect(emrSectionLabel('auxiliaryExam')).toBe('辅助检查')
    expect(emrSectionLabel('diagnosticBasis')).toBe('诊断依据')
    expect(emrSectionLabel('qcSupplement')).toBe('质控补充说明')
  })

  it('补充章节纯函数支持去重添加、占位提示与安全移除（不删除核心章节）', () => {
    const base: EmrSection[] = [
      { code: 'chiefComplaint', title: '查房病情', content: '胸痛缓解' },
      { code: 'diagnosis', title: '目前诊断', content: '急性冠脉综合征' },
      { code: 'treatmentPlan', title: '处理计划', content: '继续治疗' },
    ]
    const available = availableSupplementSections(base)
    expect(available.map((item) => item.code)).toContain('auxiliaryExam')
    expect(available.map((item) => item.code)).toContain('diagnosticBasis')
    expect(available.map((item) => item.code)).toContain('qcSupplement')

    const withAux = appendSupplementSection(base, 'auxiliaryExam')
    expect(withAux).toHaveLength(4)
    expect(withAux[3]).toMatchObject({ code: 'auxiliaryExam', title: '辅助检查', content: '' })
    expect(sectionPlaceholder(withAux[3])).toContain('心电图')

    // 重复添加不产生重复编码（满足后端 EmrCommandService.requireSections 唯一约束）
    const dedup = appendSupplementSection(withAux, 'auxiliaryExam')
    expect(dedup).toHaveLength(4)

    // 核心章节禁止移除，补充章节可移除
    expect(canRemoveSupplementSection(withAux, 'chiefComplaint')).toBe(false)
    expect(canRemoveSupplementSection(withAux, 'diagnosis')).toBe(false)
    expect(canRemoveSupplementSection(withAux, 'treatmentPlan')).toBe(false)
    expect(canRemoveSupplementSection(withAux, 'auxiliaryExam')).toBe(true)

    const removed = removeSupplementSection(withAux, 'auxiliaryExam')
    expect(removed).toHaveLength(3)
    expect(SUPPLEMENT_SECTION_PRESETS.length).toBeGreaterThanOrEqual(4)
  })

  it('EmrWorkbenchMain 编辑器内展示质控退回原因与补充章节栏，且保留核心保存契约与 ≤500 行', () => {
    const mainSrc = readFileSync(resolve(SRC_ROOT, 'components/emr/EmrWorkbenchMain.vue'), 'utf8')
    expect(mainSrc).toContain('qcReturnReason')
    expect(mainSrc).toContain('补充章节')
    expect(mainSrc).toContain('待补充')
    expect(mainSrc).toContain('editor.saveDraft()')
    expect(mainSrc.split(/\r?\n/).length).toBeLessThanOrEqual(500)

    const bookSrc = readFileSync(resolve(SRC_ROOT, 'components/emr/EmrRecordBook.vue'), 'utf8')
    expect(bookSrc).toContain('（待补充）')
    expect(bookSrc.split(/\r?\n/).length).toBeLessThanOrEqual(500)
  })
})
