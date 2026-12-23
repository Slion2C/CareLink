<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import AppShell from '@/components/AppShell.vue'
import AiAssistantDrawer from '@/components/AiAssistantDrawer.vue'
import { archiveTokenAligned, evidenceDegraded, templatesForConsultationTrack, useEmrEditor } from '@/composables/useEmrEditor'
import {
  useEmrPatientTimeline,
  type EmrPatientBox,
  type EmrTimelineItem,
} from '@/composables/useEmrPatientTimeline'
import {
  allergyStatusLabel,
  emrCategoryLabel,
  recordStatusLabel,
} from '@/components/emr/emrPatientTimeline'
import { safeMessage } from '@/composables/clinicalAsync'
import { useRolePermissions } from '@/composables/useRolePermissions'
import { useAiAssistantStore } from '@/stores/aiAssistant'
import { useAuthStore } from '@/stores/auth'

const { canEditEmr, canUseAiAssistant } = useRolePermissions()
const auth = useAuthStore()
const lockedTrack = computed(() => auth.isOutpatientWorkspace
  ? 'OUTPATIENT'
  : auth.isInpatientWorkspace
    ? 'INPATIENT'
    : null)
const pageTitle = computed(() => {
  if (auth.isOutpatientWorkspace) return '门诊电子病历'
  if (auth.isInpatientWorkspace) return '住院电子病历'
  return '电子病历'
})
const editor = useEmrEditor()
const timelineStation = useEmrPatientTimeline()
const assistant = useAiAssistantStore()
const templateId = ref('')
const title = ref('')
const recordDate = ref(new Date().toISOString().slice(0, 10))
const patientId = ref('')
const archiveOpen = ref(false)
const exportFormat = ref<'PDF' | 'JSON'>('PDF')
const attestation = ref('已阅读并确认病历内容')
const fromVersion = ref(1)
const toVersion = ref(1)
const degraded = computed(() => evidenceDegraded(editor.store.evidence))
const visibleTemplates = computed(() => templatesForConsultationTrack(editor.templates.value, editor.store.category))
const archiveReady = computed(() => archiveTokenAligned(
  editor.boundArchiveType.value,
  editor.archiveType.value,
  editor.confirmationId.value,
))

onMounted(async () => {
  try {
    await editor.loadTemplates()
  } catch (error) {
    safeMessage('error', error instanceof Error ? error.message : '病历加载失败')
  }
  if (editor.store.encounterId || editor.store.registrationId) {
    try {
      await editor.loadRecords()
    } catch (error) {
      safeMessage('error', error instanceof Error ? error.message : '病历加载失败')
    }
  }
  try {
    await timelineStation.loadPatients()
  } catch {
    // 患者盒子加载失败仅记录 timelineStation.patientsError，不阻断既有病历加载
  }
})

async function selectPatientBox(box: EmrPatientBox) {
  if (lockedTrack.value !== 'OUTPATIENT') {
    const track = lockedTrack.value ?? 'INPATIENT'
    const changed = editor.store.encounterId !== box.encounterId || editor.store.category !== track
    if (changed) {
      editor.invalidateLoads()
    }
    editor.store.adoptTrack(lockedTrack.value ?? 'INPATIENT')
    if (changed) {
      editor.store.resetDetail()
    }
    editor.store.encounterId = box.encounterId
  }
  await timelineStation.selectPatient(box)
}

function timelineRecordTrack(item: EmrTimelineItem): 'INPATIENT' | 'OUTPATIENT' {
  return item.record.emrCategory === 'OUTPATIENT' ? 'OUTPATIENT' : 'INPATIENT'
}

function timelineSameTrack(item: EmrTimelineItem): boolean {
  return timelineRecordTrack(item) === (lockedTrack.value ?? editor.store.category)
}

function canOpenTimelineRecord(item: EmrTimelineItem): boolean {
  return Boolean(canEditEmr.value) && timelineSameTrack(item)
}

