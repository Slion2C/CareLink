<script setup lang="ts">
import { allergySeverityLabel, allergyTypeLabel, fmtDateTime, labelOf } from '@/utils/labels'
import { computed, onMounted, reactive, ref, watch } from 'vue'
import type { EmrPatientBox, EmrTimelineItem } from '../../api/emr'
import type { AllergyProfileView } from '../../api/allergy'
import {
  allergyStatusLabel,
  clampEmrBookPage,
  emrCategoryLabel,
  recordStatusLabel,
  type EmrBookPage,
} from './emrPatientTimeline'

const props = withDefaults(defineProps<{
  patient: EmrPatientBox
  pages: EmrBookPage[]
  pageIndex: number
  allergyProfile: AllergyProfileView | null
  allergyLoading: boolean
  allergyError: string
  canOpenRecord: (item: EmrTimelineItem) => boolean
  readonlyHint?: (item: EmrTimelineItem) => string
  /** AI 精准直达：目标病历 recordId（异步加载完成后自动翻到对应页）。 */
  focusRecordId?: string | null
  /** 当前角色具备住院病历审签权限时，对 PENDING_SIGN 病历页签显示待审签预警。 */
  highlightPendingSign?: boolean
  /** ALG-02 登记过敏史权限：医生 + 护士/护士长（后端 create 的 requireClinical）；缺省回退 canReviewAllergy 兼容旧调用。 */
  canCreateAllergy?: boolean
  /** ALG-03 复核过敏史权限：仅医生 DOCTOR/RESIDENT/ATTENDING/CHIEF 且非 ADMIN（后端 review 仅医生）；缺省回退 canReviewAllergy 兼容旧调用。 */
  canConfirmAllergy?: boolean
  /** @deprecated 兼容旧门控参数：未显式传 canCreateAllergy / canConfirmAllergy 时作为兜底。 */
  canReviewAllergy?: boolean
  /** 过敏史核实/登记提交中（禁用重复提交）。 */
  allergySubmitting?: boolean
}>(), {
  // 显式默认 undefined：避免 Vue Boolean prop 缺省被强制转成 false 后吞掉旧 canReviewAllergy 兜底
  canCreateAllergy: undefined,
  canConfirmAllergy: undefined,
  canReviewAllergy: undefined,
})

const emit = defineEmits<{
  (e: 'update:pageIndex', index: number): void
  (e: 'open-record', item: EmrTimelineItem): void
  (e: 'retry-allergy'): void
  (e: 'confirm-none-known'): void
  (e: 'confirm-allergy-item', allergyId: string): void
  (e: 'create-allergy', payload: {
    allergenName: string
    allergyType: string
    severity: string
    reaction: string
  }): void
}>()

const currentIndex = computed(() => clampEmrBookPage(props.pageIndex, props.pages.length))
const totalPages = computed(() => props.pages.length)
const currentPage = computed(() => props.pages[currentIndex.value] ?? null)
const currentItem = computed<EmrTimelineItem | null>(() => (
  currentPage.value?.kind === 'RECORD' ? currentPage.value.item : null
))
const turnDirection = ref<'next' | 'prev'>('next')

interface TocAlert {
  danger: boolean
  label: string
}

/**
 * 目录页签红色预警（优先级：退回待改 > 已超时 > 待审签）：
 * - 质控退回：status === 'RETURNED_QC' 或 reviewStage === 'RETURNED_QC'（后端退回样本常保持 status=DRAFT）；
 * - 超时缺陷：未签/未归档（非 SIGNED/ARCHIVED）且 qcStatus === 'OVERDUE'；
 * - 待审签：PENDING_SIGN 且当前角色具备审签权限；
 * - 第 1 页：过敏史未核实 / 未获取。
 */
function isReturnedQcRecord(record: { status?: string | null; reviewStage?: string | null }): boolean {
  return record.status === 'RETURNED_QC' || record.reviewStage === 'RETURNED_QC'
}

function resolveTocAlert(page: EmrBookPage): TocAlert {
  if (page.kind === 'PROFILE') {
    if (props.allergyProfile?.allergyStatus === 'UNKNOWN') {
      return { danger: true, label: '未核实' }
    }
    if (props.allergyError) {
      return { danger: true, label: '未获取' }
    }
    return { danger: false, label: '' }
  }
  const record = page.item?.record
  if (!record) {
    return { danger: false, label: '' }
  }
  if (isReturnedQcRecord(record)) {
    return { danger: true, label: '退回待改' }
  }
  const finalized = record.status === 'SIGNED' || record.status === 'ARCHIVED'
  if (!finalized && record.qcStatus === 'OVERDUE') {
    return { danger: true, label: '已超时' }
  }
  if (record.status === 'PENDING_SIGN' && props.highlightPendingSign) {
    return { danger: true, label: '待审签' }
  }
  return { danger: false, label: '' }
}

