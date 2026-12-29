import { computed } from 'vue'
import { useAuthStore } from '../stores/auth'
import { OUTPATIENT_DOCTOR_ROLES, type RoleCode, type WorkstationMode } from '../types/api'

const CLINICAL_NAV: RoleCode[] = ['RESIDENT', 'ATTENDING', 'CHIEF', 'NURSE', 'HEAD_NURSE', 'QC_OFFICER']

export interface RolePermissionFlags {
  showClinicalNav: boolean
  navAdmissions: boolean
  navBeds: boolean
  navOrders: boolean
  navNursing: boolean
  navEmr: boolean
  navQc: boolean
  navDischarge: boolean
  navHandover: boolean
  showConfig: boolean
  canCreateAdmission: boolean
  canAcceptAdmission: boolean
  canCancelAdmission: boolean
  canRecommendBed: boolean
  canManageBed: boolean
  canApproveOverflowBed: boolean
  canAdmit: boolean
  canTransferOrReissue: boolean
  canRecommendDoctor: boolean
  canAssignDoctor: boolean
  canAcceptDoctor: boolean
  canManageOrders: boolean
  canVerifyOrders: boolean
  canAssignNursingTasks: boolean
  canExecuteNursingTasks: boolean
  canManageConsultations: boolean
  canEditEmr: boolean
  canSignInpatientEmr: boolean
  canSignOutpatientEmr: boolean
  canArchiveInpatientEmr: boolean
  canArchiveOutpatientEmr: boolean
  canUseAiAssistant: boolean
  canQcReturnEmr: boolean
  canInitiateDischarge: boolean
  canManageCharges: boolean
  canCompleteDischarge: boolean
  canCancelDischarge: boolean
  canAckCriticalValue: boolean
  canAccessOutpatientStation: boolean
  canCheckInOutpatientOrder: boolean
  canReviewAllergy: boolean
  canViewAllergy: boolean
  /** issue #23 护理级别分期评估与服务推荐入口：仅护士/护士长。 */
  canManageCareAssessment: boolean
  /** issue #23 医生在医嘱页的服务推荐入口：仅住院医生（住院医师/主治/主任）。 */
  canDoctorServiceRecommendation: boolean
}

export function rolePermissions(
  roles: readonly RoleCode[],
  workspace?: WorkstationMode | null,
): RolePermissionFlags {
  const has = (...wanted: RoleCode[]) => wanted.some((role) => roles.includes(role))
  const clinicalNav = has(...CLINICAL_NAV) && !has('ADMIN')
  const doctor = has('RESIDENT', 'ATTENDING', 'CHIEF')
  const nurseLine = has('NURSE', 'HEAD_NURSE')
  const qc = has('QC_OFFICER')
  return {
    showClinicalNav: clinicalNav,
    // 导航按住院职责划分：医生线全临床但不下发护理任务；护理线床位/医嘱校对/
    // 护理任务与工作量/交接，护士长另加接收与出院结算；质控只留质控看板、护理
    // 任务只读与病历只读。
    navAdmissions: doctor || has('HEAD_NURSE'),
    navBeds: doctor || nurseLine,
    navOrders: (doctor || nurseLine) && !has('ADMIN'),
    navNursing: nurseLine || qc,
    navEmr: doctor || nurseLine || qc,
    navQc: doctor || qc,
    navDischarge: doctor || has('HEAD_NURSE'),
    navHandover: doctor || nurseLine,
    showConfig: has('ADMIN'),
    canCreateAdmission: has('RESIDENT', 'ATTENDING', 'CHIEF') || (has('DOCTOR') && workspace === 'OUTPATIENT'),
    // 接收：护士长走旧路径/新路径；主任医师(Chief)可走新安置路径确认超限临时加床接收
    canAcceptAdmission: has('HEAD_NURSE', 'CHIEF'),
    canCancelAdmission: has('RESIDENT', 'ATTENDING', 'CHIEF', 'HEAD_NURSE'),
    canRecommendBed: has('RESIDENT', 'ATTENDING', 'CHIEF', 'NURSE', 'HEAD_NURSE'),
    canManageBed: has('HEAD_NURSE', 'CHIEF'),
    canApproveOverflowBed: has('CHIEF'),
    canAdmit: has('HEAD_NURSE', 'NURSE', 'ATTENDING', 'CHIEF'),
    canTransferOrReissue: has('HEAD_NURSE', 'CHIEF'),
    canRecommendDoctor: has('RESIDENT', 'ATTENDING', 'CHIEF', 'NURSE', 'HEAD_NURSE'),
    canAssignDoctor: has('HEAD_NURSE', 'CHIEF', 'ATTENDING'),
    canAcceptDoctor: has('RESIDENT', 'ATTENDING', 'CHIEF'),
    canManageOrders: has('RESIDENT', 'ATTENDING', 'CHIEF'),
    canVerifyOrders: has('NURSE', 'HEAD_NURSE'),
    canAssignNursingTasks: has('HEAD_NURSE'),
    canExecuteNursingTasks: has('NURSE', 'HEAD_NURSE'),
    canManageConsultations: has(...OUTPATIENT_DOCTOR_ROLES) && !has('ADMIN'),
    // DOCTOR 仅在门诊工作站可编辑门诊病历，不放宽住院病历编辑。
    canEditEmr: has('RESIDENT', 'ATTENDING', 'CHIEF') || (has('DOCTOR') && workspace === 'OUTPATIENT'),
    canSignInpatientEmr: has('ATTENDING', 'CHIEF'),
    canSignOutpatientEmr: has(...OUTPATIENT_DOCTOR_ROLES) && !has('ADMIN'),
    canArchiveInpatientEmr: has('ATTENDING', 'CHIEF'),
    canArchiveOutpatientEmr: has(...OUTPATIENT_DOCTOR_ROLES) && !has('ADMIN'),
    canUseAiAssistant: has(...OUTPATIENT_DOCTOR_ROLES) && !has('ADMIN'),
    canQcReturnEmr: has('QC_OFFICER'),
    canInitiateDischarge: has('RESIDENT', 'ATTENDING', 'CHIEF') && !has('ADMIN'),
    canManageCharges: has('RESIDENT', 'ATTENDING', 'CHIEF', 'HEAD_NURSE') && !has('ADMIN'),
    canCompleteDischarge: has('RESIDENT', 'ATTENDING', 'CHIEF', 'HEAD_NURSE') && !has('ADMIN'),
    canCancelDischarge: has('RESIDENT', 'ATTENDING', 'CHIEF', 'HEAD_NURSE') && !has('ADMIN'),
    canAckCriticalValue: has('RESIDENT', 'ATTENDING', 'CHIEF') && !has('ADMIN'),
    // 门诊准入：DOCTOR 为基础并保留 RESIDENT/ATTENDING/CHIEF 演示兼容；
    // 纯 EXAM_DOCTOR/PHARMACIST 不放行，叠加 DOCTOR（如 DOCTOR+EXAM_DOCTOR）可进。
    // 住院临床权限（含签名 ATTENDING/CHIEF）不因新角色放宽，见上方各住院标志。
    canAccessOutpatientStation: has(...OUTPATIENT_DOCTOR_ROLES) && !has('ADMIN'),
    canCheckInOutpatientOrder:
      has(...OUTPATIENT_DOCTOR_ROLES, 'NURSE', 'HEAD_NURSE') && !has('ADMIN'),
    canReviewAllergy: has(...OUTPATIENT_DOCTOR_ROLES, 'NURSE', 'HEAD_NURSE') && !has('ADMIN'),
    canViewAllergy: (clinicalNav || has(...OUTPATIENT_DOCTOR_ROLES)) && !has('ADMIN'),
    canManageCareAssessment: nurseLine && !has('ADMIN'),
    canDoctorServiceRecommendation: doctor && !has('ADMIN'),
  }
}

