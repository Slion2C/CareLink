import type { EmrSection } from '@/api/emr'
import { emrSectionLabel } from '@/utils/labels'

export interface SupplementSectionPreset {
  code: string
  title: string
  placeholder: string
}

export const SUPPLEMENT_SECTION_PRESETS: readonly SupplementSectionPreset[] = [
  {
    code: 'auxiliaryExam',
    title: emrSectionLabel('auxiliaryExam'),
    placeholder: '请补充心电图、心肌酶、检验或影像检查结果及检查日期',
  },
  {
    code: 'diagnosticBasis',
    title: emrSectionLabel('diagnosticBasis'),
    placeholder: '请结合症状、体征与辅助检查结果说明诊断依据',
  },
  {
    code: 'qcSupplement',
    title: emrSectionLabel('qcSupplement'),
    placeholder: '请针对质控退回意见逐条说明补充与修改内容',
  },
  {
    code: 'physicalExam',
    title: emrSectionLabel('physicalExam'),
    placeholder: '请记录生命体征与重点体格检查的阳性及阴性发现',
  },
  {
    code: 'pastHistory',
    title: emrSectionLabel('pastHistory'),
    placeholder: '请补充既往疾病、手术、用药等病史信息',
  },
  {
    code: 'allergyHistory',
    title: emrSectionLabel('allergyHistory'),
    placeholder: '请记录过敏原、过敏反应及过敏史核实状态',
  },
]

function presetOf(code: string): SupplementSectionPreset | undefined {
  return SUPPLEMENT_SECTION_PRESETS.find((item) => item.code === code)
}

export function availableSupplementSections(currentSections: EmrSection[]): SupplementSectionPreset[] {
  const existingCodes = new Set(currentSections.map((section) => section.code))
  return SUPPLEMENT_SECTION_PRESETS
    .filter((item) => !existingCodes.has(item.code))
    .map((item) => ({ ...item }))
}

export function appendSupplementSection(currentSections: EmrSection[], code: string): EmrSection[] {
  const normalizedCode = code.trim()
  if (!normalizedCode || currentSections.some((section) => section.code === normalizedCode)) {
    return currentSections
  }
  const preset = presetOf(normalizedCode)
  if (!preset) {
    return currentSections
  }
  return [
    ...currentSections,
    { code: preset.code, title: preset.title, content: '' },
  ]
}

export function canRemoveSupplementSection(currentSections: EmrSection[], code: string): boolean {
  if (!presetOf(code)) {
    return false
  }
  if (currentSections.length <= 1) {
    return false
  }
  return currentSections.some((section) => section.code === code)
}

export function removeSupplementSection(currentSections: EmrSection[], code: string): EmrSection[] {
  if (!canRemoveSupplementSection(currentSections, code)) {
    return currentSections
  }
  return currentSections.filter((section) => section.code !== code)
}

export function sectionPlaceholder(section: Pick<EmrSection, 'code' | 'title'>): string {
  return presetOf(section.code)?.placeholder ?? section.title
}