const tocAlerts = computed<TocAlert[]>(() => props.pages.map((page) => resolveTocAlert(page)))

/** 当前病历页若为质控退回且带退回原因，则正文顶部醒目展示原因（仅退回，不用于普通超时）。 */
const currentQcReturnReason = computed(() => {
  const record = currentItem.value?.record
  if (!record || !isReturnedQcRecord(record)) {
    return ''
  }
  return String(record.qcReturnReason ?? '').trim()
})

const pendingAllergyItems = computed(() => (
  (props.allergyProfile?.items ?? []).filter((item) => item.status === 'PENDING')
))

/** 与后端 ALG-02（登记，临床含护理）/ ALG-03（复核，仅医生）权限边界对齐；旧调用仅传 canReviewAllergy 时回退兜底。 */
const allowCreateAllergy = computed(() => Boolean(props.canCreateAllergy ?? props.canReviewAllergy))
const allowConfirmAllergy = computed(() => Boolean(props.canConfirmAllergy ?? props.canReviewAllergy))

/**
 * 「确认无已知过敏」仅在 UNKNOWN 且不存在 PENDING / CONFIRMED 过敏条目时展示：
 * 后端 ALG-03 NONE_KNOWN 要求无待核或已确认条目，否则必返回 409。
 */
const showConfirmNoneKnown = computed(() => (
  allowConfirmAllergy.value
  && props.allergyProfile?.allergyStatus === 'UNKNOWN'
  && pendingAllergyItems.value.length === 0
  && !(props.allergyProfile?.items ?? []).some((item) => item.status === 'CONFIRMED')
))

const allergyFormOpen = ref(false)
const allergyForm = reactive({
  allergenName: '',
  allergyType: 'DRUG',
  severity: 'MODERATE',
  reaction: '',
})
const allergyFormError = ref('')

function toggleAllergyForm() {
  allergyFormOpen.value = !allergyFormOpen.value
  allergyFormError.value = ''
}

function closeAllergyForm() {
  allergyFormOpen.value = false
  allergyFormError.value = ''
}

function resetAllergyForm() {
  allergyForm.allergenName = ''
  allergyForm.allergyType = 'DRUG'
  allergyForm.severity = 'MODERATE'
  allergyForm.reaction = ''
  allergyFormError.value = ''
  allergyFormOpen.value = false
}

function submitAllergyForm() {
  const allergenName = allergyForm.allergenName.trim()
  if (!allergenName) {
    allergyFormError.value = '请填写过敏原名称'
    return
  }
  allergyFormError.value = ''
  emit('create-allergy', {
    allergenName,
    allergyType: allergyForm.allergyType || 'DRUG',
    severity: allergyForm.severity || 'MODERATE',
    reaction: allergyForm.reaction.trim(),
  })
}

watch(() => props.patient.patientId, () => {
  resetAllergyForm()
})

watch(allowCreateAllergy, (allowed) => {
  if (!allowed) {
    closeAllergyForm()
  }
})

let locatedFocusKey = ''

/**
 * AI 直达定位：focusRecordId 非空且当前 pages 中命中对应病历时翻到该页。
 * 同一 focus + 患者只主动定位一次，用户手动翻页或普通刷新后不再强行拉回；
 * 新的 focusRecordId 到达或切换患者后允许重新定位。
 */
function locateFocusedRecord() {
  const focusRecordId = String(props.focusRecordId ?? '').trim()
  if (!focusRecordId) {
    locatedFocusKey = ''
    return
  }
  const contextKey = `${props.patient.patientId}:${focusRecordId}`
  if (locatedFocusKey === contextKey) {
    return
  }
  const targetIndex = props.pages.findIndex(
    (page) => page.kind === 'RECORD' && page.item?.record.recordId === focusRecordId,
  )
  if (targetIndex < 0) {
    return
  }
  locatedFocusKey = contextKey
  if (targetIndex !== currentIndex.value) {
    goTo(targetIndex)
  }
}

