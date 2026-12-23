<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import AppShell from '@/components/AppShell.vue'
import AiAssistantDrawer from '@/components/AiAssistantDrawer.vue'
import { archiveTokenAligned, evidenceDegraded, templatesForConsultationTrack, useEmrEditor } from '@/composables/useEmrEditor'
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
    await editor.ensureEncounterContext()
    if (editor.store.encounterId || editor.store.registrationId) {
      await editor.loadRecords()
    }
  } catch (error) {
    safeMessage('error', error instanceof Error ? error.message : '病历加载失败')
  }
})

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
@media (max-width: 960px) { .layout { grid-template-columns: 1fr; } }
</style>
