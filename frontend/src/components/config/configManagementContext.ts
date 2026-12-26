import type { useConfigManagement } from './useConfigManagement'

export type ConfigManagementCtx = ReturnType<typeof useConfigManagement> & {
  labelOf: typeof import('@/utils/labels').labelOf
  nameWithId: typeof import('@/utils/labels').nameWithId
  bedStatusLabel: typeof import('@/utils/labels').bedStatusLabel
  pathwayItemCategoryLabel: typeof import('@/utils/labels').pathwayItemCategoryLabel
  DEPARTMENT_OPTIONS: typeof import('@/utils/clinicalDictionaries').DEPARTMENT_OPTIONS
}
