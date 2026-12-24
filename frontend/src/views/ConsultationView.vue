<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { labelOf } from '@/utils/labels'
import { useRouter } from 'vue-router'
import AppShell from '@/components/AppShell.vue'
import PhysicalExamEditor from '@/components/consultation/PhysicalExamEditor.vue'
import EmrFullRecordDrawer from '@/components/emr/EmrFullRecordDrawer.vue'
import {
  isConsultationReadonly,
  templatesForConsultationTrack,
  useConsultations,
  validateConsultationForAi,
} from '@/composables/useConsultations'
import { useEmrFullViewer } from '@/composables/useEmrFullViewer'
import { safeMessage } from '@/composables/clinicalAsync'
import { useAuthStore } from '@/stores/auth'

const router = useRouter()
const auth = useAuthStore()
const page = useConsultations()
const fullViewer = useEmrFullViewer()
const pageTitle = computed(() => {
  if (auth.isOutpatientWorkspace) return '门诊问病'
  if (auth.isInpatientWorkspace) return '住院问病'
  return '医生问病'
})
const templateCode = ref('')
const recordDate = ref(new Date().toISOString().slice(0, 10))
const missing = computed(() => validateConsultationForAi(page.form, page.category.value))
const readonly = computed(() => isConsultationReadonly(page.current.value?.status))
const visibleTemplates = computed(() => templatesForConsultationTrack(page.templates.value, page.category.value))
const linkedRecordId = computed(() =>
  page.generation.value?.recordId || page.current.value?.emrRecordId || null)
const latestHistoryRecord = computed(() => page.historyRecords.value[0] ?? null)
const selectedHistoryRecord = computed(() => {
  const records = page.historyRecords.value
  if (records.length === 0) {
    return null
  }
  return records.find((record) => record.recordId === page.selectedHistoryRecordId.value)
    ?? records[0]
})

function pastHistoryModeLabel(mode: string | null | undefined): string {
  return mode === 'AI_FUNCTION_CALLING' ? 'AI Function Calling 总结' : '规则提取（本地降级）'
}

function detailTierLabel(tier: string | null | undefined): string {
  if (tier === 'DETAILED') return '最近·详'
  if (tier === 'SUMMARY') return '近期·中'
  if (tier === 'BRIEF') return '早期·简'
  return ''
}

const statusTone = computed(() => {
  if (readonly.value) return 'warning'
  if (page.generation.value) return 'accent'
  if (page.saving.value) return 'saving'
  return 'info'
})

const statusText = computed(() => {
  if (readonly.value) return '问诊已签名锁定，请到电子病历修订新版本。'
  if (page.saving.value) return '保存中，请稍候…'
  if (page.generation.value) {
    const task = page.generation.value
    return `AI 病历生成中：${labelOf(task.status)} ${task.progressPercent ?? ''}%`
  }
  if (page.current.value) {
    return `问诊已加载（${labelOf(page.current.value.status)}），可继续编辑或生成 AI 病历`
  }
  return '编辑中 — 请填写以下问诊项目'
})

const contextSummary = computed(() => {
  const current = page.current.value
  const id = page.category.value === 'OUTPATIENT'
    ? page.registrationId.value.trim()
    : page.encounterId.value.trim()
  if (current?.emrRecordId) return `已关联病历 ${current.emrRecordId}`
  return id ? `${page.category.value === 'OUTPATIENT' ? '挂号单' : '住院记录'} ${id}` : '尚未选择就诊上下文'
})

watch(visibleTemplates, (list) => {
  if (!list.some((item) => item.code === templateCode.value)) {
    templateCode.value = list[0]?.code ?? ''
  }
})

watch([
  () => page.category.value,
  () => page.encounterId.value,
  () => page.registrationId.value,
], () => {
  fullViewer.reset()
}, { flush: 'sync' })

onMounted(async () => {
  try {
    await page.loadLookups()
    templateCode.value = visibleTemplates.value[0]?.code ?? ''
    if (page.encounterId.value) {
      await reload()
    }
  } catch (error) {
    safeMessage('error', error instanceof Error ? error.message : '问诊选项加载失败')
  }
})

