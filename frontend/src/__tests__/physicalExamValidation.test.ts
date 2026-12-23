import { describe, expect, it } from 'vitest'
import { emptyPhysicalExam, invalidVitalMessages, validatePhysicalExam } from '../utils/physicalExam'

describe('physical exam vital validation', () => {
  it('flags physiologically impossible values as invalid', () => {
    const form = { ...emptyPhysicalExam(), temperature: '99', spo2: '150', pain: '11' }
    const issues = validatePhysicalExam(form)
    expect(issues).toHaveLength(3)
    expect(issues.every((issue) => issue.level === 'invalid')).toBe(true)
  })

  it('flags out-of-reference but plausible values as abnormal only', () => {
    const form = { ...emptyPhysicalExam(), temperature: '38.5', systolic: '160', diastolic: '95' }
    const issues = validatePhysicalExam(form)
    expect(issues).toHaveLength(3)
    expect(issues.every((issue) => issue.level === 'abnormal')).toBe(true)
  })

  it('rejects systolic not above diastolic and accepts normal vitals', () => {
    const bad = { ...emptyPhysicalExam(), systolic: '80', diastolic: '120' }
    expect(validatePhysicalExam(bad).some((issue) => issue.level === 'invalid')).toBe(true)
    const ok = { ...emptyPhysicalExam(), temperature: '36.5', pulse: '72', systolic: '120', diastolic: '80', spo2: '98' }
    expect(validatePhysicalExam(ok)).toEqual([])
  })

  it('extracts invalid messages from serialized text for save blocking', () => {
    expect(invalidVitalMessages('生命体征：体温 99 ℃，脉搏 72 次/分')).toHaveLength(1)
    expect(invalidVitalMessages('生命体征：体温 38.5 ℃')).toEqual([])
  })
})
