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
  'NURSE',
  'HEAD_NURSE',
  'QC_OFFICER',
  'ADMIN',
] as const

export type RoleCode = (typeof ROLE_CODES)[number]

export type WorkstationMode = 'INPATIENT' | 'OUTPATIENT'

export const OUTPATIENT_DOCTOR_ROLES: readonly RoleCode[] = ['RESIDENT', 'ATTENDING', 'CHIEF']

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
