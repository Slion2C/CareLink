import { computed, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { useRolePermissions } from '@/composables/useRolePermissions'
import type { AllergyItemView } from '@/api/allergy'
import type { AllergyStation } from '@/composables/useAllergy'

export interface OutpatientAllergyPanelProps {
  station: AllergyStation
  registrationId: string
  patientId: string
  managedContext?: boolean
}

export interface OutpatientAllergyPanelEmits {
  (e: 'update:patientId', value: string): void
}

export function useOutpatientAllergyPanel(
  props: OutpatientAllergyPanelProps,
  emit: OutpatientAllergyPanelEmits,
) {
  const { canReviewAllergy, canViewAllergy } = useRolePermissions()
  const currentPatientId = computed({
    get: () => props.patientId,
    set: (value: string) => emit('update:patientId', value),
  })
  const createForm = reactive({
    allergyType: 'DRUG',
    allergenName: '',
    reaction: '',
    severity: 'MODERATE',
  })
  const reviewForm = reactive({
    version: 0,
    decision: 'CONFIRMED',
    allergyId: '',
    reason: '',
  })
  const updateOpen = ref(false)
  const updateTarget = ref<AllergyItemView | null>(null)
  const updateForm = reactive({
    version: 0,
    allergyType: '',
    allergenName: '',
    reaction: '',
    severity: '',
  })
  const historyPage = ref(1)
  const historySize = ref(10)
  const historyTotal = ref(0)
  const reviewLoading = ref(false)
  const reviewLoadingId = ref('')

  watch([() => props.patientId, () => props.registrationId], () => {
    if (!props.managedContext) {
      props.station.resetContext()
    }
    reviewForm.version = 0
    reviewForm.allergyId = ''
    reviewForm.reason = ''
    updateOpen.value = false
    updateTarget.value = null
    historyPage.value = 1
    historyTotal.value = 0
    createForm.allergenName = ''
    createForm.reaction = ''
  }, { flush: 'sync' })

  const excludedItems = computed(() =>
    (props.station.profile.value?.items ?? []).filter((item) => item.status === 'EXCLUDED'))
  const reviewableItems = computed(() => {
    const decision = reviewForm.decision
    if (decision === 'PENDING') return props.station.confirmedItems.value
    if (decision === 'CONFIRMED' || decision === 'EXCLUDED') return props.station.pendingItems.value
    return []
  })
  const profileVersion = computed(() => props.station.profile.value?.version ?? 0)
  const statusLabel = computed(() => {
    const status = props.station.profile.value?.allergyStatus
    if (!status) {
      return '未加载'
    }
    if (status === 'UNKNOWN') {
      return '未知（未核实）'
    }
    if (status === 'NONE_KNOWN') {
      return '无已知过敏'
    }
    if (status === 'HAS_ALLERGY') {
      return '有已知过敏'
    }
    return '未知状态'
  })
  watch(reviewableItems, (items) => {
    if (reviewForm.allergyId && !items.some((item) => item.allergyId === reviewForm.allergyId)) {
      reviewForm.allergyId = ''
    }
  })

  async function loadAll() {
    const pid = currentPatientId.value.trim()
    if (!pid) {
      ElMessage.warning('请先从候诊队列选择患者')
      return
    }
    const contextRegistrationId = props.registrationId
    try {
      const loaded = await props.station.loadProfile(pid, {
        purpose: 'OUTPATIENT',
        registrationId: contextRegistrationId,
      })
      if (
        !loaded
        || currentPatientId.value.trim() !== pid
        || props.registrationId !== contextRegistrationId
        || props.station.profile.value?.patientId !== pid
      ) {
        return
      }
      reviewForm.version = loaded.version
      const page = await props.station.loadHistory(pid, {
        purpose: 'OUTPATIENT',
        registrationId: contextRegistrationId,
        page: historyPage.value,
        size: historySize.value,
      })
      if (
        page
        && currentPatientId.value.trim() === pid
        && props.registrationId === contextRegistrationId
      ) {
        historyTotal.value = page.total ?? props.station.history.value.length
      }
    } catch {
      // errorMessage 保留在 composable
    }
  }

  async function submitCreate() {
    if (!canReviewAllergy.value) {
      return
    }
    const pid = currentPatientId.value.trim()
    if (!pid) {
      ElMessage.warning('请先从候诊队列选择患者')
      return
    }
    if (!createForm.allergenName.trim()) {
      ElMessage.warning('请填写过敏原名称')
      return
    }
    try {
      await props.station.createAllergy(pid, {
        allergyType: createForm.allergyType,
        allergenName: createForm.allergenName.trim(),
        reaction: createForm.reaction.trim() || null,
        severity: createForm.severity,
        purpose: 'OUTPATIENT',
        registrationId: props.registrationId,
      })
      ElMessage.success('过敏记录已提交')
      createForm.allergenName = ''
      createForm.reaction = ''
      await loadAll()
    } catch {
      ElMessage.error(props.station.errorMessage.value || '过敏记录提交失败')
    }
  }

  async function submitReview() {
    if (!canReviewAllergy.value) {
      return
    }
    const pid = currentPatientId.value.trim()
    if (!pid) {
      return
    }
    if (reviewForm.decision !== 'NONE_KNOWN' && !reviewForm.allergyId.trim()) {
      ElMessage.warning('请选择待复核的过敏明细')
      return
    }
    reviewLoading.value = true
    try {
      await props.station.reviewAllergy(pid, {
        version: profileVersion.value,
        decision: reviewForm.decision,
        allergyId: reviewForm.decision === 'NONE_KNOWN' ? null : reviewForm.allergyId.trim(),
        reason: reviewForm.reason.trim() || null,
        purpose: 'OUTPATIENT',
        registrationId: props.registrationId,
      })
      ElMessage.success(
        reviewForm.decision === 'CONFIRMED'
          ? '过敏已确认'
          : reviewForm.decision === 'EXCLUDED'
            ? '过敏已排除'
            : reviewForm.decision === 'NONE_KNOWN'
              ? '已确认无已知过敏'
              : '复核已提交',
      )
      reviewForm.reason = ''
      reviewForm.allergyId = ''
      await loadAll()
    } catch {
      ElMessage.error(props.station.errorMessage.value || '复核失败')
    } finally {
      reviewLoading.value = false
    }
  }

  /**
   * 行内确认/排除/撤回：自动带入该行过敏明细 ID 并直接调用复核接口生效，
   * 成功 toast + 刷新档案（submitReview 内 loadAll），失败 toast 报错，
   * 不再只是把 ID 填进下方复核表单等二次提交。
   */
  async function inlineReview(item: AllergyItemView, decision: string) {
    if (!canReviewAllergy.value || reviewLoading.value) {
      return
    }
    reviewForm.allergyId = item.allergyId
    reviewForm.decision = decision
    reviewLoadingId.value = item.allergyId
    try {
      await submitReview()
    } finally {
      reviewLoadingId.value = ''
    }
  }

  function openUpdate(item: AllergyItemView) {
    updateTarget.value = item
    updateForm.version = profileVersion.value
    updateForm.allergyType = item.allergyType
    updateForm.allergenName = item.allergenName
    updateForm.reaction = item.reaction ?? ''
    updateForm.severity = item.severity
    updateOpen.value = true
  }

  async function submitUpdate() {
    if (!canReviewAllergy.value || !updateTarget.value) {
      return
    }
    const pid = currentPatientId.value.trim()
    try {
      await props.station.updateAllergy(pid, updateTarget.value.allergyId, {
        version: profileVersion.value,
        allergyType: updateForm.allergyType,
        allergenName: updateForm.allergenName.trim(),
        reaction: updateForm.reaction.trim() || null,
        severity: updateForm.severity,
        purpose: 'OUTPATIENT',
        registrationId: props.registrationId,
      })
      ElMessage.success('过敏记录已更正')
      updateOpen.value = false
      await loadAll()
    } catch {
      ElMessage.error(props.station.errorMessage.value || '更正失败')
    }
  }

  async function loadHistoryPage(page: number) {
    historyPage.value = page
    const pid = currentPatientId.value.trim()
    if (!pid) {
      return
    }
    const contextRegistrationId = props.registrationId
    try {
      const result = await props.station.loadHistory(pid, {
        purpose: 'OUTPATIENT',
        registrationId: contextRegistrationId,
        page: historyPage.value,
        size: historySize.value,
      })
      if (
        result
        && currentPatientId.value.trim() === pid
        && props.registrationId === contextRegistrationId
      ) {
        historyTotal.value = result.total ?? props.station.history.value.length
      }
    } catch {
      // 错误提示保留
    }
  }

  return {
    canReviewAllergy,
    canViewAllergy,
    currentPatientId,
    createForm,
    reviewForm,
    updateOpen,
    updateForm,
    historyPage,
    historySize,
    historyTotal,
    reviewLoading,
    reviewLoadingId,
    excludedItems,
    reviewableItems,
    profileVersion,
    statusLabel,
    loadAll,
    submitCreate,
    submitReview,
    inlineReview,
    openUpdate,
    submitUpdate,
    loadHistoryPage,
  }
}
