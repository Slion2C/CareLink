import { describe, expect, it } from 'vitest'
import { rolePermissions } from '../composables/useRolePermissions'

describe('outpatient pure DOCTOR permission alignment', () => {
  it('allows pure DOCTOR to create admission applications only in OUTPATIENT workspace', () => {
    expect(rolePermissions(['DOCTOR'], 'OUTPATIENT').canCreateAdmission).toBe(true)
    expect(rolePermissions(['DOCTOR'], 'INPATIENT').canCreateAdmission).toBe(false)
    expect(rolePermissions(['DOCTOR']).canCreateAdmission).toBe(false)
    expect(rolePermissions(['EXAM_DOCTOR'], 'OUTPATIENT').canCreateAdmission).toBe(false)
    expect(rolePermissions(['PHARMACIST'], 'OUTPATIENT').canCreateAdmission).toBe(false)
  })
})
