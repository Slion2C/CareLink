import { OUTPATIENT_DOCTOR_ROLES } from '../types/api'
import type { ParsedAccessToken } from './jwt'

export function inpatientManualTokenError(
  parsed: Pick<ParsedAccessToken, 'workstation'>,
): string | null {
  if (parsed.workstation === 'OUTPATIENT') {
    return '该令牌为门诊医生站专用，请前往门诊医生站登录'
  }
  return null
}

export function outpatientManualTokenError(
  parsed: Pick<ParsedAccessToken, 'roles' | 'workstation'>,
): string | null {
  if (parsed.workstation === 'INPATIENT') {
    return '该令牌为住院工作站专用，请前往住院工作站登录'
  }
  if (parsed.roles.includes('ADMIN')) {
    return '管理员令牌不能登录门诊医生站'
  }
  const hasOutpatientDoctor = parsed.roles.some((role) =>
    OUTPATIENT_DOCTOR_ROLES.includes(role))
  if (!hasOutpatientDoctor) {
    return '仅医生角色可以登录门诊医生站'
  }
  return null
}
