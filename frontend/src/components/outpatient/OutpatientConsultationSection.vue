<script setup lang="ts">
import { computed, onUnmounted, watch } from 'vue'
import { labelOf } from '@/utils/labels'
import { useRouter } from 'vue-router'
import PhysicalExamEditor from '@/components/consultation/PhysicalExamEditor.vue'
import EmrFullRecordDrawer from '@/components/emr/EmrFullRecordDrawer.vue'
import {
  isConsultationReadonly,
  validateConsultationForAi,
  type ConsultationStation,
} from '@/composables/useConsultations'
import { useEmrFullViewer } from '@/composables/useEmrFullViewer'
import { safeMessage } from '@/composables/clinicalAsync'
import { toUserErrorMessage } from '@/utils/userErrorMessage'
import './OutpatientConsultationSection.styles.scss'

// 静态契约说明：病历日期口径统一使用 todayInShanghai()（生成入口已按临床顺序后移至第 5 步 OutpatientEmrGeneratePanel.vue）。

const props = defineProps<{
  station: ConsultationStation
  registrationId: string
  patientId: string
}>()

const emit = defineEmits<{
  (e: 'next-step', step: 'exam' | 'emr'): void
}>()

const router = useRouter()
const fullViewer = useEmrFullViewer()

const readonly = computed(() => isConsultationReadonly(props.station.current.value?.status))
const missing = computed(() => validateConsultationForAi(props.station.form))
const linkedRecordId = computed(() =>
  props.station.generation.value?.recordId || props.station.current.value?.emrRecordId || null)

function pastHistoryModeLabel(mode: string | null | undefined): string {
  return mode === 'AI_FUNCTION_CALLING' ? 'AI Function Calling 总结' : '规则提取（本地降级）'
}

function detailTierLabel(tier: string | null | undefined): string {
  if (tier === 'DETAILED') return '最近·详'
  if (tier === 'SUMMARY') return '近期·中'
  if (tier === 'BRIEF') return '早期·简'
  return ''
}

const statusText = computed(() => {
  if (readonly.value) return '问诊已签名锁定'
  if (props.station.saving.value) return '正在保存…'
  if (props.station.generation.value) {
    const task = props.station.generation.value
    return `AI 生成中：${labelOf(task.status)} ${task.progressPercent ?? ''}%`
  }
  if (props.station.current.value) {
    return `已加载问诊 · ${labelOf(props.station.current.value.status)}`
  }
  return '尚未加载问诊'
})

// 锁定门诊轨道并同步当前挂号；切换患者/挂号时立即清理旧问诊草稿与生成状态。
if (props.station.category.value !== 'OUTPATIENT') {
  props.station.category.value = 'OUTPATIENT'
}
props.station.registrationId.value = props.registrationId.trim()

watch([() => props.registrationId, () => props.patientId], ([registrationId]) => {
  const next = registrationId.trim()
  if (props.station.registrationId.value !== next) {
    props.station.registrationId.value = next
  }
  fullViewer.reset()
  props.station.resetDraft()
}, { flush: 'sync' })

async function loadConsultation() {
  const id = props.registrationId.trim()
  if (!id) {
    safeMessage('warning', '请先从候诊队列选择患者或填写挂号单号')
    return
  }
  props.station.registrationId.value = id
  try {
    await props.station.load()
  } catch (error) {
    safeMessage('error', toUserErrorMessage(error, '问诊加载失败'))
  }
}

async function saveDraft() {
  await props.station.saveDraft()
}

async function retryExtractPastHistory() {
  if (readonly.value || !props.registrationId.trim()) {
    return
  }
  await props.station.extractPastHistory({ patientId: props.patientId.trim() || undefined })
}

function openFullRecord(recordId: string | null | undefined) {
  if (!recordId) {
    return
  }
  void fullViewer.openRecord(recordId)
}

function editFullRecord() {
  const record = fullViewer.record.value
  if (!record) {
    return
  }
  fullViewer.close()
  void router.push({
    path: '/emr',
    query: {
      category: record.emrCategory || 'OUTPATIENT',
      encounterId: record.encounterId ?? '',
      registrationId: record.registrationId ?? props.registrationId,
      patientId: props.patientId,
      recordId: record.recordId,
    },
  })
}

onUnmounted(() => {
  fullViewer.dispose()
})

