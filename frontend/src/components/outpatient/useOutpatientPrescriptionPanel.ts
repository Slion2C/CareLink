import { computed, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { labelOf } from '@/utils/labels'
import { DRUG_OPTIONS } from '@/utils/clinicalDictionaries'
import { useRolePermissions } from '@/composables/useRolePermissions'
import type { PrescriptionView } from '@/api/outpatientPrescription'
import type { OutpatientPrescriptionStation } from '@/composables/useOutpatientPrescription'

export interface OutpatientPrescriptionPanelProps {
  station: OutpatientPrescriptionStation
  registrationId: string
  patientId: string
}

export interface OutpatientPrescriptionPanelEmits {
  (e: 'update:examOrderId', value: string): void
}

const STATUS_LABEL: Record<string, string> = {
  CONFIRMED: '已确认',
  CHECKED_IN: '药房已签到',
  CALLED: '已叫号',
  REVIEWED: '已审方',
  WAIT_PAY: '待缴费',
  DISPENSED: '已发药',
  REJECTED: '已驳回',
  RETURNED: '缺药退回',
  CANCELLED: '已取消',
  LEGACY: '历史旧方',
}

export function useOutpatientPrescriptionPanel(
  props: OutpatientPrescriptionPanelProps,
  emit: OutpatientPrescriptionPanelEmits,
) {
  void emit
  const { canAccessOutpatientStation, canCheckInOutpatientOrder } = useRolePermissions()
  const detailId = ref('')
  const cancelReason = ref('')
  const reopenHint = ref('')

  function statusLabel(status: string | null | undefined): string {
    if (!status) {
      return '—'
    }
    return STATUS_LABEL[status] ?? labelOf(status)
  }

  function statusTone(status: string | null | undefined): 'success' | 'warning' | 'danger' | 'info' | undefined {
    if (!status) return undefined
    if (status === 'DISPENSED' || status === 'CONFIRMED') return 'success'
    if (status === 'REJECTED' || status === 'RETURNED' || status === 'CANCELLED') return 'danger'
    if (status === 'LEGACY') return 'info'
    return 'warning'
  }

  function shortagesText(shortages: unknown, items?: unknown): string {
    if (shortages == null) return '—'
    const itemList = (Array.isArray(items) ? items : []) as Array<Record<string, unknown> | null | undefined>
    const rows = (Array.isArray(shortages) ? shortages : [shortages]).map((item) => {
      const row = (item && typeof item === 'object' ? item : {}) as Record<string, unknown>
      const matched = itemList.find((it) => (it?.prescriptionItemId != null && String(it.prescriptionItemId) === String(row.prescriptionItemId)) || (it?.drugId != null && String(it.drugId) === String(row.drugId)))
      const explicit = String(row.drugName ?? row.name ?? '').trim()
      const name = explicit || String(matched?.drugName ?? '').trim() || ((row.drugId ?? matched?.drugId) != null ? `药品 ${row.drugId ?? matched?.drugId}` : String(item ?? '药品'))
      const need = row.requiredQuantity ?? row.required
      const stock = row.stockQuantity ?? row.available
      const parts = [need != null ? `需 ${need}` : '', stock != null ? `库存 ${stock}` : '', row.reason ?? ''].filter(Boolean).join('，')
      return parts ? `${name}（${parts}）` : `${name} 缺货`
    })
    return rows.length ? rows.join('；') : '—'
  }

  const createForm = reactive({
    diagnosis: '',
    examOrderId: '',
    previousPrescriptionNo: '',
    items: [
      {
        drugId: '5',
        drugUsage: '每次1粒，每日3次',
        drugNumber: 1,
      },
    ],
  })
  const QUICK_DRUGS = DRUG_OPTIONS.map((drug) => ({
    id: drug.value,
    name: drug.label,
    usage: drug.usage,
  }))

  function onDrugChange(item: { drugId: string; drugUsage: string }) {
    const drug = DRUG_OPTIONS.find((option) => option.value === item.drugId)
    if (drug && !item.drugUsage.trim()) item.drugUsage = drug.usage
  }

  function addQuickDrug(drug: { id: string; name: string; usage: string }) {
    createForm.items.push({
      drugId: drug.id,
      drugUsage: drug.usage,
      drugNumber: 1,
    })
  }

  function removeDrug(index: number) {
    createForm.items.splice(index, 1)
  }

  async function loadByRegistration() {
    const regId = props.registrationId.trim()
    if (!regId) {
      ElMessage.warning('请先填写当前挂号单号')
      return
    }
    try {
      await props.station.loadByRegistration(regId)
    } catch {
      ElMessage.error(props.station.errorMessage.value || '处方列表加载失败')
    }
  }

  async function loadDetail(prescriptionId: string) {
    detailId.value = prescriptionId
    try {
      await props.station.loadDetail(prescriptionId)
    } catch {
      ElMessage.error(props.station.errorMessage.value || '处方详情加载失败')
    }
  }

  async function createPrescription() {
    if (!canAccessOutpatientStation.value) {
      return
    }
    const regId = props.registrationId.trim()
    if (!regId) {
      ElMessage.warning('请先填写当前挂号单号')
      return
    }
    if (createForm.items.length === 0) {
      ElMessage.warning('请至少添加一个药品明细')
      return
    }
    try {
      const created = await props.station.createPrescription(regId, {
        diagnosis: createForm.diagnosis.trim() || null,
        examOrderId: createForm.examOrderId.trim() || null,
        previousPrescriptionNo: createForm.previousPrescriptionNo.trim() || null,
        items: createForm.items.map((item) => ({
          drugId: item.drugId.trim(),
          drugUsage: item.drugUsage.trim(),
          drugNumber: Number(item.drugNumber),
        })),
      })
      if (props.registrationId.trim() !== regId) {
        return
      }
      detailId.value = created.prescriptionId
      reopenHint.value = ''
      ElMessage.success('处方已创建')
      await loadByRegistration()
    } catch {
      ElMessage.error(props.station.errorMessage.value || '处方创建失败')
    }
  }

  async function cancelPrescription(row: PrescriptionView) {
    if (!canAccessOutpatientStation.value || !props.station.canOperatePrescription(row.pharmacyStatus)) {
      return
    }
    const contextRegistrationId = props.registrationId
    try {
      await props.station.cancel(row.prescriptionId, {
        version: row.version,
        reason: cancelReason.value.trim() || null,
      })
      if (props.registrationId !== contextRegistrationId) {
        return
      }
      ElMessage.success('处方已取消')
      await loadByRegistration()
    } catch {
      ElMessage.error(props.station.errorMessage.value || '处方取消失败')
    }
  }

  async function archiveEmr(row: PrescriptionView) {
    if (!canAccessOutpatientStation.value) {
      return
    }
    const contextRegistrationId = props.registrationId
    try {
      const archive = await props.station.archiveEmr(row.prescriptionId)
      if (props.registrationId !== contextRegistrationId) {
        return
      }
      ElMessage.success(`病历已归档：${archive.archiveNo}`)
    } catch {
      ElMessage.error(props.station.errorMessage.value || '病历归档失败')
    }
  }

  async function checkInPrescription(row: PrescriptionView) {
    if (!canCheckInOutpatientOrder.value || !props.station.canOperatePrescription(row.pharmacyStatus)) {
      return
    }
    const contextRegistrationId = props.registrationId
    try {
      const view = await props.station.checkIn(row.prescriptionNo)
      if (props.registrationId !== contextRegistrationId) {
        return
      }
      ElMessage.success(`药房签到成功：${statusLabel(view.checkInStatus)}`)
      await loadByRegistration()
    } catch {
      ElMessage.error(props.station.errorMessage.value || '药房签到失败')
    }
  }

  function prepareReopen(row: PrescriptionView) {
    createForm.previousPrescriptionNo = row.prescriptionNo
    createForm.diagnosis = row.diagnosis ?? ''
    createForm.examOrderId = row.examOrderId ?? ''
    reopenHint.value = `已按原方 ${row.prescriptionNo} 预填重开信息`
    ElMessage.info(reopenHint.value)
  }

  const interactionUnchecked = computed(() => props.station.lastInteractionUnchecked.value)
  const interactionWarnings = computed(() => props.station.lastInteractionWarnings.value)
  const archiveResult = computed(() => props.station.lastArchive.value)
  const checkInResult = computed(() => props.station.lastCheckIn.value)

  watch([() => props.registrationId, () => props.patientId], () => {
    props.station.resetContext()
    detailId.value = ''
    cancelReason.value = ''
    reopenHint.value = ''
    createForm.diagnosis = ''
    createForm.examOrderId = ''
    createForm.previousPrescriptionNo = ''
  }, { flush: 'sync' })

  return {
    canAccessOutpatientStation,
    canCheckInOutpatientOrder,
    detailId,
    cancelReason,
    reopenHint,
    statusLabel,
    statusTone,
    shortagesText,
    createForm,
    QUICK_DRUGS,
    DRUG_OPTIONS,
    onDrugChange,
    addQuickDrug,
    removeDrug,
    loadByRegistration,
    loadDetail,
    createPrescription,
    cancelPrescription,
    archiveEmr,
    checkInPrescription,
    prepareReopen,
    interactionUnchecked,
    interactionWarnings,
    archiveResult,
    checkInResult,
  }
}