watch(
  () => [props.focusRecordId, props.patient.patientId] as const,
  () => {
    locatedFocusKey = ''
  },
  { flush: 'sync' },
)

watch(
  () => [props.focusRecordId, props.patient.patientId, props.pages] as const,
  () => {
    locateFocusedRecord()
  },
  { flush: 'post' },
)

onMounted(() => {
  locateFocusedRecord()
})

defineExpose({ closeAllergyForm, resetAllergyForm })

function goTo(index: number) {
  const target = clampEmrBookPage(index, props.pages.length)
  if (target === currentIndex.value) {
    return
  }
  turnDirection.value = target > currentIndex.value ? 'next' : 'prev'
  emit('update:pageIndex', target)
}

function prevPage() {
  if (currentIndex.value <= 0) {
    return
  }
  goTo(currentIndex.value - 1)
}

function nextPage() {
  if (currentIndex.value >= totalPages.value - 1) {
    return
  }
  goTo(currentIndex.value + 1)
}

function handleKeydown(event: KeyboardEvent) {
  if (event.key === 'ArrowLeft') {
    event.preventDefault()
    prevPage()
  } else if (event.key === 'ArrowRight') {
    event.preventDefault()
    nextPage()
  }
}
</script>

<template>
  <div
    class="emr-book"
    tabindex="0"
    role="region"
    aria-label="患者病历书本"
    @keydown="handleKeydown"
  >
    <header class="emr-book__toolbar">
      <div class="emr-book__bookmark">
        <span class="emr-book__bookmark-dot" aria-hidden="true"></span>
        <strong>{{ patient.patientName || '患者未命名' }} · 病历书</strong>
      </div>
      <nav class="emr-book__toc" aria-label="病历目录">
        <span class="emr-book__toc-label">目录</span>
        <button
          v-for="(page, index) in pages"
          :key="page.key"
          type="button"
          class="emr-book__toc-item"
          :class="{ active: index === currentIndex, 'is-danger': tocAlerts[index]?.danger }"
          :aria-current="index === currentIndex ? 'page' : undefined"
          :aria-pressed="index === currentIndex"
          :data-alert="tocAlerts[index]?.danger ? tocAlerts[index]?.label : undefined"
          @click="goTo(index)"
        >
          <span class="emr-book__toc-title">{{ index + 1 }}. {{ page.dateLabel ? `${page.dateLabel} ` : '' }}{{ page.title }}</span>
          <span v-if="tocAlerts[index]?.danger" class="emr-book__toc-alert">
            <span class="emr-book__toc-alert-dot" aria-hidden="true"></span>
            {{ tocAlerts[index]?.label }}
          </span>
        </button>
      </nav>
      <div class="emr-book__pager" aria-live="polite">
        第 {{ currentIndex + 1 }} / {{ totalPages }} 页
      </div>
    </header>

    <div class="emr-book__body">
      <button
        type="button"
        class="emr-book__turn emr-book__turn--prev"
        :disabled="currentIndex <= 0"
        @click="prevPage"
      >
        上一页
      </button>

      <div class="emr-book__stage">
        <Transition :name="turnDirection === 'next' ? 'flip-next' : 'flip-prev'" mode="out-in">
          <article
            v-if="currentPage"
            :key="currentPage.key"
            class="emr-book__page"
            :class="currentPage.kind === 'PROFILE' ? 'is-profile' : 'is-record'"
          >
            <template v-if="currentPage.kind === 'PROFILE'">
              <div class="emr-book__page-heading">
                <span class="emr-book__page-kind">患者档案 · 第 1 页</span>
                <h3>{{ currentPage.title }}</h3>
              </div>

              <dl class="emr-book__profile">
                <div>
                  <dt>姓名</dt>
                  <dd>{{ patient.patientName || '患者未命名' }}</dd>
                </div>
                <div>
                  <dt>住院号</dt>
                  <dd>{{ patient.inpatientNo }}</dd>
                </div>
                <div>
                  <dt>患者编号</dt>
                  <dd>{{ patient.patientId }}</dd>
                </div>
                <div>
                  <dt>诊断</dt>
                  <dd>{{ patient.admissionDiagnosisName || '未填写诊断' }}</dd>
                </div>
                <div>
                  <dt>病区 / 床位</dt>
                  <dd>{{ patient.wardId ? '已分配病区' : '未分配' }} / {{ patient.bedId ? '已分床' : '未分床' }}</dd>
                </div>
                <div>
                  <dt>入科时间</dt>
                  <dd>{{ fmtDateTime(patient.admissionTime) }}</dd>
                </div>
                <div>
                  <dt>状态</dt>
                  <dd>{{ labelOf(patient.status) }}</dd>
                </div>
              </dl>

              <section class="emr-book__allergy">
                <div class="emr-book__section-heading">
                  <h4>过敏史</h4>
                  <span class="emr-book__allergy-badge">{{ allergyStatusLabel(allergyProfile?.allergyStatus) }}</span>
                </div>
                <div v-if="allergyLoading" class="emr-book__state">过敏史加载中…</div>
                <template v-else>
                  <div v-if="allergyError" class="emr-book__allergy-error">
                    <el-alert type="warning" show-icon :title="allergyError" :closable="false" />
                    <el-button size="small" @click="emit('retry-allergy')">重试</el-button>
                  </div>
                  <template v-if="allergyProfile">
                    <div
                      class="emr-book__allergy-status"
                      :class="`is-${(allergyProfile.allergyStatus || 'unknown').toLowerCase()}`"
                    >
                      {{ allergyStatusLabel(allergyProfile.allergyStatus) }}
                    </div>
                    <ul v-if="allergyProfile.items.length" class="emr-book__allergy-items">
                      <li v-for="allergy in allergyProfile.items" :key="allergy.allergyId">
                        <strong>{{ allergy.allergenName }}</strong>
                        <span>{{ allergyTypeLabel(allergy.allergyType) }} · {{ allergySeverityLabel(allergy.severity) }} · {{ labelOf(allergy.status) }}</span>
                        <span>反应：{{ allergy.reaction || '未记录' }}</span>
                      </li>
                    </ul>
                    <p
                      v-else-if="allergyProfile.allergyStatus === 'NONE_KNOWN'"
                      class="emr-book__state"
                    >
                      未记录已知过敏
                    </p>
                    <p
                      v-else-if="allergyProfile.allergyStatus === 'UNKNOWN'"
                      class="emr-book__state emr-book__state--warning"
                    >
                      过敏史未核实，禁止默认视为无过敏
                    </p>
                    <p v-else class="emr-book__state">暂未记录过敏条目</p>
                  </template>
                  <p v-else class="emr-book__state">过敏史未获取</p>
                </template>

                <div
                  v-if="(allowCreateAllergy || allowConfirmAllergy) && allergyProfile"
                  class="emr-book__allergy-actions"
                >
                  <div class="emr-book__allergy-action-row">
                    <el-button
                      v-if="showConfirmNoneKnown"
                      type="primary"
                      size="small"
                      :loading="allergySubmitting"
                      :disabled="allergySubmitting"
                      @click="emit('confirm-none-known')"
                    >
                      确认无已知过敏
                    </el-button>
                    <el-button
                      v-if="allowCreateAllergy"
                      size="small"
                      :disabled="allergySubmitting"
                      @click="toggleAllergyForm"
                    >
                      {{ allergyFormOpen ? '收起登记过敏史' : '登记过敏史' }}
                    </el-button>
                  </div>

                  <template v-if="allowConfirmAllergy">
                    <div
                      v-for="pending in pendingAllergyItems"
                      :key="`pending-${pending.allergyId}`"
                      class="emr-book__allergy-pending"
                    >
                      <span class="emr-book__allergy-pending-text">
                        <span>
                          待确认过敏条目：<strong>{{ pending.allergenName }}</strong>
                        </span>
                        <span>{{ allergyTypeLabel(pending.allergyType) }} · {{ allergySeverityLabel(pending.severity) }}</span>
                      </span>
                      <el-button
                        size="small"
                        type="danger"
                        plain
                        :disabled="allergySubmitting"
                        @click="emit('confirm-allergy-item', pending.allergyId)"
                      >
                        确认该过敏条目
                      </el-button>
                    </div>
                  </template>

                  <form
                    v-if="allowCreateAllergy && allergyFormOpen"
                    class="emr-book__allergy-form"
                    @submit.prevent="submitAllergyForm"
                  >
                    <p class="emr-book__allergy-form-title">登记过敏史（住院）</p>
                    <div class="emr-book__allergy-form-grid">
                      <label class="emr-book__allergy-field">
                        <span>过敏原名称（必填）</span>
                        <el-input
                          v-model="allergyForm.allergenName"
                          size="small"
                          maxlength="128"
                          placeholder="如：青霉素"
                        />
                      </label>
                      <label class="emr-book__allergy-field">
                        <span>类型</span>
                        <el-select v-model="allergyForm.allergyType" size="small">
                          <el-option label="药物" value="DRUG" />
                          <el-option label="食物" value="FOOD" />
                          <el-option label="其他" value="OTHER" />
                        </el-select>
                      </label>
                      <label class="emr-book__allergy-field">
                        <span>严重程度</span>
                        <el-select v-model="allergyForm.severity" size="small">
                          <el-option label="轻度" value="MILD" />
                          <el-option label="中度" value="MODERATE" />
                          <el-option label="重度" value="SEVERE" />
                        </el-select>
                      </label>
                      <label class="emr-book__allergy-field">
                        <span>不良反应（可选）</span>
                        <el-input
                          v-model="allergyForm.reaction"
                          size="small"
                          maxlength="500"
                          placeholder="如：皮疹、呼吸困难"
                        />
                      </label>
                    </div>
                    <p v-if="allergyFormError" class="emr-book__allergy-form-error" role="alert">
                      {{ allergyFormError }}
                    </p>
                    <div class="emr-book__allergy-action-row">
                      <el-button
                        size="small"
                        type="primary"
                        :disabled="allergySubmitting"
                        @click="submitAllergyForm"
                      >
                        提交过敏史
                      </el-button>
                      <el-button
                        size="small"
                        :disabled="allergySubmitting"
                        @click="closeAllergyForm"
                      >
                        取消
                      </el-button>
                    </div>
                  </form>
                </div>
              </section>
            </template>

            <template v-else-if="currentPage.kind === 'RECORD' && currentItem">
              <el-alert
                v-if="currentQcReturnReason"
                class="emr-book__qc-return-alert"
                type="error"
                show-icon
                :closable="false"
                :title="`质控退回原因：${currentQcReturnReason}`"
              />

              <div class="emr-book__record-meta">
                <span class="emr-book__record-date">{{ currentItem.record.recordDate || '日期未填写' }}</span>
                <el-tag
                  size="small"
                  :type="currentItem.record.emrCategory === 'INPATIENT' ? 'primary' : 'info'"
                >
                  {{ emrCategoryLabel(currentItem.record.emrCategory) }}
                </el-tag>
                <el-tag
                  size="small"
                  :type="currentItem.record.status === 'SIGNED' ? 'success' : 'warning'"
                >
                  {{ recordStatusLabel(currentItem.record.status) }}
                </el-tag>
                <el-tag v-if="currentIndex === 1" size="small" type="success" effect="dark">最近</el-tag>
              </div>

              <div class="emr-book__page-heading">
                <span class="emr-book__page-kind">病历记录 · 第 {{ currentIndex + 1 }} 页</span>
                <h3>{{ currentPage.title }}</h3>
              </div>

              <p class="emr-book__record-doc-meta">
                文书类型 {{ labelOf(currentItem.record.recordType) }} ·
                版本 v{{ currentItem.latestVersionNo }}
              </p>

              <div class="emr-book__record-actions">
                <el-button
                  size="small"
                  :disabled="!canOpenRecord(currentItem)"
                  @click="emit('open-record', currentItem)"
                >
                  打开病历/编辑
                </el-button>
                <span v-if="readonlyHint?.(currentItem)" class="emr-book__readonly-hint">
                  {{ readonlyHint(currentItem) }}
                </span>
              </div>

              <div v-if="currentItem.sections.length" class="emr-book__sections">
                <section
                  v-for="section in currentItem.sections"
                  :key="section.code"
                  class="emr-book__section"
                >
                  <h5>{{ section.title }}</h5>
                  <p class="emr-book__section-content">{{ section.content }}</p>
                </section>
              </div>
              <p v-else class="emr-book__state">暂无章节内容</p>
            </template>
          </article>
        </Transition>
      </div>

      <button
        type="button"
        class="emr-book__turn emr-book__turn--next"
        :disabled="currentIndex >= totalPages - 1"
        @click="nextPage"
      >
        下一页
      </button>
    </div>
  </div>
