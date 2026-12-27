<script setup lang="ts">
import { computed } from 'vue'
import { ElMessageBox } from 'element-plus'
import { emrSectionTitle } from '@/utils/labels'
import { evidenceVersionTag } from '@/composables/useEmrEditor'
import EmrRecordBook from '@/components/emr/EmrRecordBook.vue'
import type { EmrWorkbenchCtx } from './emrWorkbenchContext'

const props = defineProps<{ ctx: EmrWorkbenchCtx }>()
const {
  editor, availableSupplements, addSupplementSection, removeSupplementSectionByCode, canRemoveSection, sectionPlaceholder, pageTitle, timelineStation, canEditEmr, canUseAiAssistant, lockedTrack,
  patientKeyword, filteredPatients, selectPatientBox, refreshBook, canCreateAllergy, canConfirmAllergy, canReviewAllergy, allergyStation, confirmNoneKnownAllergy,
  createAllergyInline, confirmAllergyItem, canSignInpatientEmr, focusedRecordId, openTimelineRecord,
  openCreateDialog, bookRef, bookPages, bookPageIndex, degraded, emrSectionLabel,
  fmtDateTime, labelOf, timelineReadonlyHint, canOpenTimelineRecord, auth, emrCategoryLabel, recordStatusLabel, allergyStatusLabel, switchCategory, assistant, openArchive, exportFormat, exportRecord, attestation, fromVersion, toVersion,
} = props.ctx
const emptySectionTitles = computed(() => editor.store.sections
  .filter((section) => !(section.content || '').trim())
  .map((section) => emrSectionTitle(section)))
const overdueIssueTitle = computed(() => {
  const current = editor.store.current
  if (!current) {
    return ''
  }
  const dueRule = current.dueRule?.trim() || '超过文书书写时限'
  const dueAt = current.dueAt ? `（截止 ${fmtDateTime(current.dueAt)}）` : ''
  return `书写已超时：${dueRule}${dueAt}，请完善内容后完成签名`
})

async function rejectConflictWithReason(conflictId: string) {
  try {
    const { value } = await ElMessageBox.prompt('请填写不采纳该建议的医学理由', '不采纳并填理由', {
      type: 'warning',
      inputPlaceholder: '例如：结合患者病史与体征，原记录为真实情况',
      inputValidator: (v: string) => (v?.trim() ? true : '医学理由不能为空'),
      confirmButtonText: '确认不采纳',
      cancelButtonText: '取消',
    })
    await editor.resolveConflict(conflictId, false, value.trim())
  } catch {
    // 取消不提示
  }
}
</script>