async function openTimelineRecord(item: EmrTimelineItem) {
  const recordTrack = timelineRecordTrack(item)
  const workstationTrack = lockedTrack.value ?? editor.store.category
  if (recordTrack !== workstationTrack) {
    safeMessage(
      'warning',
      recordTrack === 'OUTPATIENT' ? '门诊病历请在门诊工作站编辑' : '住院病历请在住院工作站编辑',
    )
    return
  }
  if (!canEditEmr.value) {
    safeMessage('warning', '当前角色无病历编辑权限')
    return
  }
  if (recordTrack === 'INPATIENT' && item.record.encounterId) {
    editor.store.adoptTrack('INPATIENT')
    editor.store.encounterId = item.record.encounterId
  } else if (recordTrack === 'OUTPATIENT' && item.record.registrationId) {
    editor.store.adoptTrack('OUTPATIENT')
    editor.store.registrationId = item.record.registrationId
  }
  try {
    await editor.openRecord(item.record.recordId)
  } catch (error) {
    safeMessage('error', error instanceof Error ? error.message : '打开病历失败')
  }
}

function switchCategory(value: string | number | boolean | undefined) {
  const next = lockedTrack.value ?? (value === 'OUTPATIENT' ? 'OUTPATIENT' : 'INPATIENT')
  editor.invalidateLoads()
  editor.store.setCategory(next)
  const selected = visibleTemplates.value.find((item) => item.templateId === templateId.value)
  if (!selected) {
    templateId.value = visibleTemplates.value[0]?.templateId ?? ''
  }
}

async function createRecord() {
  const template = visibleTemplates.value.find((item) => item.templateId === templateId.value)
  if (!template || !title.value.trim()) {
    safeMessage('warning', '请选择模板并填写标题')
    return
  }
  if (editor.store.category === 'OUTPATIENT' && !patientId.value.trim()) {
    safeMessage('warning', '门诊病历需要患者编号')
    return
  }
  try {
    await editor.createRecord({
      templateId: template.templateId,
      recordType: template.recordType,
      title: title.value.trim(),
      recordDate: recordDate.value,
      creationSource: 'MANUAL',
      patientId: patientId.value.trim(),
    })
  } catch (error) {
    safeMessage('error', error instanceof Error ? error.message : '新建病历失败')
  }
}

async function openArchive() {
  archiveOpen.value = true
  try {
    await editor.selectArchiveType('PDF')
  } catch (error) {
    safeMessage('error', error instanceof Error ? error.message : '获取归档确认令牌失败')
  }
}

async function onArchiveType(value: string | number | boolean | undefined) {
  try {
    await editor.selectArchiveType(value === 'JSON' ? 'JSON' : 'PDF')
  } catch (error) {
    safeMessage('error', error instanceof Error ? error.message : '获取归档确认令牌失败')
  }
}

async function confirmArchive() {
  try {
    const ok = await editor.confirmArchive()
    if (ok) {
      archiveOpen.value = false
    }
  } catch (error) {
    safeMessage('error', error instanceof Error ? error.message : '归档失败')
  }
}

async function exportRecord() {
  try {
    await editor.exportCurrent(exportFormat.value)
  } catch (error) {
    safeMessage('error', error instanceof Error ? error.message : '导出失败')
  }
}
</script>

