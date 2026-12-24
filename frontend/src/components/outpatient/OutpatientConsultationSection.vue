<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { labelOf } from '@/utils/labels'
import { useRouter } from 'vue-router'
import PhysicalExamEditor from '@/components/consultation/PhysicalExamEditor.vue'
import EmrFullRecordDrawer from '@/components/emr/EmrFullRecordDrawer.vue'
import {
  isConsultationReadonly,
  templatesForConsultationTrack,
  validateConsultationForAi,
  type ConsultationStation,
} from '@/composables/useConsultations'
import { useEmrFullViewer } from '@/composables/useEmrFullViewer'
import { safeMessage } from '@/composables/clinicalAsync'

const props = defineProps<{
  station: ConsultationStation
  registrationId: string
  patientId: string
}>()

const router = useRouter()
const fullViewer = useEmrFullViewer()
const templateCode = ref('')
const recordDate = ref(new Date().toISOString().slice(0, 10))

const readonly = computed(() => isConsultationReadonly(props.station.current.value?.status))
const missing = computed(() => validateConsultationForAi(props.station.form))
const visibleTemplates = computed(() =>
  templatesForConsultationTrack(props.station.templates.value, 'OUTPATIENT'))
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

watch(visibleTemplates, (list) => {
  if (!list.some((item) => item.code === templateCode.value)) {
    templateCode.value = list[0]?.code ?? ''
  }
}, { immediate: true })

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

onMounted(async () => {
  try {
    await props.station.loadLookups()
    templateCode.value = visibleTemplates.value[0]?.code ?? templateCode.value
  } catch (error) {
    safeMessage('error', error instanceof Error ? error.message : '门诊问诊模板加载失败')
  }
})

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
    safeMessage('error', error instanceof Error ? error.message : '问诊加载失败')
  }
}

async function saveDraft() {
  await props.station.saveDraft()
}

async function generate() {
  const selected = visibleTemplates.value.find((item) => item.code === templateCode.value)
  if (!selected) {
    safeMessage('warning', '请选择与门诊问诊匹配的模板')
    return
  }
  await props.station.saveAndGenerate(selected.code, selected.recordType, recordDate.value)
}

async function cancelGeneration() {
  await props.station.cancelGeneration()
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

function openEmr() {
  const current = props.station.current.value
  void router.push({
    path: '/emr',
    query: {
      category: 'OUTPATIENT',
      registrationId: props.registrationId,
      patientId: props.patientId,
      ...(current?.emrRecordId ? { recordId: current.emrRecordId } : {}),
    },
  })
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
                  <span class="trace-tool">
                    {{ station.pastHistoryTrace.value.toolName || 'get_emr_history' }}
                    · 调用编号 {{ station.pastHistoryTrace.value.toolCallId || '—' }}
                  </span>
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
        <div class="template-group">
          <label for="outpatient-consult-template">门诊模板</label>
          <el-select
            id="outpatient-consult-template"
            v-model="templateCode"
            size="small"
            placeholder="选择模板"
            :disabled="readonly"
            style="width: 190px"
          >
            <el-option
              v-for="item in visibleTemplates"
              :key="item.code"
              :label="item.name"
              :value="item.code"
            />
          </el-select>
          <input
            v-model="recordDate"
            class="date-input"
            type="date"
            aria-label="病历日期"
            :disabled="readonly"
          />
        </div>
        <div class="action-group">
          <el-button
            size="small"
            :loading="station.saving.value"
            :disabled="readonly || station.saving.value"
            @click="saveDraft"
          >
            暂存问诊草稿
          </el-button>
          <el-button
            size="small"
            type="primary"
            :loading="station.saving.value"
            :disabled="readonly || !templateCode || station.saving.value"
            @click="generate"
          >
            保存并生成 AI 门诊病历
          </el-button>
          <el-button
            v-if="station.generation.value"
            size="small"
            type="warning"
            @click="cancelGeneration"
          >
            取消生成
          </el-button>
          <el-button
            size="small"
            :disabled="!linkedRecordId"
            @click="openFullRecord(linkedRecordId)"
          >
            查看完整病历
          </el-button>
          <el-button size="small" @click="openEmr">前往电子病历</el-button>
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
.consultation-section {
  padding: 16px 20px 20px;
  border-bottom: 1px solid var(--border);
  background: var(--surface);
}

.section-toolbar {
  display: flex;
  align-items: flex-end;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 12px;
}

.section-toolbar h2 {
  margin: 6px 0 0;
  font: 700 17px/1.2 var(--font-display);
}

.toolbar-actions {
  display: flex;
  align-items: center;
  gap: 7px;
  flex-wrap: wrap;
  justify-content: flex-end;
}

.status-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--accent);
}

.status-dot.readonly {
  background: var(--warning);
}

.consult-status {
  color: var(--muted);
  font-size: 11px;
  white-space: nowrap;
}

.section-alert {
  margin-bottom: 10px;
}