</template>

<style scoped>
.emr-book {
  position: relative;
  display: grid;
  gap: 14px;
  padding: 18px;
  border: 1px solid var(--border);
  border-radius: 16px;
  background:
    linear-gradient(135deg, color-mix(in oklch, var(--accent) 8%, var(--surface)), var(--surface) 42%, color-mix(in oklch, var(--warning) 7%, var(--surface)));
  box-shadow: 0 18px 40px rgba(31, 41, 55, 0.12), 0 2px 0 rgba(255, 255, 255, 0.6) inset;
  perspective: 1600px;
  outline: none;
}

.emr-book:focus-visible {
  box-shadow: 0 0 0 2px var(--accent), 0 18px 40px rgba(31, 41, 55, 0.12);
}

.emr-book__toolbar {
  display: grid;
  grid-template-columns: minmax(160px, auto) minmax(0, 1fr) auto;
  align-items: center;
  gap: 12px;
  padding-bottom: 12px;
  border-bottom: 1px solid var(--border);
}

.emr-book__bookmark {
  display: flex;
  align-items: center;
  gap: 8px;
  color: var(--fg);
  font-size: 13px;
}

.emr-book__bookmark-dot {
  width: 9px;
  height: 9px;
  border-radius: 50%;
  background: var(--accent);
  box-shadow: 0 0 0 3px color-mix(in oklch, var(--accent) 18%, transparent);
}