<template>
  <AppShell :title="pageTitle">
    <div class="emr-page">
      <header class="emr-header">
        <div class="emr-header-main">
          <span class="eyebrow">{{ editor.store.category === 'OUTPATIENT' ? 'OUTPATIENT EMR' : 'INPATIENT EMR' }}</span>
          <h2>{{ pageTitle }}</h2>
          <p v-if="editor.store.current">
            {{ editor.store.current.title }} · {{ editor.store.current.recordNo }}
          </p>
          <p v-else>从左侧选择一份病历，或新建病历开始书写。</p>
        </div>
        <div class="emr-header-actions">
          <el-radio-group v-if="!lockedTrack" :model-value="editor.store.category" @change="switchCategory">
            <el-radio-button value="INPATIENT">住院</el-radio-button>
            <el-radio-button value="OUTPATIENT">门诊</el-radio-button>
          </el-radio-group>
          <el-input
            v-if="editor.store.category === 'INPATIENT'"
            v-model="editor.store.encounterId"
            class="emr-search"
            placeholder="住院编号"
          />
          <el-input v-else v-model="editor.store.registrationId" class="emr-search" placeholder="挂号单号" />
          <el-button type="primary" plain @click="editor.loadRecords()">加载病历</el-button>
          <template v-if="!auth.isOutpatientWorkspace">
            <el-button v-if="canUseAiAssistant" @click="assistant.open = true">AI 助手</el-button>
          </template>
        </div>
      </header>

      <el-alert v-if="editor.store.errorMessage" type="error" show-icon :title="editor.store.errorMessage" />

      <section class="card patient-boxes">
        <div class="section-head">
          <h3>患者病历 <span class="count">{{ timelineStation.patients.value.length }}</span></h3>
          <el-button size="small" @click="timelineStation.loadPatients()">刷新患者</el-button>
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
          <div v-else class="patient-box-grid">
            <button
              v-for="box in timelineStation.patients.value"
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
                病区 {{ box.wardId || '未分配' }} · 床位 {{ box.bedId || '未分床' }}
              </span>
              <span class="box-tags">
                <el-tag
                  size="small"
                  :type="box.allergyStatus === 'HAS_ALLERGY' ? 'danger' : box.allergyStatus === 'UNKNOWN' ? 'warning' : 'info'"
                >
                  {{ allergyStatusLabel(box.allergyStatus) }}
                </el-tag>
                <el-tag size="small" type="info">病历 {{ box.recordCount }}</el-tag>
              </span>
              <span class="box-latest">
                <template v-if="box.latestRecordTitle">
                  {{ box.latestRecordDate || '日期未填写' }} · {{ box.latestRecordTitle }}
                  <span class="box-latest-meta">
                    {{ recordStatusLabel(box.latestRecordStatus) }} · {{ emrCategoryLabel(box.latestRecordEmrCategory) }}
                  </span>
                </template>
                <template v-else>暂无病历</template>
              </span>
            </button>
          </div>
        </template>
      </section>

      <section v-if="timelineStation.selectedPatient.value" class="patient-detail">
        <div class="patient-detail-grid">
          <div class="card patient-summary-card">
            <div class="section-head">
              <h3>当前患者</h3>
              <span class="count">{{ timelineStation.selectedPatient.value.patientName || '患者未命名' }}</span>
            </div>
            <div class="patient-summary-grid">
              <span>住院号：{{ timelineStation.selectedPatient.value.inpatientNo }}</span>
              <span>患者编号：{{ timelineStation.selectedPatient.value.patientId }}</span>
              <span>诊断：{{ timelineStation.selectedPatient.value.admissionDiagnosisName || '未填写诊断' }}</span>
              <span>病区：{{ timelineStation.selectedPatient.value.wardId || '未分配' }} · 床位：{{ timelineStation.selectedPatient.value.bedId || '未分床' }}</span>
              <span>状态：{{ timelineStation.selectedPatient.value.status }}</span>
              <span>入院时间：{{ timelineStation.selectedPatient.value.admissionTime || '未记录' }}</span>
            </div>
          </div>

          <div class="card allergy-panel">
            <div class="section-head">
              <h3>过敏史</h3>
              <el-button size="small" @click="timelineStation.refreshSelected()">刷新</el-button>
            </div>
            <div v-if="timelineStation.allergyLoading.value" class="state-text">过敏史加载中…</div>
            <template v-else>
              <el-alert
                v-if="timelineStation.allergyError.value"
                type="warning"
                show-icon
                :title="timelineStation.allergyError.value"
                :closable="false"
              />
              <div v-if="timelineStation.allergyError.value" class="retry-row">
                <el-button size="small" @click="timelineStation.refreshSelected()">重试</el-button>
              </div>
              <template v-if="timelineStation.allergyProfile.value">
                <div
                  class="allergy-status"
                  :class="`is-${(timelineStation.allergyProfile.value.allergyStatus || 'unknown').toLowerCase()}`"
                >
                  {{ allergyStatusLabel(timelineStation.allergyProfile.value.allergyStatus) }}
                </div>
                <ul v-if="timelineStation.allergyProfile.value.items.length" class="allergy-items">
                  <li v-for="allergy in timelineStation.allergyProfile.value.items" :key="allergy.allergyId">
                    <strong>{{ allergy.allergenName }}</strong>
                    <span>{{ allergy.allergyType }} · {{ allergy.severity }} · {{ allergy.status }}</span>
                    <span>反应：{{ allergy.reaction || '未记录' }}</span>
                  </li>
                </ul>
                <p
                  v-else-if="timelineStation.allergyProfile.value.allergyStatus === 'NONE_KNOWN'"
                  class="empty-hint"
                >
                  未记录已知过敏
                </p>
                <p
                  v-else-if="timelineStation.allergyProfile.value.allergyStatus === 'UNKNOWN'"
                  class="empty-hint warning-text"
                >
                  过敏史未核实，禁止默认视为无过敏
                </p>
                <p v-else class="empty-hint">暂未记录过敏条目</p>
              </template>
              <p v-else class="empty-hint">过敏史未获取</p>
            </template>
          </div>
        </div>

        <div class="card timeline-card">
          <div class="section-head">
            <h3>病历时间轴 · 最近优先 <span class="count">{{ timelineStation.timeline.value.length }}</span></h3>
            <el-button size="small" @click="timelineStation.refreshSelected()">刷新时间轴</el-button>
          </div>
          <div v-if="timelineStation.timelineLoading.value" class="state-text">时间轴加载中…</div>
          <template v-else>
            <div v-if="timelineStation.timelineError.value" class="timeline-error">
              <el-alert
                type="error"
                show-icon
                :title="timelineStation.timelineError.value"
                :closable="false"
              />
              <el-button size="small" @click="timelineStation.refreshSelected()">重试</el-button>
            </div>
            <div v-else-if="timelineStation.timeline.value.length === 0" class="empty-hint">该患者暂无病历记录</div>
            <div v-else class="emr-timeline">
              <article
                v-for="(item, index) in timelineStation.timeline.value"
                :key="item.record.recordId"
                class="timeline-item"
                :class="{ latest: index === 0 }"
              >
                <div class="timeline-meta">
                  <span class="timeline-date">{{ item.record.recordDate || '日期未填写' }}</span>
                  <el-tag size="small" :type="item.record.emrCategory === 'INPATIENT' ? 'primary' : 'info'">
                    {{ emrCategoryLabel(item.record.emrCategory) }}
                  </el-tag>
                  <el-tag size="small" :type="item.record.status === 'SIGNED' ? 'success' : 'warning'">
                    {{ recordStatusLabel(item.record.status) }}
                  </el-tag>
                  <el-tag v-if="index === 0" size="small" type="success" effect="dark">最近</el-tag>
                </div>
                <div class="timeline-head">
                  <strong class="timeline-title">{{ item.record.title }}</strong>
                  <div class="timeline-actions">
                    <el-button
                      size="small"
                      :disabled="!canOpenTimelineRecord(item)"
                      @click="openTimelineRecord(item)"
                    >
                      打开病历/编辑
                    </el-button>
                    <span v-if="!timelineSameTrack(item)" class="timeline-readonly-hint">
                      {{ item.record.emrCategory === 'OUTPATIENT' ? '门诊病历请在门诊工作站编辑' : '住院病历请在住院工作站编辑' }}
                    </span>
                  </div>
                </div>
                <p class="timeline-doc-meta">
                  文书类型 {{ item.record.recordType || '未填写' }} · 科室 {{ item.record.departmentId || '未填写' }} ·
                  医生 {{ item.record.authorDoctorId || '未填写' }} · 版本 v{{ item.latestVersionNo }}
                </p>
                <div v-if="item.sections.length" class="timeline-sections">
                  <div v-for="section in item.sections" :key="section.code" class="timeline-section">
                    <span class="timeline-section-title">{{ section.title }}</span>
                    <p class="timeline-section-content">{{ section.content }}</p>
                  </div>
                </div>
                <p v-else class="empty-hint">暂无章节内容</p>
              </article>
            </div>
          </template>
        </div>
      </section>

      <div class="layout">
        <aside class="emr-side">
          <section class="card">
            <h3>新建病历</h3>
            <el-form label-position="top">
              <el-form-item label="模板">
                <el-select v-model="templateId" placeholder="请选择模板">
                  <el-option v-for="item in visibleTemplates" :key="item.templateId" :label="item.name" :value="item.templateId" />
                </el-select>
              </el-form-item>
              <el-form-item label="标题"><el-input v-model="title" placeholder="病历标题" /></el-form-item>
              <el-form-item label="日期"><el-input v-model="recordDate" /></el-form-item>
              <el-form-item v-if="editor.store.category === 'OUTPATIENT'" label="患者">
                <el-input v-model="patientId" placeholder="患者编号" />
              </el-form-item>
              <el-button v-if="canEditEmr" type="primary" class="full-btn" @click="createRecord">新建病历</el-button>
            </el-form>
          </section>

          <section class="card">
            <h3>病历列表 <span class="count">{{ editor.store.records.length }}</span></h3>
            <el-empty v-if="!editor.store.records.length" description="暂无病历" :image-size="56" />
            <button
              v-for="item in editor.store.records"
              :key="item.recordId"
              type="button"
              class="record-item"
              :class="{ active: editor.store.current?.recordId === item.recordId }"
              @click="editor.openRecord(item.recordId)"
            >
              <span class="record-title">{{ item.title }}</span>
              <el-tag size="small" :type="item.status === 'SIGNED' ? 'success' : 'info'">{{ item.status }}</el-tag>
            </button>
          </section>
        </aside>

        <section v-if="editor.store.current" class="emr-main">
          <div class="card record-card">
            <div class="record-meta">
              <div>
                <strong>{{ editor.store.current.title }}</strong>
                <small>{{ editor.store.current.recordNo }} · {{ editor.store.current.emrCategory }}</small>
              </div>
              <el-tag :type="editor.store.current.status === 'SIGNED' ? 'success' : 'warning'">
                {{ editor.store.current.status }}
              </el-tag>
            </div>
            <el-alert
              v-if="editor.unresolvedCount.value > 0"
              type="error"
              show-icon
              :title="`有 ${editor.unresolvedCount.value} 条未解冲突，不能签名`"
            />
            <div class="section-list">
              <label v-for="section in editor.store.sections" :key="section.code" class="section-field">
                <span>{{ section.title }}</span>
                <el-input
                  v-model="section.content"
                  type="textarea"
                  :autosize="{ minRows: 2, maxRows: 8 }"
                  :placeholder="section.title"
                />
              </label>
            </div>
            <div class="action-bar">
              <el-button v-if="editor.visibility.value?.canSaveDraft" @click="editor.saveDraft()">保存草稿</el-button>
              <el-button v-if="editor.visibility.value?.canValidate" @click="editor.validateCurrent()">校验</el-button>
              <el-button v-if="editor.visibility.value?.canSubmitReview" @click="editor.submitReview()">提交审核</el-button>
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
                  <el-timeline-item v-for="item in editor.store.versions" :key="item.versionId" :timestamp="item.createdAt">
                    v{{ item.versionNo }} {{ item.versionStatus }} {{ item.source }}
                  </el-timeline-item>
                </el-timeline>
                <div class="diff-row">
                  <el-input-number v-model="fromVersion" :min="1" />
                  <el-input-number v-model="toVersion" :min="1" />
                  <el-button @click="editor.loadDiff(fromVersion, toVersion)">对比</el-button>
                </div>
                <el-table v-if="editor.store.diff" :data="editor.store.diff.changes">
                  <el-table-column prop="sectionCode" label="章节" />
                  <el-table-column prop="fieldCode" label="字段" />
                  <el-table-column prop="changeType" label="变更" />
                </el-table>
              </el-tab-pane>
              <el-tab-pane label="证据">
                <el-alert v-if="degraded" type="warning" show-icon title="证据不足或已降级：缺少锁定的 ragDocVersion，或 supportStatus 为未命中/冲突。不能把缺失当成无异常。" />
                <el-table :data="editor.store.evidence">
                  <el-table-column prop="sectionCode" label="章节" />
                  <el-table-column prop="supportStatus" label="支持状态" />
                  <el-table-column label="锁定版本">
                    <template #default="{ row }">
                      <el-tag type="success">{{ row.ragDocVersion || '未锁定' }}</el-tag>
                    </template>
                  </el-table-column>
                  <el-table-column prop="excerpt" label="摘录" />
                </el-table>
              </el-tab-pane>
              <el-tab-pane label="冲突">
                <el-empty v-if="!editor.store.conflicts.length" description="暂无冲突" :image-size="56" />
                <div v-for="item in editor.store.conflicts" :key="item.conflictId" class="conflict">
                  <p>{{ item.sectionCode }}：{{ item.wrongText }}</p>
                  <p>依据 {{ item.actualFact }}，建议 {{ item.suggestedFix }}</p>
                  <el-button v-if="!item.resolved" @click="editor.resolveConflict(item.conflictId, true)">采纳建议并解决</el-button>
                  <el-tag v-else>已解决</el-tag>
                </div>
              </el-tab-pane>
            </el-tabs>
          </div>
        </section>

        <section v-else class="emr-main">
          <div class="card empty-card">
            <el-empty description="尚未打开病历" :image-size="72" />
          </div>
        </section>
      </div>
    </div>

    <el-dialog v-model="archiveOpen" title="确认归档">
      <p>确认令牌 {{ editor.confirmationId.value || '尚未获取' }}</p>
      <p>工具调用 {{ editor.toolCallId.value || '尚未获取' }}</p>
      <el-radio-group :model-value="editor.archiveType.value" @change="onArchiveType">
        <el-radio value="PDF">PDF</el-radio>
        <el-radio value="JSON">JSON</el-radio>
      </el-radio-group>
      <template #footer>
        <el-button @click="archiveOpen = false">取消</el-button>
        <el-button type="primary" :disabled="!archiveReady" @click="confirmArchive">确认归档</el-button>
      </template>
    </el-dialog>
    <AiAssistantDrawer v-if="!auth.isOutpatientWorkspace" @refreshed="editor.loadRecords()" />
  </AppShell>
