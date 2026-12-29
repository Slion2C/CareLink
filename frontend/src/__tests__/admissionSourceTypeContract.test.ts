import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'

const SRC_ROOT = resolve(__dirname, '..')

// 入院来源 sourceType 契约枚举仅 OUTPATIENT/EMERGENCY/INTERNAL；
// TRANSFER 是住院记录 admissionType（院内转入 INTERNAL 映射而来），
// 不得作为来源选项提交，否则后端校验必然拒绝（入院类型错位回归）。
describe('入院来源与入院类型不错位', () => {
  it('新建入院申请来源选项只含契约三值，不含 TRANSFER', () => {
    const dialog = readFileSync(
      resolve(SRC_ROOT, 'components/admission/AdmissionCreateDialog.vue'), 'utf8')
    expect(dialog).toContain('value="OUTPATIENT"')
    expect(dialog).toContain('value="EMERGENCY"')
    expect(dialog).toContain('value="INTERNAL"')
    expect(dialog).not.toContain('value="TRANSFER"')
  })

  it('来源标签表不含 TRANSFER', () => {
    const list = readFileSync(
      resolve(SRC_ROOT, 'components/admission/useAdmissionList.ts'), 'utf8')
    expect(list).not.toContain("TRANSFER: '转院'")
  })
})