.emr-book__toc {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
  overflow-x: auto;
  padding-bottom: 2px;
  scrollbar-width: thin;
}

.emr-book__toc-label {
  flex: 0 0 auto;
  color: var(--muted);
  font-size: 11px;
  font-weight: 700;
}

.emr-book__toc-item {
  flex: 0 0 auto;
  display: inline-flex;
  align-items: center;
  gap: 5px;
  max-width: 260px;
  padding: 5px 9px;
  border: 1px solid var(--border);
  border-radius: 999px;
  background: var(--surface);
  color: var(--muted);
  font-size: 11px;
  cursor: pointer;
  transition: border-color 0.15s ease, background-color 0.15s ease, color 0.15s ease;
}

.emr-book__toc-title {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.emr-book__toc-item:hover {
  border-color: var(--accent);
  color: var(--fg);
}

.emr-book__toc-item.active {
  border-color: var(--accent);
  background: var(--accent);
  color: #fff;
}

/* 危急/问题页签标红预警：红色边框 + 浅红底 + 预警圆点/徽章（随问题处理自动消除） */
.emr-book__toc-item.is-danger {
  border-color: var(--danger);
  background: var(--danger-soft);
  color: var(--danger);
  font-weight: 700;
}

.emr-book__toc-item.is-danger:hover {
  border-color: var(--danger);
  color: var(--danger);
}

.emr-book__toc-item.is-danger.active {
  border-color: var(--danger);
  background: var(--danger);
  color: var(--surface);
}

.emr-book__toc-alert {
  flex: 0 0 auto;
  display: inline-flex;
  align-items: center;
  gap: 3px;
  padding: 1px 6px;
  border-radius: 999px;
  background: var(--surface);
  color: var(--danger);
  font-size: 10px;
  font-weight: 700;
  line-height: 1.5;
}

.emr-book__toc-item.is-danger.active .emr-book__toc-alert {
  background: color-mix(in oklch, var(--surface) 24%, transparent);
  color: var(--surface);
}

.emr-book__toc-alert-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--danger);
  animation: emr-book-alert-pulse 1.6s ease-in-out infinite;
}

