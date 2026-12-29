/**
 * 病区可见范围（与后端 ClinicalAccess 同口径）：
 * - ADMIN/QC_OFFICER：全部病区；
 * - wardIds 非空：只认授权病区（数字 ID 或病区编码），护士长同样受限；
 * - wardIds 为空 + NURSE/HEAD_NURSE：本地 ACTIVE 病区全部（护士病区级读，只读）；
 * - wardIds 为空 + 其他角色：只认登录科室所属病区，科室未对齐时为空，
 *   不再把 wardIds 空解释为全部病区（无授权由页面显式提示）。
 */
export interface WardScopeActor {
  wardIds?: readonly string[] | null
  departmentId?: string | null
  roles?: readonly string[] | null
}

export interface WardScopeWard {
  wardId: string
  wardCode: string
  departmentId?: string | null
  status?: string | null
}

function isActiveWard(ward: WardScopeWard): boolean {
  return !ward.status || ward.status === 'ACTIVE'
}

export function visibleWardsForActor<T extends WardScopeWard>(
  wards: readonly T[],
  actor: WardScopeActor,
): T[] {
  const roles = actor.roles ?? []
  if (roles.includes('ADMIN') || roles.includes('QC_OFFICER')) {
    return [...wards]
  }
  const wardIds = (actor.wardIds ?? []).map((id) => String(id).trim()).filter(Boolean)
  if (wardIds.length > 0) {
    const allowed = new Set(wardIds)
    return wards.filter((ward) => allowed.has(ward.wardId) || allowed.has(ward.wardCode))
  }
  if (roles.includes('HEAD_NURSE') || roles.includes('NURSE')) {
    return wards.filter(isActiveWard)
  }
  const departmentId = actor.departmentId?.trim()
  if (departmentId) {
    return wards.filter(
      (ward) => isActiveWard(ward) && String(ward.departmentId ?? '').trim() === departmentId,
    )
  }
  return []
}

export const NO_AUTHORIZED_WARD_MESSAGE =
  '当前账号没有授权病区：病区授权未下发且登录科室与本地病区科室不一致，请联系管理员确认病区授权'