</template>

<style scoped>
.emr-page { display: grid; gap: 14px; }
.emr-header {
  display: flex; align-items: flex-end; justify-content: space-between; gap: 16px; flex-wrap: wrap;
  padding: 16px 18px; border: 1px solid var(--border); border-radius: var(--radius-md);
  background: var(--surface); box-shadow: var(--shadow-sm);
}
.eyebrow { color: var(--accent); font: 600 10px/1.2 var(--font-mono); letter-spacing: .08em; }
.emr-header h2 { margin: 4px 0 2px; font-size: 20px; }
.emr-header p { margin: 0; color: var(--muted); font-size: 12px; }
.emr-header-actions { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.emr-search { width: 180px; }
.layout { display: grid; grid-template-columns: 300px minmax(0, 1fr); gap: 14px; align-items: start; }
.emr-side, .emr-main { display: grid; gap: 14px; min-width: 0; }
.card {
  padding: 16px; border: 1px solid var(--border); border-radius: var(--radius-md);
  background: var(--surface); box-shadow: var(--shadow-sm);
}
.card h3 { margin: 0 0 12px; font-size: 13px; }
.card h3 .count { color: var(--muted); font-weight: 400; }
.full-btn { width: 100%; }
.record-item {
  display: flex; align-items: center; justify-content: space-between; gap: 8px; width: 100%;
  padding: 10px 12px; margin-bottom: 8px; text-align: left; cursor: pointer;
  border: 1px solid var(--border); border-radius: 10px; background: var(--bg); color: var(--fg);
}
.record-item.active { border-color: var(--accent); background: var(--accent-soft); }
.record-title { font-size: 13px; font-weight: 600; }
.record-meta { display: flex; align-items: flex-start; justify-content: space-between; gap: 12px; margin-bottom: 14px; }
.record-meta strong { display: block; font-size: 16px; }
.record-meta small { color: var(--muted); font-size: 11px; }
.section-list { display: grid; gap: 14px; margin-top: 12px; }
.section-field { display: grid; gap: 6px; }
.section-field > span {
  color: var(--accent); font-size: 12px; font-weight: 700;
  padding-left: 8px; border-left: 3px solid var(--accent);
}
.action-bar {
  display: flex; align-items: center; gap: 8px; flex-wrap: wrap;
  margin-top: 16px; padding-top: 14px; border-top: 1px solid var(--border);
}
.action-spacer { flex: 1; }
.diff-row { display: flex; gap: 8px; align-items: center; margin: 10px 0; flex-wrap: wrap; }
.conflict { margin-bottom: 12px; padding: 12px; border: 1px solid var(--border); border-radius: 10px; }
.empty-card { min-height: 320px; display: grid; place-items: center; }
.section-head { display: flex; align-items: center; justify-content: space-between; gap: 10px; margin-bottom: 12px; }
.section-head h3 { margin: 0; }
.state-text, .empty-hint { margin: 0; color: var(--muted); font-size: 12px; padding: 12px 0; }
.warning-text { color: var(--warning); }
.retry-row { display: flex; justify-content: flex-end; margin: 6px 0; }
.patient-box-grid {
  display: grid; grid-template-columns: repeat(auto-fill, minmax(220px, 1fr)); gap: 10px;
}
.emr-patient-box {
  display: grid; gap: 6px; padding: 12px; text-align: left; cursor: pointer;
  border: 1px solid var(--border); border-radius: 10px; background: var(--bg); color: var(--fg);
  transition: border-color .15s ease, background .15s ease;
}
.emr-patient-box:hover { border-color: var(--accent); }
.emr-patient-box.active { border-color: var(--accent); background: var(--accent-soft); }
.box-head { display: flex; align-items: baseline; justify-content: space-between; gap: 8px; }
.box-head strong { font-size: 13px; }
.box-no { color: var(--muted); font: 600 10px/1.2 var(--font-mono); }
.box-line { color: var(--muted); font-size: 11px; line-height: 1.5; }
.box-tags { display: flex; flex-wrap: wrap; gap: 6px; }
.box-latest {
  display: grid; gap: 3px; padding-top: 6px; border-top: 1px dashed var(--border);
  color: var(--fg); font-size: 11px; line-height: 1.5;
}
.box-latest-meta { color: var(--muted); }
.patient-detail { display: grid; gap: 14px; }
.patient-detail-grid { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); gap: 14px; }
.patient-summary-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 8px 14px; color: var(--fg); font-size: 12px; line-height: 1.6; }
.allergy-status {
  display: inline-flex; align-items: center; padding: 4px 10px; border-radius: 999px;
  background: var(--fg-soft); color: var(--fg); font-size: 12px; font-weight: 600;
}
.allergy-status.is-has_allergy { background: color-mix(in oklch, var(--danger, #dc2626) 12%, transparent); color: var(--danger, #dc2626); }
.allergy-status.is-unknown { background: var(--warning-soft); color: var(--warning); }
.allergy-items { display: grid; gap: 8px; margin: 10px 0 0; padding: 0; list-style: none; }
.allergy-items li {
  display: grid; gap: 2px; padding: 8px 10px; border: 1px solid var(--border);
  border-radius: 8px; background: var(--bg); font-size: 12px;
}
.allergy-items li span { color: var(--muted); font-size: 11px; }
.timeline-card .section-head { margin-bottom: 8px; }
.timeline-error { display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap; }
.emr-timeline { display: grid; gap: 12px; margin-top: 10px; }
.timeline-item {
  display: grid; gap: 8px; padding: 12px 14px; border: 1px solid var(--border);
  border-left: 3px solid var(--border); border-radius: 10px; background: var(--bg);
}
.timeline-item.latest { border-left-color: var(--accent); background: var(--accent-light); }
.timeline-meta { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; }
.timeline-date { color: var(--muted); font: 600 11px/1.2 var(--font-mono); }
.timeline-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 10px; flex-wrap: wrap; }
.timeline-title { color: var(--fg); font-size: 14px; }
.timeline-actions { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.timeline-readonly-hint { color: var(--muted); font-size: 11px; }
.timeline-doc-meta { margin: 0; color: var(--muted); font-size: 11px; line-height: 1.5; }
.timeline-sections { display: grid; gap: 8px; margin-top: 2px; }
.timeline-section { display: grid; gap: 4px; }
.timeline-section-title { color: var(--accent); font-size: 12px; font-weight: 700; }
.timeline-section-content {
  margin: 0; color: var(--fg); font-size: 12px; line-height: 1.65;
  white-space: pre-wrap; word-break: break-word;
}
@media (max-width: 960px) {
  .layout { grid-template-columns: 1fr; }
  .patient-detail-grid { grid-template-columns: 1fr; }
  .patient-summary-grid { grid-template-columns: 1fr; }
}
</style>