.consult-form.is-readonly {
  opacity: 0.88;
}

.form-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px;
}

.form-field {
  display: grid;
  gap: 5px;
  min-width: 0;
}

.form-field--full {
  grid-column: 1 / -1;
}

.form-field > span {
  color: var(--muted);
  font-size: 11px;
  font-weight: 500;
}

.form-field > span.required::after {
  content: ' *';
  color: var(--danger);
}

.past-history-box {
  display: grid;
  gap: 0;
  border: 1px solid var(--border);
  border-radius: 12px;
  background: var(--surface);
  overflow: hidden;
  transition: border-color 0.15s ease, box-shadow 0.15s ease;
}

.past-history-box:focus-within {
  border-color: var(--accent);
  box-shadow: 0 0 0 3px var(--accent-soft);
}

.past-history-box.is-readonly {
  opacity: 0.88;
}

.past-history-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 7px 10px;
  border-bottom: 1px solid var(--border);
  background: color-mix(in oklch, var(--bg) 55%, var(--surface));
  font-size: 11px;
}

.past-history-label {
  flex: 0 0 auto;
  color: var(--muted);
  font-weight: 600;
}

.past-history-meta {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  flex-wrap: wrap;
  gap: 6px;
  min-width: 0;
}

.trace-tool {
  color: var(--muted);
  font-family: var(--font-mono);
}

.trace-mode {
  padding: 1px 7px;
  border-radius: 999px;
  background: var(--success-soft);
  color: var(--success);
  font-size: 10px;
  font-weight: 600;
  white-space: nowrap;
}

.trace-mode.fallback {
  background: var(--warning-soft);
  color: var(--warning);
}

.trace-loading {
  color: var(--accent);
  font-size: 11px;
}

.head-undo-btn {
  padding: 0;
  height: auto;
}

.past-history-box textarea.past-history-input {
  width: 100%;
  min-height: 112px;
  resize: vertical;
  padding: 10px 11px;
  border: 0;
  border-radius: 0;
  background: transparent;
  color: var(--fg);
  font: 13px/1.6 var(--font-body);
  outline: none;
  box-shadow: none;
}

.past-history-box textarea.past-history-input:focus {
  border: 0;
  box-shadow: none;
}

.past-history-box textarea.past-history-input:disabled {
  cursor: not-allowed;
  opacity: 0.75;
}

.past-history-sources {
  display: grid;
  gap: 3px;
  padding: 7px 10px;
  border-top: 1px solid var(--border);
}

.past-source-row {
  display: flex;
  align-items: center;
  gap: 6px;
  min-height: 22px;
  color: var(--muted);
  font-size: 11px;
  line-height: 1.4;
}

.trace-tier {
  flex: 0 0 auto;
  padding: 1px 6px;
  border-radius: 999px;
  background: var(--fg-soft);
  color: var(--accent);
  font-size: 10px;
  font-weight: 600;
  white-space: nowrap;
}

.past-source-main {
  flex: 1 1 auto;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.trace-view-btn {
  flex: 0 0 auto;
  padding: 0;
  height: auto;
}

.past-history-foot {
  display: grid;
  gap: 5px;
  padding: 7px 10px;
  border-top: 1px solid var(--border);
  background: color-mix(in oklch, var(--accent-soft) 30%, var(--surface));
  font-size: 11px;
}

.trace-degraded {
  margin: 0;
  color: var(--warning);
}

.trace-warnings {
  display: grid;
  gap: 2px;
}

.trace-warnings span {
  color: var(--warning);
}

.preview-bar {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}

.preview-text {
  flex: 1 1 220px;
  min-width: 0;
  color: var(--fg);
  line-height: 1.5;
}

.preview-actions {
  display: inline-flex;
  align-items: center;
  flex: 0 0 auto;
  gap: 4px;
}

.past-history-retry {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  color: var(--warning);
}

.form-field textarea {
  width: 100%;
  resize: vertical;
  padding: 8px 10px;
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--surface);
  color: var(--fg);
  font: 13px/1.55 var(--font-body);
  outline: none;
}

.form-field textarea:focus {
  border-color: var(--accent);
  box-shadow: 0 0 0 3px var(--accent-soft);
}

.form-field textarea:disabled {
  cursor: not-allowed;
  opacity: 0.7;
}

.form-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  margin-top: 14px;
  padding-top: 12px;
  border-top: 1px solid var(--border);
}

.template-group,
.action-group {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.template-group label {
  color: var(--muted);
  font-size: 11px;
}

.date-input {
  padding: 5px 8px;
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--surface);
  color: var(--fg);
  font: 12px/1.4 var(--font-mono);
  outline: none;
}

.date-input:focus {
  border-color: var(--accent);
  box-shadow: 0 0 0 3px var(--accent-soft);
}

.generation-line {
  margin: 10px 0 0;
  color: var(--accent);
  font-size: 12px;
}

@media (max-width: 720px) {
  .form-grid {
    grid-template-columns: 1fr;
  }
}
</style>
