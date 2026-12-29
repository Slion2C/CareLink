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

export interface WardScopeEncounter {
  wardId?: string | null
  admittingDepartmentId?: string | null
  status?: string | null
}

/**
 * 责任病区（与后端床位/危急值/交班责任回落同口径）：后端住院列表已按读范围过滤，
 * 返回记录所在病区即本人责任/可读病区；预住院未落病区时按拟入科室对应病区。
 * 联调下医生登录科室（余组 201）与本地病区科室（1001）未对齐、wardIds 未下发时，
 * 这是医生病区页唯一可靠的病区依据，不能只按科室过滤判无授权。
 */
export function responsibleWardsForEncounters<T extends WardScopeWard>(
  wards: readonly T[],
  encounters: readonly WardScopeEncounter[],
): T[] {
  const wardIds = new Set<string>()
  const admittingDepartmentIds = new Set<string>()
  for (const encounter of encounters) {
    const wardId = encounter.wardId?.trim()
    if (wardId) {
      wardIds.add(wardId)
    } else if (!encounter.status || encounter.status === 'PRE_ADMISSION') {
      const departmentId = encounter.admittingDepartmentId?.trim()
      if (departmentId) admittingDepartmentIds.add(departmentId)
    }
  }
  return wards.filter(
    (ward) =>
      isActiveWard(ward)
      && (wardIds.has(ward.wardId)
        || admittingDepartmentIds.has(String(ward.departmentId ?? '').trim())),
  )
}

/** 病区页可选病区：授权病区 ∪ 责任病区，保持病区列表原序去重。 */
export function visibleWardsWithResponsible<T extends WardScopeWard>(
  wards: readonly T[],
  actor: WardScopeActor,
  encounters: readonly WardScopeEncounter[],
): T[] {
  const allowed = new Set([
    ...visibleWardsForActor(wards, actor),
    ...responsibleWardsForEncounters(wards, encounters),
  ])
  return wards.filter((ward) => allowed.has(ward))
}

/** 病区页默认病区：优先责任病区，其次首个授权病区；均无返回 undefined。 */
export function defaultWardForActor<T extends WardScopeWard>(
  wards: readonly T[],
  actor: WardScopeActor,
  encounters: readonly WardScopeEncounter[],
): T | undefined {
  return (
    responsibleWardsForEncounters(wards, encounters)[0]
    ?? visibleWardsForActor(wards, actor)[0]
  )
}

/**
 * 病区页默认选中尝试顺序：指定患者所在病区 → 责任病区 → 其余可选病区。
 * 页面按此顺序逐个加载，首个成功即默认病区，无权病区不整页坏。
 */
export function wardCandidatesForActor<T extends WardScopeWard>(
  wards: readonly T[],
  actor: WardScopeActor,
  encounters: readonly WardScopeEncounter[],
  presetEncounter?: WardScopeEncounter | null,
): T[] {
  const presetWard = presetEncounter
    ? responsibleWardsForEncounters(wards, [presetEncounter])[0]
    : undefined
  const defaultWard = presetWard ?? defaultWardForActor(wards, actor, encounters)
  const rest = visibleWardsWithResponsible(wards, actor, encounters)
    .filter((ward) => ward.wardId !== defaultWard?.wardId)
  return defaultWard ? [defaultWard, ...rest] : rest
}

export const NO_AUTHORIZED_WARD_MESSAGE =
  '当前账号没有授权病区：病区授权未下发且登录科室与本地病区科室不一致，请联系管理员确认病区授权'