function applyPastHistoryDraft(mode: 'append' | 'replace') {
  props.station.applyPastHistoryDraft(mode)
}

function undoPastHistoryApply() {
  props.station.undoPastHistoryApply()
}
</script>

<template>
  <section class="consultation-section" aria-label="门诊问病与体格检查">
    <div class="section-toolbar">
      <div>
        <span class="eyebrow">OUTPATIENT CONSULTATION</span>
        <h2>问病与结构化体格检查</h2>
      </div>
      <div class="toolbar-actions">
        <span class="status-dot" :class="{ readonly }"></span>
        <span class="consult-status">{{ statusText }}</span>
        <el-button size="small" :loading="station.loading.value" @click="loadConsultation">
          加载问诊
        </el-button>
      </div>
    </div>

    <el-alert
      v-if="station.errorMessage.value"
      type="error"
      :closable="false"
      show-icon
      :title="station.errorMessage.value"
      class="section-alert"
    />

    <el-alert
      v-if="readonly"
      type="warning"
      show-icon
      :closable="false"
      title="问诊已签名锁定。请到电子病历修订新版本。"
      class="section-alert"
    />

    <div v-if="missing.length" class="alert alert-warning section-alert" role="status">
      生成前仍缺：{{ missing.join('、') }}
    </div>

    <div class="consult-form" :class="{ 'is-readonly': readonly }">
      <div class="form-grid">
        <label class="form-field form-field--full">
          <span class="required">主诉</span>
          <textarea
            v-model="station.form.chiefComplaint"
            :disabled="readonly"
            rows="2"
            maxlength="1000"
            placeholder="患者主要症状、持续时间…"
          ></textarea>
        </label>

        <label class="form-field form-field--full">
          <span>现病史</span>
          <textarea
            v-model="station.form.presentIllness"
            :disabled="readonly"
            rows="3"
            maxlength="2000"
            placeholder="起病情况、症状演变、诊疗经过…"
          ></textarea>
        </label>

        <div class="form-field form-field--full">
          <div class="past-history-box" :class="{ 'is-readonly': readonly }">
            <div class="past-history-head">
              <span class="past-history-label">既往史</span>
              <div class="past-history-meta">
                <template v-if="station.pastHistoryTrace.value">
                  <span class="trace-tool">已参考历史病历</span>
                  <span
                    class="trace-mode"
                    :class="{ fallback: station.pastHistoryTrace.value.synthesisMode !== 'AI_FUNCTION_CALLING' }"
                  >
                    {{ pastHistoryModeLabel(station.pastHistoryTrace.value.synthesisMode) }}
                  </span>
                  <el-button
                    v-if="['AUTO', 'APPEND', 'REPLACE'].includes(station.pastHistoryTrace.value.appliedMode)"
                    size="small"
                    link
                    type="primary"
                    class="head-undo-btn"
                    @click="undoPastHistoryApply"
                  >
                    撤销填入
                  </el-button>
                </template>
                <span v-else-if="station.extractingPastHistory.value" class="trace-loading">
                  正在自动整理历史病历…
                </span>
              </div>
            </div>
            <textarea
              v-model="station.form.pastHistory"
              class="past-history-input"
              :disabled="readonly"
              rows="5"
              maxlength="2000"
              placeholder="既往疾病史、手术史、过敏史…"
              aria-label="既往史"
            ></textarea>
            <template v-if="station.pastHistoryTrace.value">
              <div v-if="station.pastHistoryTrace.value.sources.length" class="past-history-sources">
                <div
                  v-for="source in station.pastHistoryTrace.value.sources"
                  :key="source.recordId"
                  class="past-source-row"
                >
                  <span v-if="source.detailTier" class="trace-tier">
                    {{ detailTierLabel(source.detailTier) }}
                  </span>
                  <span class="past-source-main">
                    {{ source.recordDate || '日期未知' }} ·
                    {{ source.title || labelOf(source.recordType) || '历史病历' }}
                    <template v-if="source.status">（{{ labelOf(source.status) }}）</template>
                  </span>
                  <el-button
                    size="small"
                    link
                    type="primary"
                    class="trace-view-btn"
                    @click="openFullRecord(source.recordId)"
                  >
                    查看完整病历
                  </el-button>
                </div>
              </div>
              <div
                v-if="station.pastHistoryTrace.value.degradedReason
                  || station.pastHistoryTrace.value.warnings.length
                  || (station.pastHistoryTrace.value.appliedMode === 'PREVIEW'
                    && station.pastHistoryTrace.value.suggestedPastHistory)"
                class="past-history-foot"
              >
                <p v-if="station.pastHistoryTrace.value.degradedReason" class="trace-degraded">
                  {{ station.pastHistoryTrace.value.degradedReason }}
                </p>
                <div v-if="station.pastHistoryTrace.value.warnings.length" class="trace-warnings">
                  <span
                    v-for="(warning, index) in station.pastHistoryTrace.value.warnings"
                    :key="index"
                  >
                    {{ warning }}
                  </span>
                </div>
                <div
                  v-if="station.pastHistoryTrace.value.appliedMode === 'PREVIEW'
                    && station.pastHistoryTrace.value.suggestedPastHistory"
                  class="preview-bar"
                >
                  <span class="preview-text">建议：{{ station.pastHistoryTrace.value.suggestedPastHistory }}</span>
                  <span class="preview-actions">
                    <el-button size="small" link type="primary" @click="applyPastHistoryDraft('append')">
                      追加到末尾
                    </el-button>
                    <el-button size="small" link type="warning" @click="applyPastHistoryDraft('replace')">
                      替换原内容
                    </el-button>
                  </span>
                </div>
              </div>
            </template>
            <div v-if="station.pastHistoryError.value" class="past-history-foot past-history-retry">
              <span>{{ station.pastHistoryError.value }}</span>
              <el-button
                size="small"
                link
                type="primary"
                :disabled="readonly || !registrationId.trim() || station.extractingPastHistory.value"
                @click="retryExtractPastHistory"
              >
                重试
              </el-button>
            </div>
          </div>
        </div>

        <div class="form-field form-field--full">
          <span>体格检查</span>
          <PhysicalExamEditor
            v-model="station.form.physicalExam"
            :disabled="readonly"
          />
        </div>

        <label class="form-field">
          <span>初步诊断</span>
          <textarea
            v-model="station.form.initialDiagnosis"
            :disabled="readonly"
            rows="2"
            maxlength="1000"
            placeholder="初步诊断意见…"
          ></textarea>
        </label>

        <label class="form-field">
          <span>问诊备注</span>
          <textarea
            v-model="station.form.note"
            :disabled="readonly"
            rows="2"
            maxlength="2000"
            placeholder="其他需要记录的信息…"
          ></textarea>
        </label>
      </div>

      <div class="form-footer">
        <span class="step-hint">建议先保存问病草稿，依次完成检查检验与门诊处方后，在第 5 步综合生成规范病历。</span>
        <div class="action-group">
          <el-button
            size="small"
            type="primary"
            :loading="station.saving.value"
            :disabled="readonly || station.saving.value"
            @click="saveDraft"
          >
            保存问病草稿
          </el-button>
          <el-button
            size="small"
            type="success"
            plain
            :disabled="!registrationId.trim()"
            @click="emit('next-step', 'exam')"
          >
            下一步：开具检查检验
          </el-button>
          <el-button
            size="small"
            :disabled="!registrationId.trim()"
            @click="emit('next-step', 'emr')"
          >
            直接去生成病历
          </el-button>
          <el-button
            v-if="linkedRecordId"
            size="small"
            @click="openFullRecord(linkedRecordId)"
          >
            查看完整病历
          </el-button>
        </div>
      </div>

      <p v-if="station.generation.value" class="generation-line">
        生成状态：{{ labelOf(station.generation.value.status) }} {{ station.generation.value.progressPercent ?? '' }}%
        <el-button
          v-if="linkedRecordId"
          size="small"
          link
          type="primary"
          @click="openFullRecord(linkedRecordId)"
        >
          查看完整病历
        </el-button>
      </p>
    </div>
    <EmrFullRecordDrawer :viewer="fullViewer" @edit="editFullRecord" />
  </section>
</template>

<style scoped>
.consultation-section { min-width: 0; }
.consultation-section :focus-visible { outline: 2px solid var(--accent); outline-offset: 2px; }
.consultation-section .calm-mono { font-variant-numeric: tabular-nums; }
.consultation-section .section-card { border-radius: var(--radius-lg); }
@media (max-width: 960px) { .consultation-section { min-width: 0; } }
@media (prefers-reduced-motion: reduce) { .consultation-section * { transition-duration: 0.01ms !important; } }
</style>
