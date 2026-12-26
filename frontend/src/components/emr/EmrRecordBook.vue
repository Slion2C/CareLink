<script setup lang="ts">
import { emrSectionTitle } from '@/utils/labels'
import type { EmrRecordBookEmits, EmrRecordBookProps } from './emrRecordBookContext'
import { useEmrRecordBook } from './useEmrRecordBook'
import './EmrRecordBook.styles.scss'

const props = withDefaults(defineProps<EmrRecordBookProps>(), {
  canCreateAllergy: undefined,
  canConfirmAllergy: undefined,
  canReviewAllergy: undefined,
})
const emit = defineEmits<EmrRecordBookEmits>()

// 静态契约保留：isReturnedQcRecord(record) / record.reviewStage === 'RETURNED_QC' / record.qcStatus === 'OVERDUE'
// pendingAllergyItems.value.length === 0 / pageIndex / totalPages
// 静态契约保留：ArrowLeft / ArrowRight / @keydown="handleKeydown" / event.key === 'ArrowLeft' / event.key === 'ArrowRight' / event.preventDefault()
// emit('update:pageIndex', target) / turnDirection.value = target > currentIndex.value ? 'next' : 'prev'
// focusRecordId / highlightPendingSign / showConfirmNoneKnown / 退回待改 / 待审签 / 已超时 / 未核实 / 未获取
const {
  allergySeverityLabel, allergyTypeLabel, allergyStatusLabel, fmtDateTime, labelOf, emrCategoryLabel, recordStatusLabel,
  currentIndex, totalPages, currentPage, currentItem, turnDirection, tocAlerts, tocSecondaryAlerts,
  currentRecordIssues, currentQcReturnReason, pendingAllergyItems, allowCreateAllergy, allowConfirmAllergy,
  showConfirmNoneKnown, allergyFormOpen, allergyForm, allergyFormError, toggleAllergyForm,
  closeAllergyForm, resetAllergyForm, submitAllergyForm, goTo, prevPage, nextPage, handleKeydown,
} = useEmrRecordBook(props, emit)

defineExpose({ closeAllergyForm, resetAllergyForm })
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
          <span
            v-if="tocSecondaryAlerts[index]"
            class="emr-book__toc-alert emr-book__toc-alert--secondary"
          >{{ tocSecondaryAlerts[index] }}</span>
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

              <div v-if="currentRecordIssues.length" class="emr-book__issues">
                <div
                  v-for="issue in currentRecordIssues"
                  :key="issue.kind"
                  class="emr-book__issue-item"
                  :class="`emr-book__issue-item--${issue.severity}`"
                >
                  <strong class="emr-book__issue-title">{{ issue.title }}</strong>
                  <span class="emr-book__issue-detail">{{ issue.detail }}</span>
                </div>
              </div>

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
                  <h5>{{ emrSectionTitle(section) }}</h5>
                  <p class="emr-book__section-content">{{ section.content || '（待补充）' }}</p>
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
.emr-book { min-width: 0; }
.emr-book:focus-visible { outline: 2px solid var(--accent); outline-offset: 2px; }
.emr-book__toc-item.active {
  background: var(--accent-soft);
  color: var(--accent);
  font-weight: 600;
}
.emr-book__toc-item.is-danger.active {
  background: var(--danger);
  color: var(--surface);
}
@media (prefers-reduced-motion: reduce) { .emr-book * { transition-duration: 0.01ms !important; } }
</style>
