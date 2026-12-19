import { apiRequest } from '@/api/client'
import type {
  AdminConfigItem,
  AdmissionRecord,
  BedCandidate,
  BedInfo,
  ChargeSummary,
  CriticalValueAlert,
  EmrDocument,
  EmrVersionItem,
  InpatientOrder,
  IntentAction,
  NursingTask,
  NursingTaskStatus,
  TimelineEvent,
  ToolCallLog,
} from '@/types'

export function useInpatientApi() {
  return {
    getCriticalValues: () => apiRequest<CriticalValueAlert[]>('GET', '/critical-values'),
    ackCriticalValue: (id: string, actionNote: string, handler: string) =>
      apiRequest<CriticalValueAlert>('POST', '/critical-values/ack', { id, actionNote, handler }),

    getAdmissions: () => apiRequest<AdmissionRecord[]>('GET', '/admissions'),
    createAdmission: (body: Partial<AdmissionRecord>) => apiRequest<AdmissionRecord>('POST', '/admissions', body),
    acceptAdmission: (id: string, idempotencyKey: string) =>
      apiRequest<{ duplicated: boolean; record: AdmissionRecord }>('POST', '/admissions/accept', { id, idempotencyKey }),

    getBeds: () => apiRequest<BedInfo[]>('GET', '/beds'),
    recommendBeds: (gender?: string, isolationLevel?: string) =>
      apiRequest<BedCandidate[]>('POST', '/beds/recommend', { gender, isolationLevel }),
    reserveBed: (bedId: string, patientName: string, admissionNo?: string, expectedVersion?: number, simulateConflict?: boolean) =>
      apiRequest<BedInfo>('POST', '/beds/reserve', { bedId, patientName, admissionNo, expectedVersion, simulateConflict }),
    releaseBed: (bedId: string) => apiRequest<BedInfo>('POST', '/beds/release', { bedId }),
    transferBed: (fromBedId: string, toBedId: string) =>
      apiRequest<{ from: BedInfo; to: BedInfo }>('POST', '/beds/transfer', { fromBedId, toBedId }),
    createExtraBed: (
      roomNo: string,
      reason: string,
      dailyFee: number,
      approvalLevel?: 'HEAD_NURSE' | 'SECONDARY_REVIEW',
      secondaryApprovedBy?: string,
    ) => apiRequest<BedInfo>('POST', '/beds/extra', { roomNo, reason, dailyFee, approvalLevel, secondaryApprovedBy }),

    getOrders: (admissionNo?: string) =>
      apiRequest<InpatientOrder[]>('GET', '/orders', undefined, admissionNo ? { admissionNo } : undefined),
    parseIntent: (text: string) => apiRequest<IntentAction[]>('POST', '/ai/parse-intent', { text }),
    confirmOrders: (admissionNo: string, actions: IntentAction[]) =>
      apiRequest<InpatientOrder[]>('POST', '/orders/confirm', { admissionNo, actions }),
    verifyOrder: (id: string, approve: boolean, rejectReason?: string) =>
      apiRequest<InpatientOrder>('POST', '/orders/verify', { id, approve, rejectReason }),
    stopOrder: (id: string) => apiRequest<InpatientOrder>('POST', '/orders/stop', { id }),

    getNursingTasks: () => apiRequest<NursingTask[]>('GET', '/nursing/tasks'),
    updateNursingTask: (id: string, status: NursingTaskStatus, resultNote?: string, doubleCheckBy?: string) =>
      apiRequest<NursingTask>('POST', '/nursing/tasks/update', { id, status, resultNote, doubleCheckBy }),

    getEmrDocs: () => apiRequest<EmrDocument[]>('GET', '/emr/docs'),
    saveEmrDoc: (doc: EmrDocument) => apiRequest<EmrDocument>('POST', '/emr/save', doc),
    submitEmrReview: (id: string) => apiRequest<EmrDocument>('POST', '/emr/submit-review', { id }),
    signEmrDoc: (id: string, doctorName: string) => apiRequest<EmrDocument>('POST', '/emr/sign', { id, doctorName }),
    qcReturnEmrDoc: (id: string, reason: string) => apiRequest<EmrDocument>('POST', '/emr/qc-return', { id, reason }),
    archiveEmrDoc: (id: string, confirmToken: string, operator: string) =>
      apiRequest<{ doc: EmrDocument; log: ToolCallLog }>('POST', '/emr/archive', { id, confirmToken, operator }),
    getEmrVersions: () => apiRequest<EmrVersionItem[]>('GET', '/emr/versions'),
    getToolLogs: () => apiRequest<ToolCallLog[]>('GET', '/emr/tool-logs'),

    getDischargeSummary: () =>
      apiRequest<{ charges: ChargeSummary; timeline: TimelineEvent[] }>('GET', '/discharge/summary'),
    settleMock: () => apiRequest<ChargeSummary>('POST', '/discharge/settle-mock'),

    getAdminConfigs: () => apiRequest<AdminConfigItem[]>('GET', '/admin/configs'),
  }
}
