export interface ApiResponse<T> {
  code: number
  message: string
  data: T
  traceId: string
  timestamp: string
}

export interface PageResult<T> {
  items: T[]
  page: number
  size: number
  total: number
  pages: number
}

export const ROLE_CODES = [
  'RESIDENT',
  'ATTENDING',
  'CHIEF',
  'DOCTOR',
  'EXAM_DOCTOR',
  'PHARMACIST',
  'NURSE',
  'HEAD_NURSE',
  'QC_OFFICER',
  'ADMIN',
] as const

export type RoleCode = (typeof ROLE_CODES)[number]

export type WorkstationMode = 'INPATIENT' | 'OUTPATIENT'

// 门诊准入以三组联合 DOCTOR 为基础；RESIDENT/ATTENDING/CHIEF 为沈组演示兼容。
// 纯 EXAM_DOCTOR / PHARMACIST 不得进入门诊工作站（须叠加 DOCTOR 等门诊医生角色）。
export const OUTPATIENT_DOCTOR_ROLES: readonly RoleCode[] = [
  'DOCTOR',
  'RESIDENT',
  'ATTENDING',
  'CHIEF',
]

// 登录页按工作站岗位展示，不按账号角色全集展示：
// 门诊站只有“门诊医生”一个入口（职级是住院审签层级，不是门诊登录类型）；
// 住院站按住院职责展示，DOCTOR/EXAM_DOCTOR/PHARMACIST 是账号角色，不作住院登录卡片。
export const OUTPATIENT_LOGIN_ROLES: readonly RoleCode[] = ['DOCTOR']

export const INPATIENT_LOGIN_ROLES: readonly RoleCode[] = [
  'RESIDENT',
  'ATTENDING',
  'CHIEF',
  'NURSE',
  'HEAD_NURSE',
  'QC_OFFICER',
  'ADMIN',
]

export const InpatientErrorCode = {
  INVALID_PARAMETER: 50001,
  UNAUTHORIZED: 50002,
  FORBIDDEN: 50003,
  NOT_FOUND: 50004,
  STATE_CONFLICT: 50005,
  BED_CONFLICT: 50006,
  VERSION_CONFLICT: 50007,
  IDEMPOTENCY_CONFLICT: 50008,
  AI_OUTPUT_INVALID: 50009,
  EXTERNAL_DEPENDENCY_UNAVAILABLE: 50010,
  CONFIRMATION_REQUIRED: 50011,
  INTERNAL_ERROR: 50012,
} as const

export type InpatientErrorCode = (typeof InpatientErrorCode)[keyof typeof InpatientErrorCode]