.emr-book__toc-item.is-danger.active .emr-book__toc-alert-dot {
  background: var(--surface);
}

@keyframes emr-book-alert-pulse {
  0%,
  100% {
    opacity: 1;
    transform: scale(1);
  }

  50% {
    opacity: 0.4;
    transform: scale(0.75);
  }
}

.emr-book__pager {
  color: var(--fg);
  font-size: 12px;
  font-weight: 600;
  white-space: nowrap;
}

.emr-book__body {
  display: grid;
  grid-template-columns: auto minmax(0, 1fr) auto;
  align-items: center;
  gap: 12px;
}

.emr-book__turn {
  padding: 10px 12px;
  border: 1px solid var(--border);
  border-radius: 10px;
  background: var(--surface);
  color: var(--fg);
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
  box-shadow: 0 2px 8px rgba(31, 41, 55, 0.06);
  transition: border-color 0.15s ease, transform 0.15s ease;
}

.emr-book__turn:hover:not(:disabled) {
  border-color: var(--accent);
  transform: translateY(-1px);
}

.emr-book__turn:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.emr-book__stage {
  position: relative;
  min-width: 0;
  padding: 0 10px 8px 14px;
  transform-style: preserve-3d;
  perspective: 1600px;
}

.emr-book__stage::before {
  content: '';
  position: absolute;
  top: 8px;
  bottom: 6px;
  left: 4px;
  width: 8px;
  border-radius: 6px;
  background: linear-gradient(90deg, rgba(31, 41, 55, 0.16), rgba(31, 41, 55, 0.03));
}

