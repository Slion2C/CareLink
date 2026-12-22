import { computed } from 'vue'
import { useAuthStore } from '../stores/auth'
import type { RoleCode } from '../types/api'

const CLINICAL_NAV: RoleCode[] = ['RESIDENT', 'ATTENDING', 'CHIEF', 'NURSE', 'HEAD_NURSE', 'QC_OFFICER']

export interface RolePermissionFlags {
  showClinicalNav: boolean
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
}

export function rolePermissions(roles: readonly RoleCode[]): RolePermissionFlags {
  const has = (...wanted: RoleCode[]) => wanted.some((role) => roles.includes(role))
  const clinicalNav = has(...CLINICAL_NAV) && !has('ADMIN')
  return {
    showClinicalNav: clinicalNav,
    showConfig: has('ADMIN'),
    canCreateAdmission: has('RESIDENT', 'ATTENDING', 'CHIEF'),
    canAcceptAdmission: has('HEAD_NURSE'),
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
    canManageConsultations: has('RESIDENT', 'ATTENDING', 'CHIEF'),
    canEditEmr: has('RESIDENT', 'ATTENDING', 'CHIEF'),
    canSignInpatientEmr: has('ATTENDING', 'CHIEF'),
    canSignOutpatientEmr: has('RESIDENT', 'ATTENDING', 'CHIEF'),
    canArchiveInpatientEmr: has('ATTENDING', 'CHIEF'),
    canArchiveOutpatientEmr: has('RESIDENT', 'ATTENDING', 'CHIEF'),
    canUseAiAssistant: has('RESIDENT', 'ATTENDING', 'CHIEF'),
    canQcReturnEmr: has('QC_OFFICER'),
    canInitiateDischarge: has('RESIDENT', 'ATTENDING', 'CHIEF') && !has('ADMIN'),
    canManageCharges: has('RESIDENT', 'ATTENDING', 'CHIEF', 'HEAD_NURSE') && !has('ADMIN'),
    canCompleteDischarge: has('RESIDENT', 'ATTENDING', 'CHIEF', 'HEAD_NURSE') && !has('ADMIN'),
    canCancelDischarge: has('RESIDENT', 'ATTENDING', 'CHIEF', 'HEAD_NURSE') && !has('ADMIN'),
    canAckCriticalValue: has('RESIDENT', 'ATTENDING', 'CHIEF') && !has('ADMIN'),
    canAccessOutpatientStation: has('RESIDENT', 'ATTENDING', 'CHIEF') && !has('ADMIN'),
    canCheckInOutpatientOrder: has('RESIDENT', 'ATTENDING', 'CHIEF', 'NURSE', 'HEAD_NURSE') && !has('ADMIN'),
    canReviewAllergy: has('RESIDENT', 'ATTENDING', 'CHIEF', 'NURSE', 'HEAD_NURSE') && !has('ADMIN'),
    canViewAllergy: clinicalNav,
  }
}

export function canCancelAdmissionStatus(status: string): boolean {
  return status === 'DRAFT' || status === 'SUBMITTED' || status === 'ACCEPTED' || status === 'WAIT_BED'
}

export function useRolePermissions() {
  const auth = useAuthStore()
  const flags = computed(() => rolePermissions(auth.roles))
  return {
    showClinicalNav: computed(() => flags.value.showClinicalNav),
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
  }
}