export function canCancelAdmissionStatus(status: string): boolean {
  return status === 'DRAFT' || status === 'SUBMITTED' || status === 'ACCEPTED' || status === 'WAIT_BED'
}

export function useRolePermissions() {
  const auth = useAuthStore()
  const flags = computed(() => rolePermissions(auth.roles, auth.workspace))
  return {
    showClinicalNav: computed(() => flags.value.showClinicalNav),
    navAdmissions: computed(() => flags.value.navAdmissions),
    navBeds: computed(() => flags.value.navBeds),
    navOrders: computed(() => flags.value.navOrders),
    navNursing: computed(() => flags.value.navNursing),
    navEmr: computed(() => flags.value.navEmr),
    navQc: computed(() => flags.value.navQc),
    navDischarge: computed(() => flags.value.navDischarge),
    navHandover: computed(() => flags.value.navHandover),
    showConfig: computed(() => flags.value.showConfig),
    canCreateAdmission: computed(() => flags.value.canCreateAdmission),
    canAcceptAdmission: computed(() => flags.value.canAcceptAdmission),
    canCancelAdmission: computed(() => flags.value.canCancelAdmission),
    canRecommendBed: computed(() => flags.value.canRecommendBed),
    canManageBed: computed(() => flags.value.canManageBed),
    canApproveOverflowBed: computed(() => flags.value.canApproveOverflowBed),
    canAdmit: computed(() => flags.value.canAdmit),
    canTransferOrReissue: computed(() => flags.value.canTransferOrReissue),
    canRecommendDoctor: computed(() => flags.value.canRecommendDoctor),
    canAssignDoctor: computed(() => flags.value.canAssignDoctor),
    canAcceptDoctor: computed(() => flags.value.canAcceptDoctor),
    canManageOrders: computed(() => flags.value.canManageOrders),
    canVerifyOrders: computed(() => flags.value.canVerifyOrders),
    canAssignNursingTasks: computed(() => flags.value.canAssignNursingTasks),
    canExecuteNursingTasks: computed(() => flags.value.canExecuteNursingTasks),
    canManageConsultations: computed(() => flags.value.canManageConsultations),
    canEditEmr: computed(() => flags.value.canEditEmr),
    canSignInpatientEmr: computed(() => flags.value.canSignInpatientEmr),
    canSignOutpatientEmr: computed(() => flags.value.canSignOutpatientEmr),
    canArchiveInpatientEmr: computed(() => flags.value.canArchiveInpatientEmr),
    canArchiveOutpatientEmr: computed(() => flags.value.canArchiveOutpatientEmr),
    canUseAiAssistant: computed(() => flags.value.canUseAiAssistant),
    canQcReturnEmr: computed(() => flags.value.canQcReturnEmr),
    canInitiateDischarge: computed(() => flags.value.canInitiateDischarge),
    canManageCharges: computed(() => flags.value.canManageCharges),
    canCompleteDischarge: computed(() => flags.value.canCompleteDischarge),
    canCancelDischarge: computed(() => flags.value.canCancelDischarge),
    canAckCriticalValue: computed(() => flags.value.canAckCriticalValue),
    canAccessOutpatientStation: computed(() => flags.value.canAccessOutpatientStation),
    canCheckInOutpatientOrder: computed(() => flags.value.canCheckInOutpatientOrder),
    canReviewAllergy: computed(() => flags.value.canReviewAllergy),
    canViewAllergy: computed(() => flags.value.canViewAllergy),
    canManageCareAssessment: computed(() => flags.value.canManageCareAssessment),
    canDoctorServiceRecommendation: computed(() => flags.value.canDoctorServiceRecommendation),
  }
}
