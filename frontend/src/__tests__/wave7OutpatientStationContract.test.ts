import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import { AxiosError, type AxiosHeaders, type InternalAxiosRequestConfig } from 'axios'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { routes, applyAuthGuards } from '../router'
import { useAuthStore } from '../stores/auth'
import { rolePermissions } from '../composables/useRolePermissions'
import { http, resetApiClientForTests, setTokenProvider } from '../api/client'
import { InpatientErrorCode, ROLE_CODES, type RoleCode } from '../types/api'
import { useOutpatientCall } from '../composables/useOutpatientCall'
import { useAllergy } from '../composables/useAllergy'
import { useOutpatientExam } from '../composables/useOutpatientExam'
import { useOutpatientPrescription } from '../composables/useOutpatientPrescription'
import type { AllergyProfileView } from '../api/allergy'
import type { OutpatientCallQueueView, OutpatientCallView, OutpatientCheckInView } from '../api/outpatientCall'
import type { ExamCheckInView, ExamOrderView } from '../api/outpatientExam'
import type {
  ArchivePrescriptionEmrView,
  PharmacyCheckInView,
  PrescriptionView,
} from '../api/outpatientPrescription'

/**
 * AGY Wave 7D-1 前端门诊医生站（ALG-01~05 / N-01~05 / SH-EXAM-01~04,06 / SH-CHK-01,03 / SH-RX-01~05）
 * 红灯契约测试（严禁编码实现方删改断言）。
 */

function fullUrlOf(config: InternalAxiosRequestConfig): string {
  const base = (config.baseURL ?? '').replace(/\/+$/, '')
  const path = config.url ?? ''
  if (/^https?:\/\//i.test(path) || path.startsWith(base + '/')) {
    return path
  }
  return `${base}${path.startsWith('/') ? '' : '/'}${path}`
}

function okEnvelope(config: InternalAxiosRequestConfig, data: unknown, status = 200) {
  return {
    data: {
      code: 200,
      message: '成功',
      data,
      traceId: 'tr-w7d1-ok',
      timestamp: '2026-12-22T00:00:00Z',
    },
    status,
    statusText: 'OK',
    headers: {},
    config,
  }
}

function errEnvelope(config: InternalAxiosRequestConfig, httpStatus: number, code: number, message: string) {
  return new AxiosError(message, 'ERR_BAD_REQUEST', config, undefined, {
    data: {
      code,
      message,
      data: null,
      traceId: 'tr-w7d1-err-' + code,
      timestamp: '2026-12-22T00:00:00Z',
    },
    status: httpStatus,
    statusText: 'Error',
    headers: {} as AxiosHeaders,
    config,
  })
}

function sampleProfile(overrides: Partial<AllergyProfileView> = {}): AllergyProfileView {
  return {
    patientId: '10001',
    allergyStatus: 'UNKNOWN',
    version: 0,
    reviewedBy: null,
    reviewedAt: null,
    updatedAt: '2026-12-22T00:00:00Z',
    items: [],
    ...overrides,
  }
}

function sampleExamOrder(overrides: Partial<ExamOrderView> = {}): ExamOrderView {
  return {
    examOrderId: '7001',
    examOrderNo: 'EO202612220001',
    registrationId: '60001',
    patientId: '10001',
    doctorId: '3001',
    departmentId: '1001',
    clinicalDiagnosis: '急性支气管炎',
    payOrderNo: null,
    payStatus: null,
    payerUserId: null,
    totalAmount: 25,
    itemCount: 1,
    allDone: false,
    adviceStatus: 'PENDING',
    cancelState: 'NONE',
    version: 0,
    items: [
      {
        examRequestId: '701',
        medicalTechnologyId: '21',
        examType: 'INSPECTION',
        requestInfo: '血常规排查感染',
        itemName: '血常规',
        itemPrice: 25,
        quantity: 1,
        examState: 'OPENED',
        checkInStatus: 'NOT_CHECKED_IN',
        equipmentId: null,
        assignReason: null,
        examResult: null,
        resultFileId: null,
        finishTime: null,
        executorDoctorId: null,
      },
    ],
    ...overrides,
  }
}

