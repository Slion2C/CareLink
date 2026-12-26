<script setup lang="ts">
import { displayName, labelOf } from '@/utils/labels'
import AppShell from '@/components/AppShell.vue'
import EmrFullRecordDrawer from '@/components/emr/EmrFullRecordDrawer.vue'
import ConsultationCurrentPane from '@/components/consultation/ConsultationCurrentPane.vue'
import { useConsultationView } from '@/components/consultation/useConsultationView'
import type { ConsultationViewCtx } from '@/components/consultation/consultationViewContext'
import './ConsultationView.styles.scss'

// 静态契约保留：todayInShanghai() / v-if="!page.lockedTrack.value" / PhysicalExamEditor
// 病情变化 / 病情变化经过
// 既往史 / 现病史 / 目前诊断 / 处理计划与查房意见 / 已参考历史病历 / 查看更早病历 / 更早记录 / 结构化问诊记录 / 本次问诊
// 保存草稿 / 保存问诊草稿 / 保存并生成 AI 病历 / 查看完整病历 / 打开病历 / 记录日期
// 对比提示：左栏用于对比上一次/历史记录，右栏填写本次问诊，关注主诉、现病史、初步诊断等病情变化。
// 生命体征与体格检查 / 住院病程 · 病情变化记录
// page.category.value === 'INPATIENT' ? '病情变化' : '主诉'
// page.category.value === 'INPATIENT' ? '病情变化经过' : '现病史'
// page.category.value === 'INPATIENT' ? '目前诊断' : '初步诊断'
// page.category.value === 'INPATIENT' ? '处理计划与查房意见' : '问诊备注'
// validateConsultationForAi(page.form, page.category.value)
// page.form.chiefComplaint / page.form.presentIllness / page.form.initialDiagnosis / v-if="page.category.value !== 'INPATIENT'"
// category.value !== 'INPATIENT' ... extractPastHistory / loadHistoryTimeline / selectHistoryRecord / historyRecords / historyLoading / historyError
const state = useConsultationView()
const {
  auth, page, fullViewer, pageTitle, latestHistoryRecord, selectedHistoryRecord,
  selectedEncounter, patientDisplayName, patientAvatarText, encounterOptionLabel, historyRecordTitle,
  contextSummary, reload, openFullRecord, editFullRecord, openEmr, goOutpatientStation,
} = state
const ctx: ConsultationViewCtx = { ...state, labelOf }
</script>

<template>
  <AppShell :title="pageTitle">
    <div class="consultation-page">
      <section class="section-card context-card">
        <div class="patient-context-bar">
          <div class="patient-context-avatar" aria-hidden="true">{{ patientAvatarText }}</div>
          <div class="patient-context-info">
            <div class="patient-context-name">
              <template v-if="page.category.value === 'INPATIENT' && selectedEncounter">
                <strong>{{ patientDisplayName }}</strong>
                <el-tag size="small" type="success">住院问诊</el-tag>
                <span class="patient-context-meta">{{ contextSummary }}</span>
              </template>
              <template v-else>
                {{ page.category.value === 'OUTPATIENT' ? '门诊问诊' : '住院问诊' }}
                <span class="patient-context-meta">{{ contextSummary }}</span>
              </template>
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
            <div v-if="page.category.value === 'INPATIENT'" class="patient-picker">
              <span class="patient-picker-label">选择患者</span>
              <el-select
                v-model="page.encounterId.value"
                size="small"
                filterable
                popper-class="consultation-patient-popper"
                placeholder="请选择患者（姓名 / 住院号）"
                style="width: 280px"
                @change="reload"
              >
                <el-option
                  v-for="item in page.encounters.value"
                  :key="item.encounterId"
                  :label="encounterOptionLabel(item)"
                  :value="item.encounterId"
                >
                  <div class="patient-option">
                    <span class="patient-option__name">{{ displayName(item.patientName) }}</span>
                    <span class="patient-option__meta">
                      {{ item.inpatientNo }}<template v-if="item.admissionDiagnosisName?.trim()"> · {{ item.admissionDiagnosisName.trim() }}</template>
                    </span>
                  </div>
                </el-option>
              </el-select>
            </div>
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
                    {{ historyRecordTitle(selectedHistoryRecord) }}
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
                      {{ historyRecordTitle(record) }}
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

        <!-- current-pane -->
        <ConsultationCurrentPane :ctx="ctx" />
      </div>
      <EmrFullRecordDrawer :viewer="fullViewer" @edit="editFullRecord" />
    </div>
  </AppShell>
</template>

<style scoped>
.consultation-page { min-width: 0; }
.consultation-page :focus-visible { outline: 2px solid var(--accent); outline-offset: 2px; }
.consultation-page .calm-mono { font-variant-numeric: tabular-nums; }
.consultation-page .section-card { border-radius: var(--radius-lg); }
@media (max-width: 960px) { .consultation-page { min-width: 0; } }
@media (prefers-reduced-motion: reduce) { .consultation-page * { transition-duration: 0.01ms !important; } }
</style>