onUnmounted(() => {
  fullViewer.dispose()
})

async function reload() {
  try {
    await page.load()
    await page.loadHistoryTimeline()
    if (page.category.value !== 'INPATIENT'
        && !readonly.value
        && page.form.pastHistory.trim() === '') {
      await page.extractPastHistory({ silent: true })
    }
  } catch (error) {
    safeMessage('error', error instanceof Error ? error.message : '问诊加载失败')
  }
}

async function retryExtractPastHistory() {
  if (readonly.value) {
    return
  }
  await page.extractPastHistory()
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
      category: record.emrCategory || page.category.value,
      encounterId: record.encounterId ?? '',
      registrationId: record.registrationId ?? '',
      recordId: record.recordId,
    },
  })
}

function applyPastHistoryDraft(mode: 'append' | 'replace') {
  page.applyPastHistoryDraft(mode)
}

function undoPastHistoryApply() {
  page.undoPastHistoryApply()
}

function openEmr() {
  const current = page.current.value
  if (!current?.emrRecordId) {
    return
  }
  void router.push({
    path: '/emr',
    query: {
      category: current.emrCategory,
      encounterId: current.encounterId ?? '',
      registrationId: current.registrationId ?? '',
      recordId: current.emrRecordId,
    },
  })
}

function generate() {
  const selected = visibleTemplates.value.find((item) => item.code === templateCode.value)
  if (!selected) {
    safeMessage('warning', '请选择与当前轨道匹配的模板')
    return
  }
  void page.saveAndGenerate(selected.code, selected.recordType, recordDate.value)
}

function goOutpatientStation() {
  void router.push('/outpatient')
}
</script>

