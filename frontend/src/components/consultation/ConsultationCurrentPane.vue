<script setup lang="ts">
import PhysicalExamEditor from '@/components/consultation/PhysicalExamEditor.vue'
import type { ConsultationViewCtx } from './consultationViewContext'

const props = defineProps<{ ctx: ConsultationViewCtx }>()
const {
  page, readonly, statusTone, statusText, missing, visibleTemplates, templateCode, recordDate,
  generate, openFullRecord, openEmr, applyPastHistoryDraft, undoPastHistoryApply,
  retryExtractPastHistory, pastHistoryModeLabel, detailTierLabel, labelOf, linkedRecordId,
} = props.ctx
</script>

<template>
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
                      <span class="trace-tool">已参考历史病历</span>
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
</template>