function samplePrescription(overrides: Partial<PrescriptionView> = {}): PrescriptionView {
  return {
    prescriptionId: '9001',
    prescriptionNo: 'CF202612220001',
    registrationId: '60001',
    patientId: '10001',
    doctorId: '3001',
    departmentId: '1001',
    diagnosis: '急性支气管炎',
    examOrderId: '7001',
    previousPrescriptionNo: null,
    pharmacyStatus: 'CONFIRMED',
    payOrderNo: null,
    payStatus: null,
    payerUserId: null,
    refundNo: null,
    shortages: null,
    checkInTime: null,
    callTime: null,
    arriveTime: null,
    reviewResult: null,
    reviewRemark: null,
    returnReason: null,
    pharmacistId: null,
    dispensedAt: null,
    createdAt: '2026-12-22T00:00:00Z',
    updatedAt: '2026-12-22T00:00:00Z',
    version: 0,
    totalAmount: 36,
    interactionUnchecked: false,
    interactionWarnings: [],
    items: [
      {
        prescriptionItemId: '9101',
        drugId: '5',
        drugName: '阿莫西林胶囊',
        drugUsage: '每次1粒，每日3次',
        drugNumber: 2,
        drugPrice: 18,
        amount: 36,
      },
    ],
    ...overrides,
  }
}