<template>
  <AppShell :title="pageTitle">
    <div class="consultation-page">
      <section class="section-card context-card">
        <div class="patient-context-bar">
          <div class="patient-context-avatar" aria-hidden="true">患</div>
          <div class="patient-context-info">
            <div class="patient-context-name">
              {{ page.category.value === 'OUTPATIENT' ? '门诊问诊' : '住院问诊' }}
              <span class="patient-context-meta">{{ contextSummary }}</span>
            </div>
            <div class="patient-context-complaint">
              {{ page.category.value === 'INPATIENT' ? '病情变化' : '主诉' }}：
              {{ page.form.chiefComplaint.trim() || '待填写' }}
            </div>
          </div>
          <div class="patient-context-actions">
            <el-radio-group
              v-if="!page.lockedTrack.value"
              v-model="page.category.value"
              size="small"
              @change="reload"
            >
              <el-radio-button value="INPATIENT">住院问诊</el-radio-button>
              <el-radio-button value="OUTPATIENT">门诊问诊</el-radio-button>
            </el-radio-group>
            <el-select
              v-if="page.category.value === 'INPATIENT'"
              v-model="page.encounterId.value"
              size="small"
              placeholder="选择住院记录"
              style="width: 180px"
              @change="reload"
            >
              <el-option
                v-for="item in page.encounters.value"
                :key="item.encounterId"
                :label="item.inpatientNo"
                :value="item.encounterId"
              />
            </el-select>
            <el-input
              v-else
              v-model="page.registrationId.value"
              size="small"
              placeholder="挂号单号"
              style="width: 170px"
              @change="reload"
            />
            <el-button v-if="auth.isOutpatientWorkspace" size="small" @click="goOutpatientStation">
              门诊医生站
            </el-button>
            <el-button v-if="page.current.value?.emrRecordId" size="small" type="primary" plain @click="openEmr">
              打开病历
            </el-button>
          </div>
        </div>
      </section>

      <div class="consultation-split">
        <aside class="history-pane section-card">
          <div class="section-title">
            既往记录 · 病情变化对照
            <span class="section-subtitle">左：上一次及历史 · 右：本次问诊</span>
          </div>
          <div class="section-body history-body">
            <p class="history-compare-tip">
              左栏用于对比上一次及历史记录，右栏填写本次问诊，关注主诉、现病史、初步诊断等病情变化。
            </p>
            <div v-if="page.historyLoading.value" class="history-state">
              正在加载既往记录…
            </div>
            <div v-else-if="page.historyError.value" class="history-error">
              <span>{{ page.historyError.value }}</span>
              <el-button size="small" link type="primary" @click="page.loadHistoryTimeline()">
                重试
              </el-button>
            </div>
            <div v-else-if="!page.historyRecords.value.length" class="history-empty">
              暂未获取到既往记录
            </div>
            <template v-else>
              <article v-if="selectedHistoryRecord" class="history-selected-card">
                <div class="history-selected-head">
                  <el-tag
                    size="small"
                    :type="selectedHistoryRecord.recordId === latestHistoryRecord?.recordId ? 'success' : 'info'"
                  >
                    {{ selectedHistoryRecord.recordId === latestHistoryRecord?.recordId ? '上一次' : '历史记录' }}
                  </el-tag>
                  <span class="history-date">
                    {{ selectedHistoryRecord.recordDate || '日期未知' }}
                  </span>
                  <span class="history-title">
                    {{ selectedHistoryRecord.title || labelOf(selectedHistoryRecord.recordType) || '历史病历' }}
                  </span>
                  <el-tag v-if="selectedHistoryRecord.status" size="small" type="info">
                    {{ labelOf(selectedHistoryRecord.status) }}
                  </el-tag>
                </div>
                <p class="history-summary">
                  {{ selectedHistoryRecord.summary || '暂无摘要内容' }}
                </p>
                <div class="history-selected-actions">
                  <el-button
                    size="small"
                    type="primary"
                    plain
                    :disabled="!selectedHistoryRecord.recordId"
                    @click="openFullRecord(selectedHistoryRecord.recordId)"
                  >
                    查看完整病历
                  </el-button>
                </div>
              </article>
              <div class="history-list-head">更早记录 / 历史记录</div>
              <ul class="history-list">
                <li v-for="record in page.historyRecords.value" :key="record.recordId">
                  <button
                    type="button"
                    class="history-item"
                    :class="{ 'is-selected': record.recordId === page.selectedHistoryRecordId.value }"
                    @click="page.selectHistoryRecord(record.recordId)"
                  >
                    <span class="history-item-date">{{ record.recordDate || '日期未知' }}</span>
                    <span class="history-item-main">
                      {{ record.title || labelOf(record.recordType) || '历史病历' }}
                    </span>
                    <el-tag
                      v-if="record.recordId === latestHistoryRecord?.recordId"
                      size="small"
                      type="success"
                    >
                      上一次
                    </el-tag>
                  </button>
                </li>
              </ul>
              <div class="history-compare-note">
                对比提示：左栏用于对比上一次/历史记录，右栏填写本次问诊，关注主诉、现病史、初步诊断等病情变化。
              </div>
            </template>
          </div>
        </aside>

        <section class="current-pane">
          <div class="current-pane-title">本次问诊</div>

          <div class="status-banner" :class="statusTone" role="status" aria-live="polite">
            <span class="status-dot"></span>
            <span>{{ statusText }}</span>
          </div>

      <el-alert
        v-if="page.errorMessage.value"
        type="error"
        :closable="false"
        show-icon
        :title="page.errorMessage.value"
        class="consult-alert"
      />

      <div v-if="missing.length" class="alert alert-warning consult-alert" role="alert">
        生成前仍缺：{{ missing.join('、') }}
      </div>

      <section class="section-card">
        <div class="section-title">
          结构化问诊记录
          <span class="section-subtitle">
            <template v-if="page.category.value === 'INPATIENT'">住院病程 · 病情变化记录 · </template>
            {{ readonly ? '已锁定 · 只读' : '门诊 / 住院双轨锁定' }}
          </span>
        </div>
        <div class="section-body">
          <div class="consult-form-grid" :class="{ 'is-readonly': readonly }">
            <label class="form-field form-field--full">
              <span class="required">{{ page.category.value === 'INPATIENT' ? '病情变化' : '主诉' }}</span>
              <textarea
                v-model="page.form.chiefComplaint"
                :disabled="readonly"
                rows="2"
                maxlength="1000"
                :placeholder="page.category.value === 'INPATIENT'
                  ? '本次病情变化、出现或加重时间…'
                  : '患者主要症状、持续时间…'"
              ></textarea>
            </label>
            <label class="form-field form-field--full">
              <span>{{ page.category.value === 'INPATIENT' ? '病情变化经过' : '现病史' }}</span>
              <textarea
                v-model="page.form.presentIllness"
                :disabled="readonly"
                rows="3"
                maxlength="2000"
                :placeholder="page.category.value === 'INPATIENT'
                  ? '起病/变化时间、诱因、演变过程、目前病情及诊疗经过…'
                  : '起病情况、症状演变、诊疗经过…'"
              ></textarea>
            </label>
            <div v-if="page.category.value !== 'INPATIENT'" class="form-field form-field--full">
              <div class="past-history-box" :class="{ 'is-readonly': readonly }">
                <div class="past-history-head">
                  <span class="past-history-label">既往史</span>
                  <div class="past-history-meta">
                    <template v-if="page.pastHistoryTrace.value">
                      <span class="trace-tool">
                        {{ page.pastHistoryTrace.value.toolName || 'get_emr_history' }}
                        · 调用编号 {{ page.pastHistoryTrace.value.toolCallId || '—' }}
                      </span>
                      <span
                        class="trace-mode"
                        :class="{ fallback: page.pastHistoryTrace.value.synthesisMode !== 'AI_FUNCTION_CALLING' }"
                      >
                        {{ pastHistoryModeLabel(page.pastHistoryTrace.value.synthesisMode) }}
                      </span>
                      <el-button
                        v-if="['AUTO', 'APPEND', 'REPLACE'].includes(page.pastHistoryTrace.value.appliedMode)"
                        size="small"
                        link
                        type="primary"
                        class="head-undo-btn"
                        @click="undoPastHistoryApply"
                      >
                        撤销填入
                      </el-button>
                    </template>
                    <span v-else-if="page.extractingPastHistory.value" class="trace-loading">
                      正在自动整理历史病历…
                    </span>
                  </div>
                </div>
                <textarea
                  v-model="page.form.pastHistory"
                  class="past-history-input"
                  :disabled="readonly"
                  rows="5"
                  maxlength="2000"
                  placeholder="既往疾病史、手术史、过敏史…"
                  aria-label="既往史"
                ></textarea>
                <template v-if="page.pastHistoryTrace.value">
                  <div v-if="page.pastHistoryTrace.value.sources.length" class="past-history-sources">
                    <div
                      v-for="source in page.pastHistoryTrace.value.sources"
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
                    v-if="page.pastHistoryTrace.value.degradedReason
                      || page.pastHistoryTrace.value.warnings.length
                      || (page.pastHistoryTrace.value.appliedMode === 'PREVIEW'
                        && page.pastHistoryTrace.value.suggestedPastHistory)"
                    class="past-history-foot"
                  >
                    <p v-if="page.pastHistoryTrace.value.degradedReason" class="trace-degraded">
                      {{ page.pastHistoryTrace.value.degradedReason }}
                    </p>
                    <div v-if="page.pastHistoryTrace.value.warnings.length" class="trace-warnings">
                      <span
                        v-for="(warning, index) in page.pastHistoryTrace.value.warnings"
                        :key="index"
                      >
                        {{ warning }}
                      </span>
                    </div>
                    <div
                      v-if="page.pastHistoryTrace.value.appliedMode === 'PREVIEW'
                        && page.pastHistoryTrace.value.suggestedPastHistory"
                      class="preview-bar"
                    >
                      <span class="preview-text">建议：{{ page.pastHistoryTrace.value.suggestedPastHistory }}</span>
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
                <div v-if="page.pastHistoryError.value" class="past-history-foot past-history-retry">
                  <span>{{ page.pastHistoryError.value }}</span>
                  <el-button
                    size="small"
                    link
                    type="primary"
                    :disabled="readonly || page.extractingPastHistory.value"
                    @click="retryExtractPastHistory"
                  >
                    重试
                  </el-button>
                </div>
              </div>
            </div>
            <div class="form-field form-field--full">
              <span>{{ page.category.value === 'INPATIENT' ? '生命体征与体格检查' : '体格检查' }}</span>
              <PhysicalExamEditor
                v-model="page.form.physicalExam"
                :disabled="readonly"
              />
            </div>
            <label class="form-field">
              <span>{{ page.category.value === 'INPATIENT' ? '目前诊断' : '初步诊断' }}</span>
              <textarea
                v-model="page.form.initialDiagnosis"
                :disabled="readonly"
                rows="2"
                maxlength="1000"
                :placeholder="page.category.value === 'INPATIENT'
                  ? '目前诊断意见…'
                  : '初步诊断意见…'"
              ></textarea>
            </label>
            <label class="form-field">
              <span>{{ page.category.value === 'INPATIENT' ? '处理计划与查房意见' : '问诊备注' }}</span>
              <textarea
                v-model="page.form.note"
                :disabled="readonly"
                rows="2"
                maxlength="2000"
                :placeholder="page.category.value === 'INPATIENT'
                  ? '处理计划、医嘱调整及上级医师查房意见…'
                  : '其他需要记录的信息…'"
              ></textarea>
            </label>
          </div>
        </div>
        <div class="form-footer">
          <div class="template-group">
            <label for="consultation-template">模板</label>
            <el-select
              id="consultation-template"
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
              aria-label="记录日期"
              :disabled="readonly"
            />
          </div>
          <div class="action-group">
            <el-button
              size="small"
              type="primary"
              :loading="page.saving.value"
              :disabled="readonly || page.saving.value"
              @click="page.saveDraft()"
            >
              保存问诊草稿
            </el-button>
            <el-button
              size="small"
              :disabled="readonly || !templateCode || page.saving.value"
              @click="generate"
            >
              保存并生成 AI 病历
            </el-button>
            <el-button
              v-if="page.generation.value"
              size="small"
              type="warning"
              @click="page.cancelGeneration()"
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
            <el-button
              v-if="page.current.value?.emrRecordId"
              size="small"
              @click="openEmr"
            >
              打开病历
            </el-button>
          </div>
        </div>
      </section>
        </section>
      </div>
      <EmrFullRecordDrawer :viewer="fullViewer" @edit="editFullRecord" />
    </div>
  </AppShell>
