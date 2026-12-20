import type { ClinicalPathwayWrite, PathwayItem } from '../api/config'

export interface PathwayFormInput {
  code: string
  name: string
  departmentId?: string
  diagnosisCode: string
  diagnosisName?: string
  pathwayVersion?: string
  status: string
  description?: string
  effectiveFrom?: string
  items: PathwayItem[]
}

export function buildPathwayPayload(form: PathwayFormInput): ClinicalPathwayWrite {
  return {
    code: form.code.trim(),
    name: form.name.trim(),
    departmentId: form.departmentId?.trim() || undefined,
    diagnosisCode: form.diagnosisCode.trim(),
    diagnosisName: form.diagnosisName?.trim() || undefined,
    pathwayVersion: form.pathwayVersion?.trim() || '1.0',
    status: form.status,
    description: form.description?.trim() || undefined,
    effectiveFrom: form.effectiveFrom || undefined,
    items: form.items.map((item, index) => ({
      category: item.category,
      title: item.title.trim(),
      description: item.description?.trim() || undefined,
      offsetHours: item.offsetHours,
      dueOffsetHours: item.dueOffsetHours ?? null,
      required: item.required,
      condition: item.condition ?? null,
      action: item.action ?? null,
      sortNo: index + 1,
    })),
  }
}
