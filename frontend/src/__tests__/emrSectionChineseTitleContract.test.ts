import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'
import { emrSectionTitle } from '../utils/labels'
import { resolveEmrRecordIssues } from '../components/emr/emrRecordIssues'

const ROOT = resolve(__dirname, '..')

describe('病历章节中文标题契约（禁止 chiefComplaint 等英文码裸露）', () => {
  it('emrSectionTitle 将英文 code 或等于英文 code 的 title 映射为中文，同时保留合法中文自定义标题', () => {
    expect(emrSectionTitle({ code: 'chiefComplaint', title: 'chiefComplaint' })).toBe('主诉')
    expect(emrSectionTitle({ code: 'chiefComplaint', title: '' })).toBe('主诉')
    expect(emrSectionTitle({ code: 'presentIllness', title: 'presentIllness' })).toBe('现病史')
    expect(emrSectionTitle({ code: 'physicalExam', title: 'physicalExam' })).toBe('体格检查')
    expect(emrSectionTitle({ code: 'diagnosis', title: 'diagnosis' })).toBe('初步诊断')
    expect(emrSectionTitle({ code: 'treatmentPlan', title: 'treatmentPlan' })).toBe('处理计划')
    expect(emrSectionTitle({ code: 'chiefComplaint', title: '病情变化' })).toBe('病情变化')
    expect(emrSectionTitle({ code: 'chiefComplaint', title: '查房病情' })).toBe('查房病情')
    expect(emrSectionTitle({ code: 'unknownCamelKey', title: 'unknownCamelKey' })).toBe('病历章节')
  })

  it('resolveEmrRecordIssues 对空白章节的待补充提示不裸露 chiefComplaint 英文码', () => {
    const issues = resolveEmrRecordIssues({
      record: {
        recordId: 'r-1',
        recordNo: 'EMR-1',
        emrCategory: 'INPATIENT',
        recordType: 'ADMISSION',
        title: '标准入院记录',
        recordDate: '2026-12-26',
        recordSeq: 1,
        status: 'DRAFT',
        reviewStage: 'RESIDENT_DRAFT',
        qcStatus: 'ON_TIME',
        version: 0,
      },
      latestVersionNo: 1,
      sections: [
        { code: 'chiefComplaint', title: 'chiefComplaint', content: '' },
        { code: 'presentIllness', title: '', content: '' },
      ],
      unresolvedConflictCount: 0,
      unresolvedConflictSummaries: [],
    })
    const emptyIssue = issues.find((item) => item.kind === 'EMPTY_SECTIONS')
    expect(emptyIssue).toBeDefined()
    expect(emptyIssue?.detail).toContain('主诉')
    expect(emptyIssue?.detail).toContain('现病史')
    expect(emptyIssue?.detail).not.toContain('chiefComplaint')
    expect(emptyIssue?.detail).not.toContain('presentIllness')
  })

  it('EmrRecordBook / EmrWorkbenchMain / EmrFullRecordDrawer 全部经 emrSectionTitle 渲染章节名', () => {
    const book = readFileSync(resolve(ROOT, 'components/emr/EmrRecordBook.vue'), 'utf8')
    const main = readFileSync(resolve(ROOT, 'components/emr/EmrWorkbenchMain.vue'), 'utf8')
    const drawer = readFileSync(resolve(ROOT, 'components/emr/EmrFullRecordDrawer.vue'), 'utf8')

    expect(book).toContain('emrSectionTitle(section)')
    expect(book).not.toContain('<h5>{{ section.title }}</h5>')

    expect(main).toContain('emrSectionTitle(section)')
    expect(main).not.toContain('<span>{{ section.title }}</span>')

    expect(drawer).toContain('emrSectionTitle(section)')
    expect(drawer).not.toContain("{{ section.title || '病历章节' }}")
  })
})