describe('Wave 7D-1 Outpatient Station Frontend Contract', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
  })

  afterEach(() => {
    resetApiClientForTests()
    http.defaults.adapter = undefined
  })

  it('keeps 10 ROLE_CODES intact and enforces /outpatient route and fine-grained permissions', async () => {
    expect(ROLE_CODES).toHaveLength(10)

    const router = createRouter({ history: createMemoryHistory(), routes })
    applyAuthGuards(router)

    await router.push('/outpatient')
    await router.isReady()
    expect(router.currentRoute.value.path).toBe('/login/outpatient')

    const auth = useAuthStore()
    auth.setSession({ userId: '9001', username: 'admin', roles: ['ADMIN'], token: 'tok-admin', wardIds: [] })
    await router.push('/outpatient')
    expect(router.currentRoute.value.path).toBe('/config')

    auth.setSession({
      userId: '9002',
      username: 'mixed',
      roles: ['ADMIN', 'ATTENDING'],
      token: 'tok-mixed',
      wardIds: ['W01'],
    })
    await router.push('/outpatient')
    expect(router.currentRoute.value.path).toBe('/config')

    const clinicalRoles: RoleCode[] = ['RESIDENT', 'ATTENDING', 'CHIEF', 'NURSE', 'HEAD_NURSE', 'QC_OFFICER']
    for (const role of clinicalRoles) {
      auth.setSession({ userId: '2001', username: role, roles: [role], token: 'tok-' + role, wardIds: ['W01'] })
      await router.push('/outpatient')
      expect(router.currentRoute.value.path).toBe('/outpatient')
    }

    // 门诊医生角色（DOCTOR 为基础，RESIDENT/ATTENDING/CHIEF 演示兼容）专属开单/叫号/开方权限
    for (const doc of ['DOCTOR', 'RESIDENT', 'ATTENDING', 'CHIEF'] as RoleCode[]) {
      const p = rolePermissions([doc])
      expect(p.canAccessOutpatientStation).toBe(true)
      expect(p.canCheckInOutpatientOrder).toBe(true)
      expect(p.canReviewAllergy).toBe(true)
      expect(p.canViewAllergy).toBe(true)
    }

    // 护士两角色可签到与过敏复核，但不可叫号/开单/开方
    for (const nurse of ['NURSE', 'HEAD_NURSE'] as RoleCode[]) {
      const p = rolePermissions([nurse])
      expect(p.canAccessOutpatientStation).toBe(false)
      expect(p.canCheckInOutpatientOrder).toBe(true)
      expect(p.canReviewAllergy).toBe(true)
      expect(p.canViewAllergy).toBe(true)
    }

    // QC_OFFICER 仅只读查看过敏史/处方/检查，不可签到/复核/开单
    const qc = rolePermissions(['QC_OFFICER'])
    expect(qc.canAccessOutpatientStation).toBe(false)
    expect(qc.canCheckInOutpatientOrder).toBe(false)
    expect(qc.canReviewAllergy).toBe(false)
    expect(qc.canViewAllergy).toBe(true)

    // 纯 EXAM_DOCTOR/PHARMACIST 不得进入门诊工作站，且不放宽住院临床/签名权限
    for (const role of ['EXAM_DOCTOR', 'PHARMACIST'] as RoleCode[]) {
      const p = rolePermissions([role])
      expect(p.canAccessOutpatientStation).toBe(false)
      expect(p.canCheckInOutpatientOrder).toBe(false)
      expect(p.canReviewAllergy).toBe(false)
      expect(p.canViewAllergy).toBe(false)
      expect(p.showClinicalNav).toBe(false)
      expect(p.canSignInpatientEmr).toBe(false)
      expect(p.canEditEmr).toBe(false)
      auth.setSession({ userId: '2002', username: role, roles: [role], token: 'tok-' + role, wardIds: [] })
      await router.push('/outpatient')
      expect(router.currentRoute.value.path).not.toBe('/outpatient')
    }

    // DOCTOR 可进门诊工作站（含路由），但住院签名仍仅 ATTENDING/CHIEF
    expect(rolePermissions(['DOCTOR']).canSignInpatientEmr).toBe(false)
    expect(rolePermissions(['DOCTOR']).showClinicalNav).toBe(false)
    auth.setSession({ userId: '2003', username: 'doctor', roles: ['DOCTOR'], token: 'tok-doctor', wardIds: [] })
    await router.push('/outpatient')
    expect(router.currentRoute.value.path).toBe('/outpatient')

    // DOCTOR+EXAM_DOCTOR 组合可进门诊工作站
    const combo = rolePermissions(['DOCTOR', 'EXAM_DOCTOR'])
    expect(combo.canAccessOutpatientStation).toBe(true)
    expect(combo.canCheckInOutpatientOrder).toBe(true)
    expect(combo.canReviewAllergy).toBe(true)
    expect(combo.canViewAllergy).toBe(true)
    auth.setSession({
      userId: '2004',
      username: 'doctor-exam',
      roles: ['DOCTOR', 'EXAM_DOCTOR'],
      token: 'tok-doctor-exam',
      wardIds: [],
    })
    await router.push('/outpatient')
    expect(router.currentRoute.value.path).toBe('/outpatient')

    // ADMIN 及混合 ADMIN 严格剥离门诊临床权限
    for (const roles of [['ADMIN'], ['ADMIN', 'CHIEF'], ['ADMIN', 'DOCTOR']] as RoleCode[][]) {
      const p = rolePermissions(roles)
      expect(p.canAccessOutpatientStation).toBe(false)
      expect(p.canCheckInOutpatientOrder).toBe(false)
      expect(p.canReviewAllergy).toBe(false)
      expect(p.canViewAllergy).toBe(false)
    }
  })

  it('covers N-01~05 call queue and ALG-01~05 allergy contracts with conflict refresh and UNKNOWN guard', async () => {
    setTokenProvider(() => 'tok-doc')
    const calls: Array<{ method: string; url: string; key?: string }> = []
    let reviewAttempt = 0

    const checkInView: OutpatientCheckInView = {
      registrationId: '60001',
      patientId: '10001',
      doctorId: '3001',
      departmentId: '1001',
      visitDate: '2026-12-22',
      status: 'CHECKED_IN',
      queueNo: 1,
      checkedInAt: '2026-12-22T01:00:00Z',
    }
    const callView: OutpatientCallView = {
      registrationId: '60001',
      patientId: '10001',
      doctorId: '3001',
      visitDate: '2026-12-22',
      status: 'IN_PROGRESS',
      queueNo: 1,
      calledBy: '3001',
      calledAt: '2026-12-22T01:05:00Z',
      callCount: 1,
      skipReason: null,
    }
    const queueView: OutpatientCallQueueView = {
      doctorId: '3001',
      visitDate: '2026-12-22',
      currentCall: callView,
      waiting: [],
    }

    http.defaults.adapter = async (config) => {
      const method = (config.method ?? 'get').toUpperCase()
      const url = fullUrlOf(config)
      const headers = config.headers as Record<string, unknown> | undefined
      const key = typeof headers?.['Idempotency-Key'] === 'string' ? headers['Idempotency-Key'] : undefined
      calls.push({ method, url, key })

      if (method === 'POST' && url === '/api/inpatient/v1/outpatient-visits/60001/check-in') return okEnvelope(config, checkInView)
      if (method === 'GET' && url === '/api/inpatient/v1/outpatient-visits/call-queue') return okEnvelope(config, queueView)
      if (method === 'POST' && url === '/api/inpatient/v1/outpatient-visits/call-next') return okEnvelope(config, callView)
      if (method === 'POST' && url === '/api/inpatient/v1/outpatient-visits/60001/call') return okEnvelope(config, { ...callView, callCount: 2 })
      if (method === 'POST' && url === '/api/inpatient/v1/outpatient-visits/60001/skip') return okEnvelope(config, { ...callView, status: 'SKIPPED', skipReason: '未到诊室' })

      if (method === 'GET' && url === '/api/inpatient/v1/patients/10001/allergies') {
        return okEnvelope(config, sampleProfile({ version: reviewAttempt > 0 ? 1 : 0 }))
      }
      if (method === 'POST' && url === '/api/inpatient/v1/patients/10001/allergies') {
        return okEnvelope(config, {
          patientId: '10001',
          allergyId: '301',
          status: 'CONFIRMED',
          allergyStatus: 'HAS_ALLERGY',
          version: 1,
        }, 201)
      }
      if (method === 'PATCH' && url === '/api/inpatient/v1/patients/10001/allergies/review') {
        reviewAttempt += 1
        if (reviewAttempt === 1) {
          throw errEnvelope(config, 409, InpatientErrorCode.VERSION_CONFLICT, '过敏档案版本冲突，请刷新')
        }
        return okEnvelope(config, {
          patientId: '10001',
          allergyStatus: 'NONE_KNOWN',
          version: 2,
          allergyId: null,
          status: null,
          reviewedAt: '2026-12-22T01:10:00Z',
        })
      }
      if (method === 'PATCH' && url === '/api/inpatient/v1/patients/10001/allergies/301') {
        return okEnvelope(config, sampleProfile({ allergyStatus: 'HAS_ALLERGY', version: 3 }))
      }
      if (method === 'GET' && url === '/api/inpatient/v1/patients/10001/allergies/history') {
        return okEnvelope(config, { items: [], page: 1, size: 10, total: 0, pages: 0 })
      }
      throw errEnvelope(config, 404, InpatientErrorCode.NOT_FOUND, 'Unexpected ' + method + ' ' + url)
    }

    const callStation = useOutpatientCall()
    await callStation.checkIn('60001')
    await callStation.loadQueue('2026-12-22')
    await callStation.callNext('2026-12-22')
    await callStation.callPatient('60001')
    await callStation.skipPatient('60001', '未到诊室')

    const allergy = useAllergy()
    await allergy.loadProfile('10001', { purpose: 'OUTPATIENT', registrationId: '60001' })
    expect(allergy.isAllergyUnknown.value).toBe(true)

    await allergy.createAllergy('10001', {
      allergyType: 'DRUG',
      allergenName: '青霉素',
      reaction: '皮疹',
      severity: 'MODERATE',
      purpose: 'OUTPATIENT',
      registrationId: '60001',
    })

    // 首次复核遇到 50007 版本冲突：自动刷新最新档案并保留冲突提示
    await expect(
      allergy.reviewAllergy('10001', {
        version: 0,
        decision: 'NONE_KNOWN',
        purpose: 'OUTPATIENT',
        registrationId: '60001',
      }),
    ).rejects.toThrow()
    expect(allergy.errorMessage.value).toContain('冲突')
    expect(allergy.profile.value?.version).toBe(1)

    await allergy.reviewAllergy('10001', {
      version: 1,
      decision: 'NONE_KNOWN',
      purpose: 'OUTPATIENT',
      registrationId: '60001',
    })
    await allergy.updateAllergy('10001', '301', {
      version: 2,
      reaction: '全身红疹',
      purpose: 'OUTPATIENT',
      registrationId: '60001',
    })
    await allergy.loadHistory('10001', { purpose: 'OUTPATIENT', registrationId: '60001', page: 1, size: 10 })

    const writeCalls = calls.filter((c) => c.method === 'POST' || c.method === 'PATCH')
    expect(writeCalls.length).toBeGreaterThanOrEqual(8)
    for (const c of writeCalls) {
      expect(c.key).toBeTruthy()
    }
  })

  it('covers SH-EXAM/SH-CHK/SH-RX contracts, interactionUnchecked warning, LEGACY guard, and zero storageUri', async () => {
    setTokenProvider(() => 'tok-doc')
    const calls: Array<{ method: string; url: string; key?: string }> = []

    const examCheckIn: ExamCheckInView = {
      examRequestId: '701',
      registrationId: '60001',
      checkInStatus: 'CHECKED_IN',
      checkedInAt: '2026-12-22T01:20:00Z',
      payStatus: 'PAID',
      examState: 'CHECKED_IN',
    }
    const rxArchive: ArchivePrescriptionEmrView = {
      prescriptionId: '9001',
      registrationId: '60001',
      recordId: '5501',
      versionId: '5601',
      archiveId: '8801',
      archiveNo: 'AR202612220001',
      fileId: '9901',
      status: 'ACTIVE',
      archivedAt: '2026-12-22T01:25:00Z',
    }
    const rxCheckIn: PharmacyCheckInView = {
      prescriptionId: '9001',
      prescriptionNo: 'CF202612220001',
      registrationId: '60001',
      patientId: '10001',
      checkInStatus: 'CHECKED_IN',
      checkedInAt: '2026-12-22T01:26:00Z',
      pharmacyStatus: 'CHECKED_IN',
    }

    http.defaults.adapter = async (config) => {
      const method = (config.method ?? 'get').toUpperCase()
      const url = fullUrlOf(config)
      const headers = config.headers as Record<string, unknown> | undefined
      const key = typeof headers?.['Idempotency-Key'] === 'string' ? headers['Idempotency-Key'] : undefined
      calls.push({ method, url, key })

      if (method === 'POST' && url === '/api/inpatient/v1/outpatient-visits/60001/exam-orders') {
        return okEnvelope(config, sampleExamOrder(), 201)
      }
      if (method === 'POST' && url === '/api/inpatient/v1/exam-orders/7001/submit') {
        return okEnvelope(config, sampleExamOrder({ payOrderNo: 'PAY7001', payStatus: 'PENDING_PAYMENT', version: 1 }))
      }
      if (method === 'POST' && url === '/api/inpatient/v1/exam-orders/7001/sync-payment') {
        return okEnvelope(config, sampleExamOrder({ payOrderNo: 'PAY7001', payStatus: 'PAID', version: 2 }))
      }
      if (method === 'GET' && url === '/api/inpatient/v1/exam-orders/7001') {
        return okEnvelope(config, sampleExamOrder({ payOrderNo: 'PAY7001', payStatus: 'PAID', version: 2 }))
      }
      if (method === 'POST' && url === '/api/inpatient/v1/exam-requests/701/check-in') {
        return okEnvelope(config, examCheckIn)
      }
      if (method === 'POST' && url === '/api/inpatient/v1/exam-orders/7001/cancel') {
        return okEnvelope(config, sampleExamOrder({ cancelState: 'CANCELLED', version: 3 }))
      }

      if (method === 'POST' && url === '/api/inpatient/v1/outpatient-visits/60001/prescriptions') {
        return okEnvelope(
          config,
          samplePrescription({
            interactionUnchecked: true,
            interactionWarnings: [
              { drugId: '88888', relatedDrugId: '5', severity: 'UNKNOWN', message: '知识库未覆盖，请人工核查' },
            ],
          }),
          201,
        )
      }
      if (method === 'GET' && url === '/api/inpatient/v1/outpatient-visits/60001/prescriptions') {
        return okEnvelope(config, [
          samplePrescription(),
          samplePrescription({ prescriptionId: '9000', prescriptionNo: 'CF202612210000', pharmacyStatus: 'LEGACY' }),
        ])
      }
      if (method === 'GET' && url === '/api/inpatient/v1/prescriptions/9001') {
        return okEnvelope(config, samplePrescription())
      }
      if (method === 'POST' && url === '/api/inpatient/v1/prescriptions/9001/archive-emr') {
        return okEnvelope(config, rxArchive)
      }
      if (method === 'POST' && url === '/api/inpatient/v1/prescriptions/CF202612220001/check-in') {
        return okEnvelope(config, rxCheckIn)
      }
      if (method === 'POST' && url === '/api/inpatient/v1/prescriptions/9001/cancel') {
        return okEnvelope(config, samplePrescription({ pharmacyStatus: 'CANCELLED', version: 1 }))
      }
      throw errEnvelope(config, 404, InpatientErrorCode.NOT_FOUND, 'Unexpected ' + method + ' ' + url)
    }

    const exam = useOutpatientExam()
    await exam.createOrder('60001', {
      clinicalDiagnosis: '急性支气管炎',
      items: [{ medicalTechnologyId: '21', examType: 'INSPECTION', requestInfo: '血常规', quantity: 1 }],
    })
    await exam.submitOrder('7001', { version: 0, payerUserId: '10001' })
    await exam.syncPayment('7001')
    await exam.loadOrder('7001')
    await exam.checkInRequest('701')
    await exam.cancelOrder('7001', { version: 2, reason: '暂缓检查' })

    const rx = useOutpatientPrescription()
    const created = await rx.createPrescription('60001', {
      diagnosis: '急性支气管炎',
      examOrderId: '7001',
      previousPrescriptionNo: null,
      items: [{ drugId: '5', drugUsage: '每次1粒，每日3次', drugNumber: 2 }],
    })
    expect(created.interactionUnchecked).toBe(true)
    expect(rx.lastInteractionUnchecked.value).toBe(true)
    expect(rx.lastInteractionWarnings.value).toHaveLength(1)

    await rx.loadByRegistration('60001')
    expect(rx.prescriptions.value).toHaveLength(2)
    await rx.loadDetail('9001')
    const archived = await rx.archiveEmr('9001')
    expect(archived.fileId).toBe('9901')
    await rx.checkIn('CF202612220001')
    await rx.cancel('9001', { version: 0, reason: '调整用药' })

    const writeCalls = calls.filter((c) => c.method === 'POST')
    expect(writeCalls).toHaveLength(9)
    for (const c of writeCalls) {
      expect(c.key).toBeTruthy()
    }

    // 静态安全红线：门诊新增源码绝不含 storageUri 或绕过 VITE_API_BASE_URL 的 baseURL: ''
    const srcRoot = resolve(__dirname, '..')
    for (const rel of [
      'api/allergy.ts',
      'api/outpatientCall.ts',
      'api/outpatientExam.ts',
      'api/outpatientPrescription.ts',
      'composables/useAllergy.ts',
      'composables/useOutpatientCall.ts',
      'composables/useOutpatientExam.ts',
      'composables/useOutpatientPrescription.ts',
      'views/OutpatientStationView.vue',
    ]) {
      const content = readFileSync(resolve(srcRoot, rel), 'utf8')
      expect(content).not.toContain('storageUri')
      expect(content).not.toContain('storage_uri')
      expect(content).not.toContain("baseURL: ''")
    }
  })
})