<template>
    <div class="emr-page">
      <header class="emr-header">
        <div class="emr-header-main">
          <span class="eyebrow">{{ editor.store.category === 'OUTPATIENT' ? '门诊电子病历' : '住院电子病历' }}</span>
          <h2>{{ pageTitle }}</h2>
          <p v-if="editor.store.current">
            {{ editor.store.current.title }} · {{ editor.store.current.recordNo }}
          </p>
          <p v-else>点击患者盒子查看病历书，或新建病历开始书写。</p>
        </div>
        <div class="emr-header-actions">
          <el-radio-group v-if="!lockedTrack" :model-value="editor.store.category" @change="switchCategory">
            <el-radio-button value="INPATIENT">住院</el-radio-button>
            <el-radio-button value="OUTPATIENT">门诊</el-radio-button>
          </el-radio-group>
          <el-button type="primary" plain @click="refreshBook">刷新病历书</el-button>
          <template v-if="!auth.isOutpatientWorkspace">
            <el-button v-if="canUseAiAssistant" @click="assistant.open = true">AI 助手</el-button>
          </template>
        </div>
      </header>

      <el-alert v-if="editor.store.errorMessage" type="error" show-icon :title="editor.store.errorMessage" />

      <section class="card patient-boxes">
        <div class="section-head">
          <h3>患者病历 <span class="count">{{ timelineStation.patients.value.length }}</span></h3>
          <div class="section-head-tools">
            <el-input
              v-model.trim="patientKeyword"
              clearable
              class="patient-search-input"
              placeholder="搜索患者姓名 / 患者编号 / 住院号 / 诊断"
            />
            <span class="patient-search-count">{{ filteredPatients.length }} / {{ timelineStation.patients.value.length }}</span>
            <div class="section-head-actions">
              <el-button v-if="canEditEmr" type="primary" size="small" @click="openCreateDialog">新建病历</el-button>
              <el-button size="small" @click="timelineStation.loadPatients()">刷新患者</el-button>
            </div>
          </div>
        </div>
        <div v-if="timelineStation.loadingPatients.value" class="state-text">患者列表加载中…</div>
        <template v-else>
          <el-alert
            v-if="timelineStation.patientsError.value"
            type="error"
            show-icon
            :title="timelineStation.patientsError.value"
            :closable="false"
          />
          <div v-else-if="!timelineStation.patients.value.length" class="empty-hint">当前暂无在管患者</div>
          <div
            v-else-if="patientKeyword.trim() && filteredPatients.length === 0"
            class="empty-hint patient-search-empty"
          >
            <span>未找到匹配的患者</span>
            <el-button size="small" @click="patientKeyword = ''">清空搜索</el-button>
          </div>
          <div v-else class="patient-box-grid">
            <button
              v-for="box in filteredPatients"
              :key="box.patientId"
              type="button"
              class="emr-patient-box"
              :class="{ active: timelineStation.selectedPatientId.value === box.patientId }"
              @click="selectPatientBox(box)"
            >
              <span class="box-head">
                <strong>{{ box.patientName || '患者未命名' }}</strong>
                <span class="box-no">{{ box.inpatientNo }}</span>
              </span>
              <span class="box-line">
                患者编号 {{ box.patientId }} · {{ box.admissionDiagnosisName || '未填写诊断' }}
              </span>
              <span class="box-line">
                病区 {{ box.wardId ? '已分配' : '未分配' }} · 床位 {{ box.bedId ? '已分床' : '未分床' }}
              </span>
              <span class="box-tags">
                <el-tag
                  size="small"
                  :type="box.allergyStatus === 'HAS_ALLERGY' ? 'danger' : box.allergyStatus === 'UNKNOWN' ? 'warning' : 'info'"
                >
                  过敏史：{{ allergyStatusLabel(box.allergyStatus) }}
                </el-tag>
                <el-tag size="small" type="info">病历 {{ box.recordCount }}</el-tag>
              </span>
              <span class="box-latest">
                <span class="box-latest-label">最近病历</span>
                <template v-if="box.latestRecordTitle">
                  {{ box.latestRecordDate || '日期未填写' }} · {{ box.latestRecordTitle }}
                  <span class="box-latest-meta">
                    {{ recordStatusLabel(box.latestRecordStatus) }} · {{ emrCategoryLabel(box.latestRecordEmrCategory) }}
                  </span>
                </template>
                <template v-else>暂未记录病历</template>
              </span>
            </button>
          </div>
        </template>
      </section>

      <section
        v-if="timelineStation.selectedPatient.value"
        class="patient-detail emr-timeline-book"
      >
        <div v-if="timelineStation.timelineLoading.value" class="state-text">时间轴加载中…</div>
        <div v-if="timelineStation.timelineError.value" class="timeline-error">
          <el-alert
            type="error"
            show-icon
            :title="timelineStation.timelineError.value"
            :closable="false"
          />
          <el-button size="small" @click="timelineStation.refreshSelected()">重试</el-button>
        </div>
        <EmrRecordBook
          v-if="timelineStation.selectedPatient.value && bookPages.length"
          ref="bookRef"
          :patient="timelineStation.selectedPatient.value"
          :pages="bookPages"
          :page-index="bookPageIndex"
          :allergy-profile="timelineStation.allergyProfile.value"
          :allergy-loading="timelineStation.allergyLoading.value"
          :allergy-error="timelineStation.allergyError.value"
          :can-open-record="canOpenTimelineRecord"
          :readonly-hint="timelineReadonlyHint"
          :focus-record-id="focusedRecordId"
          :highlight-pending-sign="canSignInpatientEmr"
          :can-create-allergy="canCreateAllergy"
          :can-confirm-allergy="canConfirmAllergy"
          :can-review-allergy="canReviewAllergy"
          :allergy-submitting="allergyStation.submitting.value"
          @update:page-index="bookPageIndex = $event"
          @open-record="openTimelineRecord"
          @retry-allergy="timelineStation.refreshSelected()"
          @confirm-none-known="confirmNoneKnownAllergy"
          @create-allergy="createAllergyInline"
          @confirm-allergy-item="confirmAllergyItem"
        />
      </section>

      <section v-if="editor.store.current" class="emr-editor">
          <div class="card record-card">
            <div class="record-meta">
              <div>
                <strong>{{ editor.store.current.title }}</strong>
                <small>{{ editor.store.current.recordNo }} · {{ emrCategoryLabel(editor.store.current.emrCategory) }}</small>
              </div>
              <el-tag :type="editor.store.current.status === 'SIGNED' ? 'success' : 'warning'">
                {{ recordStatusLabel(editor.store.current.status) }}
              </el-tag>
            </div>
            <div
              v-if="editor.store.current.qcReturnReason?.trim()
                || (!['SIGNED', 'ARCHIVED'].includes(editor.store.current.status) && editor.store.current.qcStatus === 'OVERDUE')
                || editor.unresolvedCount.value > 0
                || (editor.visibility.value?.canSaveDraft && emptySectionTitles.length > 0)"
              class="emr-editor__issues"
            >
              <el-alert
                v-if="(editor.store.current.status === 'RETURNED_QC' || editor.store.current.reviewStage === 'RETURNED_QC') && editor.store.current.qcReturnReason?.trim()"
                class="emr-editor__qc-alert"
                type="error"
                show-icon
                :closable="false"
                :title="`质控退回原因：${editor.store.current.qcReturnReason}`"
              />
              <el-alert
                v-else-if="editor.store.current.qcReturnReason?.trim() && editor.store.current.status !== 'RETURNED_QC' && editor.store.current.reviewStage !== 'RETURNED_QC'"
                class="emr-editor__qc-alert emr-editor__qc-alert--history"
                type="info"
                show-icon
                :closable="false"
                :title="`历史质控退回意见：${editor.store.current.qcReturnReason}（已重新提交）`"
              />
              <el-alert
                v-if="!['SIGNED', 'ARCHIVED'].includes(editor.store.current.status) && editor.store.current.qcStatus === 'OVERDUE'"
                class="emr-editor__issue-item emr-editor__issue-item--warning"
                type="warning"
                show-icon
                :closable="false"
                :title="overdueIssueTitle"
              />
              <el-alert
                v-if="editor.unresolvedCount.value > 0"
                class="emr-editor__issue-item emr-editor__issue-item--error"
                type="error"
                show-icon
                :closable="false"
                :title="`有 ${editor.unresolvedCount.value} 条未解冲突，不能签名，请前往下方「冲突」页签处理`"
              />
              <el-alert
                v-if="editor.visibility.value?.canSaveDraft && emptySectionTitles.length > 0"
                class="emr-editor__issue-item emr-editor__issue-item--warning"
                type="warning"
                show-icon
                :closable="false"
                :title="`待补充章节：${emptySectionTitles.join('、')} 尚未填写，请补充完整`"
              />
            </div>
            <div class="section-list">
              <label v-for="section in editor.store.sections" :key="section.code" class="section-field">
                <span class="section-field-head">
                  <span>{{ emrSectionTitle(section) }}</span>
                  <el-tag
                    v-if="!(section.content || '').trim() && editor.visibility.value?.canSaveDraft"
                    size="small"
                    type="warning"
                  >
                    待补充
                  </el-tag>
                  <el-button
                    v-if="editor.visibility.value?.canSaveDraft && canRemoveSection(section.code)"
                    link
                    size="small"
                    type="danger"
                    @click="removeSupplementSectionByCode(section.code)"
                  >
                    移除
                  </el-button>
                </span>
                <el-input
                  v-model="section.content"
                  type="textarea"
                  :autosize="{ minRows: 2, maxRows: 8 }"
                  :placeholder="sectionPlaceholder(section)"
                />
              </label>
            </div>
            <div
              v-if="editor.visibility.value?.canSaveDraft && availableSupplements.length > 0"
              class="supplement-bar"
            >
              <span class="supplement-bar__label">补充章节</span>
              <div class="supplement-bar__actions">
                <el-button
                  v-for="item in availableSupplements"
                  :key="item.code"
                  size="small"
                  plain
                  @click="addSupplementSection(item.code)"
                >
                  + {{ item.title }}
                </el-button>
              </div>
            </div>
            <el-alert
              v-if="editor.store.errorMessage"
              type="error"
              show-icon
              :closable="false"
              :title="editor.store.errorMessage"
            />
            <div class="action-bar">
              <el-button v-if="editor.visibility.value?.canSaveDraft" @click="editor.saveDraft()">保存草稿</el-button>
              <el-button v-if="editor.visibility.value?.canValidate" @click="editor.validateCurrent()">校验</el-button>
              <el-button v-if="editor.visibility.value?.canSubmitReview" @click="editor.submitReview()">提交审核</el-button>
              <el-button v-if="editor.visibility.value?.canWithdrawReview" @click="editor.withdrawReview()">撤回审签</el-button>
              <el-button v-if="editor.visibility.value?.canAmend" @click="editor.amend('医生修订')">修订</el-button>
              <el-button v-if="editor.visibility.value?.canArchive" @click="openArchive">两段归档</el-button>
              <el-radio-group v-if="editor.visibility.value?.canExport" v-model="exportFormat">
                <el-radio-button value="PDF">PDF</el-radio-button>
                <el-radio-button value="JSON">JSON</el-radio-button>
              </el-radio-group>
              <el-button v-if="editor.visibility.value?.canExport" @click="exportRecord">导出</el-button>
              <span class="action-spacer" />
              <el-button v-if="editor.visibility.value?.canSign" type="primary" @click="editor.sign(attestation)">签名</el-button>
            </div>
          </div>

          <div class="card">
            <el-tabs>
              <el-tab-pane label="版本与差异">
                <el-timeline>
                  <el-timeline-item v-for="item in editor.store.versions" :key="item.versionId" :timestamp="fmtDateTime(item.createdAt)">
                    v{{ item.versionNo }} {{ labelOf(item.versionStatus) }} {{ labelOf(item.source) }}
                  </el-timeline-item>
                </el-timeline>
                <div class="diff-row">
                  <el-input-number v-model="fromVersion" :min="1" />
                  <el-input-number v-model="toVersion" :min="1" />
                  <el-button @click="editor.loadDiff(fromVersion, toVersion)">对比</el-button>
                </div>
                <el-table v-if="editor.store.diff" :data="editor.store.diff.changes">
                  <el-table-column label="章节"><template #default="{ row }">{{ emrSectionLabel(row.sectionCode) }}</template></el-table-column>
                  <el-table-column label="字段"><template #default="{ row }">{{ labelOf(row.fieldCode) }}</template></el-table-column>
                  <el-table-column label="变更"><template #default="{ row }">{{ labelOf(row.changeType) }}</template></el-table-column>
                </el-table>
              </el-tab-pane>
              <el-tab-pane label="证据">
                <el-alert
                  v-if="degraded"
                  type="warning"
                  show-icon
                  title="证据不足或已降级：知识库推理证据缺少锁定版本，或存在未命中/冲突证据，不能把缺失当成无异常。"
                />
                <el-table :data="editor.store.evidence">
                  <el-table-column label="章节" width="120"><template #default="{ row }">{{ emrSectionLabel(row.sectionCode) }}</template></el-table-column>
                  <el-table-column label="证据来源" width="130"><template #default="{ row }">{{ labelOf(row.sourceType) }}</template></el-table-column>
                  <el-table-column label="支持状态" width="130"><template #default="{ row }">{{ labelOf(row.supportStatus) }}</template></el-table-column>
                  <el-table-column label="来源/版本" width="140">
                    <template #default="{ row }">
                      <el-tag :type="evidenceVersionTag(row).tone">{{ evidenceVersionTag(row).label }}</el-tag>
                    </template>
                  </el-table-column>
                  <el-table-column prop="excerpt" label="摘录" />
                </el-table>
              </el-tab-pane>
              <el-tab-pane label="冲突">
                <el-empty v-if="!editor.store.conflicts.length" description="暂无冲突" :image-size="56" />
                <div v-for="item in editor.store.conflicts" :key="item.conflictId" class="conflict">
                  <p>{{ emrSectionLabel(item.sectionCode) }}：{{ item.wrongText }}</p>
                  <p>依据 {{ item.actualFact }}，建议 {{ item.suggestedFix }}</p>
                  <el-button v-if="!item.resolved" @click="editor.resolveConflict(item.conflictId, true)">采纳建议并解决</el-button>
                  <el-button v-if="!item.resolved" @click="rejectConflictWithReason(item.conflictId)">不采纳并填理由</el-button>
                  <el-tag v-else>已解决</el-tag>
                </div>
              </el-tab-pane>
            </el-tabs>
          </div>
      </section>
    </div>
</template>
