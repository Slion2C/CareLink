<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import dayjs from 'dayjs'
import { ElMessage } from 'element-plus'
import { useCareAssessment } from '@/composables/useCareAssessment'
import {
  CARE_STAGE_OPTIONS,
  activeCareLevels,
  assessmentEffectiveLabel,
  buildAssessmentBody,
  currentAssessmentSummary,
  isPendingAssessment,
  pendingAssessmentSummary,
  defaultAssessmentForm,
  sortAssessmentHistory,
  validateAssessmentForm,
  type AssessmentForm,
} from '@/components/nursing/careAssessment'
import ServiceRecommendationDrawer from '@/components/nursing/ServiceRecommendationDrawer.vue'
import { careStageLabel, fmtDateTime } from '@/utils/labels'

const props = defineProps<{ wardId: string }>()
const emit = defineEmits<{ tasksCreated: [count: number] }>()

const care = useCareAssessment()
const overviewLoadFailed = ref(false)

const selectedPatient = computed(() =>
  care.patients.value.find((item) => item.encounterId === care.selectedEncounterId.value) ?? null,
)
const levelOptions = computed(() => activeCareLevels(care.careLevels.value))
const history = computed(() => sortAssessmentHistory(care.overview.value?.history ?? []))
const pendingSummary = computed(() => pendingAssessmentSummary(care.overview.value))
const currentAssessmentId = computed(() => care.overview.value?.current?.id ?? '')
const suggestedSummary = computed(() => {
  const overview = care.overview.value
  if (!overview || (!overview.suggestedStage && !overview.suggestedCareLevelId)) return ''
  const levelName = levelOptions.value.find(
    (level) => level.careLevelId === overview.suggestedCareLevelId,
  )?.levelName
  const parts = [levelName, overview.suggestedStage ? careStageLabel(overview.suggestedStage) : '']
    .filter(Boolean)
  return parts.length ? `系统建议：${parts.join(' · ')}` : ''
})

watch(
  () => props.wardId,
  async (wardId) => {
    if (!wardId) return
    try {
      await Promise.all([care.loadPatients(wardId), care.loadCareLevels()])
      await refreshOverviewQuietly()
    } catch {
      ElMessage.error(care.errorMessage.value || '在院患者加载失败')
    }
  },
  { immediate: true },
)

async function refreshOverviewQuietly() {
  const encounterId = care.selectedEncounterId.value
  overviewLoadFailed.value = false
  if (!encounterId) return
  try {
    await care.loadOverview(encounterId)
  } catch {
    overviewLoadFailed.value = true
  }
}

async function onPatientChange(encounterId: string) {
  care.selectPatient(encounterId)
  await refreshOverviewQuietly()
}

function patientLabel(patient: (typeof care.patients.value)[number]): string {
  const diagnosis = patient.admissionDiagnosisName?.trim()
  return diagnosis ? `${patient.inpatientNo} · ${diagnosis}` : patient.inpatientNo
}

// ---- 护理评估弹窗 ----
const assessOpen = ref(false)
const assessLoading = ref(false)
const assessError = ref('')
const form = reactive<AssessmentForm>({
  careLevelId: '',
  stage: 'EARLY',
  basis: '',
  effectiveDate: dayjs().format('YYYY-MM-DD'),
})

const formPendingEffective = computed(
  () => Boolean(form.effectiveDate) && form.effectiveDate > dayjs().format('YYYY-MM-DD'),
)

function applyFormDefaults() {
  Object.assign(
    form,
    defaultAssessmentForm(care.overview.value, care.careLevels.value, dayjs().format('YYYY-MM-DD')),
  )
}

async function openAssessment() {
  const encounterId = care.selectedEncounterId.value
  if (!encounterId) {
    ElMessage.warning('请先选择患者')
    return
  }
  assessOpen.value = true
  assessLoading.value = true
  assessError.value = ''
  try {
    await Promise.all([care.loadCareLevels(), care.loadOverview(encounterId)])
    overviewLoadFailed.value = false
    applyFormDefaults()
  } catch {
    assessError.value = care.errorMessage.value || '护理评估信息加载失败'
  } finally {
    assessLoading.value = false
  }
}