.emr-book__stage::after {
  content: '';
  position: absolute;
  right: 4px;
  bottom: 0;
  left: 18px;
  height: 6px;
  border-radius: 0 0 8px 8px;
  background: repeating-linear-gradient(
    to bottom,
    color-mix(in oklch, var(--border) 75%, transparent) 0,
    color-mix(in oklch, var(--border) 75%, transparent) 1px,
    transparent 1px,
    transparent 3px
  );
}

.emr-book__page {
  position: relative;
  min-height: 360px;
  padding: 22px 24px 26px;
  border: 1px solid color-mix(in oklch, var(--border) 82%, #b79b6c);
  border-radius: 4px 14px 14px 4px;
  background:
    linear-gradient(90deg, rgba(153, 121, 78, 0.10), transparent 18px),
    linear-gradient(180deg, #fffdf8, #fbf6ea);
  color: #2f2a22;
  box-shadow: 0 12px 24px rgba(31, 41, 55, 0.12), 0 1px 0 rgba(255, 255, 255, 0.85) inset;
  transform-style: preserve-3d;
  backface-visibility: hidden;
}

.emr-book__page.is-record {
  background:
    linear-gradient(90deg, rgba(108, 130, 144, 0.10), transparent 18px),
    linear-gradient(180deg, #fffefa, #f7f9f7);
}

.emr-book__page-heading h3 {
  margin: 4px 0 0;
  color: #2f2a22;
  font-size: 18px;
  line-height: 1.35;
}

.emr-book__page-kind {
  color: #8a6a3f;
  font: 700 10px/1.2 var(--font-mono);
  letter-spacing: 0.08em;
}

.emr-book__profile {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px 18px;
  margin: 18px 0;
}

.emr-book__profile div {
  display: grid;
  gap: 2px;
  padding-bottom: 8px;
  border-bottom: 1px dashed rgba(138, 106, 63, 0.28);
}

.emr-book__profile dt {
  color: #8a7b66;
  font-size: 10px;
  font-weight: 700;
}

.emr-book__profile dd {
  margin: 0;
  color: #2f2a22;
  font-size: 13px;
  line-height: 1.55;
  word-break: break-word;
}

.emr-book__allergy {
  display: grid;
  gap: 10px;
  padding: 14px;
  border: 1px solid rgba(138, 106, 63, 0.25);
  border-radius: 10px;
  background: rgba(255, 255, 255, 0.58);
}

.emr-book__section-heading {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.emr-book__section-heading h4 {
  margin: 0;
  font-size: 13px;
}

.emr-book__allergy-badge {
  padding: 3px 8px;
  border-radius: 999px;
  background: rgba(138, 106, 63, 0.12);
  color: #6f5738;
  font-size: 10px;
  font-weight: 600;
}

.emr-book__allergy-error {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}

.emr-book__allergy-status {
  display: inline-flex;
  align-items: center;
  width: fit-content;
  padding: 4px 10px;
  border-radius: 999px;
  background: rgba(47, 42, 34, 0.08);
  color: #2f2a22;
  font-size: 12px;
  font-weight: 600;
}

.emr-book__allergy-status.is-has_allergy {
  background: rgba(180, 35, 24, 0.12);
  color: #9f1f16;
}

.emr-book__allergy-status.is-unknown {
  background: rgba(180, 120, 20, 0.14);
  color: #8a5a00;
}

.emr-book__allergy-items {
  display: grid;
  gap: 8px;
  margin: 0;
  padding: 0;
  list-style: none;
}

.emr-book__allergy-items li {
  display: grid;
  gap: 2px;
  padding: 8px 10px;
  border: 1px solid rgba(138, 106, 63, 0.22);
  border-radius: 8px;
  background: rgba(255, 255, 255, 0.62);
  font-size: 12px;
}

.emr-book__allergy-items li span {
  color: #7a6b57;
  font-size: 11px;
}

.emr-book__state {
  margin: 0;
  color: #7a6b57;
  font-size: 12px;
}

.emr-book__state--warning {
  color: #8a5a00;
  font-weight: 600;
}

.emr-book__allergy-actions {
  display: grid;
  gap: 8px;
  padding-top: 8px;
  border-top: 1px dashed color-mix(in oklch, var(--warning) 25%, var(--border));
}

.emr-book__allergy-action-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.emr-book__allergy-pending {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
  padding: 8px 10px;
  border: 1px solid color-mix(in oklch, var(--warning) 35%, var(--border));
  border-radius: 8px;
  background: var(--warning-soft);
  color: var(--fg);
  font-size: 12px;
}

.emr-book__allergy-pending-text {
  display: grid;
  gap: 2px;
}

.emr-book__allergy-pending-text span:last-child {
  color: var(--muted);
  font-size: 11px;
}

.emr-book__allergy-form {
  display: grid;
  gap: 8px;
  padding: 10px;
  border: 1px solid color-mix(in oklch, var(--warning) 25%, var(--border));
  border-radius: 8px;
  background: var(--surface);
}

.emr-book__allergy-form-title {
  margin: 0;
  color: var(--fg);
  font-size: 12px;
  font-weight: 700;
}

.emr-book__allergy-form-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px 12px;
}

.emr-book__allergy-field {
  display: grid;
  gap: 4px;
  color: var(--muted);
  font-size: 11px;
  font-weight: 600;
}

.emr-book__allergy-form-error {
  margin: 0;
  color: var(--danger);
  font-size: 11px;
  font-weight: 600;
}

.emr-book__qc-return-alert {
  margin-bottom: 12px;
}

.emr-book__record-meta {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  margin-bottom: 34px;
}

.emr-book__record-date {
  color: #6f5738;
  font: 700 11px/1.2 var(--font-mono);
}

.emr-book__record-doc-meta {
  margin: 10px 0 0;
  color: #7a6b57;
  font-size: 11px;
  line-height: 1.6;
}

.emr-book__record-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin: 12px 0 16px;
}

.emr-book__readonly-hint {
  color: #8a5a00;
  font-size: 11px;
}

.emr-book__sections {
  display: grid;
  gap: 12px;
}

.emr-book__section {
  display: grid;
  gap: 4px;
}

.emr-book__section h5 {
  margin: 0;
  padding-left: 8px;
  border-left: 3px solid #a8895a;
  color: #6f5738;
  font-size: 12px;
  font-weight: 700;
}

.emr-book__section-content {
  margin: 0;
  color: #2f2a22;
  font-size: 13px;
  line-height: 1.75;
  white-space: pre-wrap;
  word-break: break-word;
}

.flip-next-enter-active,
.flip-next-leave-active,
.flip-prev-enter-active,
.flip-prev-leave-active {
  transition: transform 0.38s ease, opacity 0.38s ease;
}

.flip-next-enter-from {
  opacity: 0;
  transform: rotateY(-24deg) translateX(18px);
}

.flip-next-leave-to {
  opacity: 0;
  transform: rotateY(24deg) translateX(-18px);
}

.flip-prev-enter-from {
  opacity: 0;
  transform: rotateY(24deg) translateX(-18px);
}

.flip-prev-leave-to {
  opacity: 0;
  transform: rotateY(-24deg) translateX(18px);
}

@media (max-width: 820px) {
  .emr-book {
    padding: 12px;
  }

  .emr-book__toolbar {
    grid-template-columns: 1fr;
    gap: 8px;
  }

  .emr-book__pager {
    justify-self: start;
  }

  .emr-book__body {
    grid-template-columns: 1fr;
    gap: 10px;
  }

  .emr-book__turn {
    width: 100%;
  }

  .emr-book__stage {
    order: -1;
    padding: 0 4px 8px 10px;
  }

  .emr-book__page {
    min-height: 280px;
    padding: 16px;
  }

  .emr-book__profile {
    grid-template-columns: 1fr;
  }

  .emr-book__allergy-form-grid {
    grid-template-columns: 1fr;
  }
}

@media (prefers-reduced-motion: reduce) {
  .emr-book__toc-item,
  .emr-book__turn {
    transition: none;
  }

  .emr-book__toc-alert-dot {
    animation: none;
  }

  .emr-book__toc-item:hover,
  .emr-book__turn:hover:not(:disabled) {
    transform: none;
  }

  .flip-next-enter-active,
  .flip-next-leave-active,
  .flip-prev-enter-active,
  .flip-prev-leave-active {
    transition: none;
  }
}
</style>