</template>

<style scoped>
.consultation-page {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.context-card {
  margin-bottom: 0;
}

.consultation-split {
  display: grid;
  grid-template-columns: minmax(280px, 0.9fr) minmax(0, 1.35fr);
  align-items: start;
  gap: 16px;
}

.history-pane {
  position: sticky;
  top: 16px;
  min-width: 0;
  overflow: hidden;
}

.history-body {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.history-compare-tip {
  margin: 0;
  color: var(--muted);
  font-size: 12px;
  line-height: 1.6;
}

.history-state,
.history-empty {
  padding: 18px 8px;
  border: 1px dashed var(--border);
  border-radius: 10px;
  color: var(--muted);
  font-size: 12px;
  text-align: center;
}

.history-error {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 10px 12px;
  border: 1px solid color-mix(in oklch, var(--warning) 35%, var(--border));
  border-radius: 10px;
  background: var(--warning-soft);
  color: var(--warning);
  font-size: 12px;
}

.history-selected-card {
  display: grid;
  gap: 8px;
  padding: 12px;
  border: 1px solid color-mix(in oklch, var(--accent) 28%, var(--border));
  border-radius: 10px;
  background: var(--accent-light);
}

.history-selected-head {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  min-width: 0;
}

.history-date {
  color: var(--muted);
  font-family: var(--font-mono);
  font-size: 11px;
  white-space: nowrap;
}

.history-title {
  color: var(--fg);
  font-size: 12px;
  font-weight: 600;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.history-summary {
  margin: 0;
  color: var(--fg);
  font-size: 12px;
  line-height: 1.65;
  white-space: pre-wrap;
  word-break: break-word;
}

.history-selected-actions {
  display: flex;
  justify-content: flex-end;
}

.history-list-head {
  color: var(--muted);
  font-size: 11px;
  font-weight: 600;
  letter-spacing: 0.04em;
}

.history-list {
  display: grid;
  gap: 6px;
  margin: 0;
  padding: 0;
  list-style: none;
}

.history-item {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  padding: 8px 10px;
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--surface);
  color: var(--fg);
  font-size: 12px;
  text-align: left;
  cursor: pointer;
  transition: border-color 0.15s ease, background 0.15s ease;
}

.history-item:hover {
  border-color: var(--accent);
}

.history-item.is-selected {
  border-color: var(--accent);
  background: var(--accent-soft);
  color: var(--accent);
}

.history-item-date {
  flex: 0 0 auto;
  color: var(--muted);
  font-family: var(--font-mono);
  font-size: 10px;
  white-space: nowrap;
}

.history-item-main {
  flex: 1 1 auto;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.history-compare-note {
  padding: 8px 10px;
  border-radius: 8px;
  background: var(--fg-soft);
  color: var(--muted);
  font-size: 11px;
  line-height: 1.55;
}

.current-pane {
  display: flex;
  flex-direction: column;
  gap: 12px;
  min-width: 0;
}

.current-pane-title {
  color: var(--fg);
  font: 600 13px/1.2 var(--font-display);
}

@media (max-width: 960px) {
  .consultation-split {
    grid-template-columns: 1fr;
  }

  .history-pane {
    position: static;
  }
}

.patient-context-bar {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 14px 20px;
  flex-wrap: wrap;
}

.patient-context-avatar {
  width: 38px;
  height: 38px;
  flex-shrink: 0;
  display: grid;
  place-items: center;
  border-radius: 50%;
  background: var(--accent-soft);
  color: var(--accent);
  font: 600 14px/1 var(--font-display);
}

.patient-context-info {
  flex: 1;
  min-width: 0;
}

.patient-context-name {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  font: 600 14px/1.3 var(--font-body);
}

.patient-context-meta {
  color: var(--muted);
  font-size: 12px;
  font-weight: 400;
}

.patient-context-complaint {
  margin-top: 3px;
  color: var(--muted);
  font-size: 12px;
}

.patient-context-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.status-banner {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 9px 16px;
  border-radius: 8px;
  font: 500 12px/1.4 var(--font-body);
}

.status-banner.info {
  background: var(--info-soft);
  color: var(--info);
}

.status-banner.saving {
  background: var(--warning-soft);
  color: var(--warning);
}

.status-banner.accent {
  background: var(--accent-soft);
  color: var(--accent);
}

.status-banner.warning {
  background: var(--warning-soft);
  color: var(--warning);
}

.status-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: currentColor;
}

.consult-alert {
  margin-bottom: 0;
}

.section-subtitle {
  margin-left: auto;
  color: var(--muted);
  font-size: 11px;
  font-weight: 400;
}

.consult-form-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 14px;
}

.consult-form-grid.is-readonly {
  opacity: 0.88;
}

.form-field {
  display: grid;
  gap: 6px;
  min-width: 0;
}

.form-field--full {
  grid-column: 1 / -1;
}

.form-field > span {
  color: var(--muted);
  font-size: 12px;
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
  padding: 8px 12px;
  border-bottom: 1px solid var(--border);
  background: color-mix(in oklch, var(--bg) 55%, var(--surface));
  font-size: 11px;
}

.past-history-label {
  flex: 0 0 auto;
  color: var(--muted);
  font-size: 12px;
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
  min-height: 120px;
  resize: vertical;
  padding: 11px 12px;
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
  padding: 8px 12px;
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
  padding: 8px 12px;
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
  flex: 1 1 240px;
  min-width: 0;
  color: var(--fg);
  line-height: 1.55;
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
  padding: 9px 11px;
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--surface);
  color: var(--fg);
  font: 13px/1.6 var(--font-body);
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
  flex-wrap: wrap;
  gap: 12px;
  padding: 14px 20px;
  border-top: 1px solid var(--border);
  background: color-mix(in oklch, var(--bg) 50%, var(--surface));
}

.template-group,
.action-group {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.template-group label {
  color: var(--muted);
  font-size: 12px;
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

@media (max-width: 720px) {
  .consult-form-grid {
    grid-template-columns: 1fr;
  }

  .patient-context-bar {
    padding: 12px 14px;
  }

  .form-footer {
    padding: 12px 14px;
  }
}
</style>