async function submitAssessment() {
  const encounterId = care.selectedEncounterId.value
  if (!encounterId) return
  const invalid = validateAssessmentForm(form)
  if (invalid) {
    ElMessage.warning(invalid)
    return
  }
  assessError.value = ''
  try {
    await care.submitAssessment(encounterId, buildAssessmentBody(form))
    overviewLoadFailed.value = false
    applyFormDefaults()
    ElMessage.success('护理评估已保存')
  } catch {
    assessError.value = care.errorMessage.value || '护理评估保存失败'
    ElMessage.error(assessError.value)
  }
}

// ---- 服务推荐抽屉（与医生医嘱页共享组件） ----
const recommendOpen = ref(false)

function openRecommendation() {
  if (!care.selectedEncounterId.value) {
    ElMessage.warning('请先选择患者')
    return
  }
  recommendOpen.value = true
}
</script>

<template>
  <section class="care-panel">
    <div class="care-panel__head">
      <div>
        <h3>护理评估与服务推荐</h3>
        <p v-if="selectedPatient" class="care-panel__summary">
          <template v-if="overviewLoadFailed">评估信息加载失败，可点击「护理评估」重试</template>
          <template v-else>
            当前：{{ currentAssessmentSummary(care.overview.value) }}
            <span v-if="pendingSummary" class="care-panel__pending">{{ pendingSummary }}</span>
            <span v-if="suggestedSummary" class="care-panel__suggested">{{ suggestedSummary }}</span>
          </template>
        </p>
        <p v-else class="care-panel__summary">当前病区暂无在院患者</p>
      </div>
      <div class="care-panel__actions">
        <el-select
          :model-value="care.selectedEncounterId.value"
          placeholder="选择在院患者"
          style="width: 260px"
          :loading="care.loading.value"
          @change="onPatientChange"
        >
          <el-option
            v-if="care.selectedEncounterId.value && !selectedPatient"
            label="请选择在院患者"
            :value="care.selectedEncounterId.value"
            disabled
          />
          <el-option
            v-for="patient in care.patients.value"
            :key="patient.encounterId"
            :label="patientLabel(patient)"
            :value="patient.encounterId"
          />
        </el-select>
        <el-button :disabled="!selectedPatient" @click="openAssessment">护理评估</el-button>
        <el-button type="primary" :disabled="!selectedPatient" @click="openRecommendation">
          服务推荐
        </el-button>
      </div>
    </div>

    <el-dialog v-model="assessOpen" title="护理级别评估" width="640px">
      <div v-loading="assessLoading">
        <el-alert v-if="assessError" :title="assessError" type="error" show-icon class="care-panel__alert" />
        <p class="care-panel__summary">
          当前：{{ currentAssessmentSummary(care.overview.value) }}
          <span v-if="pendingSummary" class="care-panel__pending">{{ pendingSummary }}</span>
          <span v-if="suggestedSummary" class="care-panel__suggested">{{ suggestedSummary }}{{ care.overview.value?.current ? '（仅供参考，表单已预填当前评估）' : '（已预填，可调整）' }}</span>
        </p>
        <el-form label-width="96px">
          <el-form-item label="护理级别" required>
            <el-select v-model="form.careLevelId" placeholder="选择护理级别" style="width: 280px">
              <el-option
                v-if="form.careLevelId && !levelOptions.some((level) => level.careLevelId === form.careLevelId)"
                :label="care.careLevels.value.find((level) => level.careLevelId === form.careLevelId)?.levelName || '当前护理级别'"
                :value="form.careLevelId"
                disabled
              />
              <el-option
                v-for="level in levelOptions"
                :key="level.careLevelId"
                :label="`${level.levelName}（¥${Number(level.dailyFee).toFixed(2)}/天）`"
                :value="level.careLevelId"
              />
            </el-select>
            <span v-if="levelOptions.length === 0" class="care-panel__hint">护理级别字典为空，请先在配置管理中维护</span>
          </el-form-item>
          <el-form-item label="病情分期" required>
            <el-radio-group v-model="form.stage">
              <el-radio-button
                v-for="option in CARE_STAGE_OPTIONS"
                :key="option.value"
                :value="option.value"
              >
                {{ option.label }}
              </el-radio-button>
            </el-radio-group>
          </el-form-item>
          <el-form-item label="评估依据" required>
            <el-input
              v-model="form.basis"
              type="textarea"
              :rows="3"
              maxlength="500"
              show-word-limit
              placeholder="如：术后第2天，活动受限，需协助翻身与生命体征监测"
            />
          </el-form-item>
          <el-form-item label="生效日期" required>
            <el-date-picker
              v-model="form.effectiveDate"
              type="date"
              value-format="YYYY-MM-DD"
              placeholder="选择生效日期"
              style="width: 200px"
            />
            <span v-if="formPendingEffective" class="care-panel__pending">
              生效日期在未来，保存后标注待生效，到期才变更当前级别
            </span>
          </el-form-item>
        </el-form>

        <h4 class="care-panel__subtitle">评估历史</h4>
        <el-empty v-if="history.length === 0" description="暂无评估记录" :image-size="64" />
        <el-timeline v-else class="care-panel__timeline">
          <el-timeline-item
            v-for="item in history"
            :key="item.id"
            :timestamp="fmtDateTime(item.assessedAt)"
            placement="top"
          >
            <strong>{{ item.careLevelName }} · {{ careStageLabel(item.stage) }}</strong>
            <el-tag
              v-if="isPendingAssessment(item)"
              type="warning"
              size="small"
              class="care-panel__tag"
            >
              {{ assessmentEffectiveLabel(item) }}
            </el-tag>
            <el-tag v-else-if="item.id === currentAssessmentId" type="success" size="small" class="care-panel__tag">
              当前
            </el-tag>
            <p class="care-panel__meta">
              评估人：{{ item.assessorName || '护士' }} · 生效日期：{{ item.effectiveDate }}
            </p>
            <p class="care-panel__basis">{{ item.basis }}</p>
          </el-timeline-item>
        </el-timeline>
      </div>
      <template #footer>
        <el-button @click="assessOpen = false">关闭</el-button>
        <el-button
          type="primary"
          :loading="care.saving.value"
          :disabled="levelOptions.length === 0"
          @click="submitAssessment"
        >
          保存评估
        </el-button>
      </template>
    </el-dialog>

    <ServiceRecommendationDrawer
      v-model="recommendOpen"
      :encounter-id="care.selectedEncounterId.value"
      @tasks-created="(count) => emit('tasksCreated', count)"
    />
  </section>
</template>

<style scoped>
.care-panel {
  margin: 12px 0;
  padding: 14px 16px;
  border: 1px solid var(--el-border-color-light, #e4e7ed);
  border-radius: 12px;
}
.care-panel__head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}
.care-panel__head h3 { margin: 0 0 4px; font-size: 16px; }
.care-panel__summary { margin: 0 0 10px; color: #64748b; font-size: 13px; }
.care-panel__head .care-panel__summary { margin-bottom: 0; }
.care-panel__suggested { margin-left: 8px; color: #2e9e5b; }
.care-panel__pending { margin-left: 8px; color: #b45309; }
.care-panel__tag { margin-left: 8px; vertical-align: middle; }
.care-panel__actions { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; }
.care-panel__alert { margin-bottom: 12px; }
.care-panel__hint { margin-left: 8px; color: #b45309; font-size: 12px; }
.care-panel__subtitle { margin: 16px 0 8px; font-size: 14px; }
.care-panel__timeline { padding-left: 4px; }
.care-panel__meta { margin: 2px 0; color: #64748b; font-size: 12px; }
.care-panel__basis { margin: 2px 0; font-size: 13px; }
</style>
