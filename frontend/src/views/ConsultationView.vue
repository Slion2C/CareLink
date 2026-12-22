<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import AppShell from '@/components/AppShell.vue'
import {
  isConsultationReadonly,
  templatesForConsultationTrack,
  useConsultations,
  validateConsultationForAi,
} from '@/composables/useConsultations'
import { safeMessage } from '@/composables/clinicalAsync'
import { useAuthStore } from '@/stores/auth'

const router = useRouter()
const auth = useAuthStore()
const page = useConsultations()
const pageTitle = computed(() => {
  if (auth.isOutpatientWorkspace) return '门诊问病'
  if (auth.isInpatientWorkspace) return '住院问病'
  return '医生问病'
})
const templateCode = ref('')
const recordDate = ref(new Date().toISOString().slice(0, 10))
const missing = computed(() => validateConsultationForAi(page.form))
const readonly = computed(() => isConsultationReadonly(page.current.value?.status))
const visibleTemplates = computed(() => templatesForConsultationTrack(page.templates.value, page.category.value))

watch(visibleTemplates, (list) => {
  if (!list.some((item) => item.code === templateCode.value)) {
    templateCode.value = list[0]?.code ?? ''
  }
})

onMounted(async () => {
  try {
    await page.loadLookups()
    templateCode.value = visibleTemplates.value[0]?.code ?? ''
  } catch (error) {
    safeMessage('error', error instanceof Error ? error.message : '问诊选项加载失败')
  }
})

async function reload() {
  try {
    await page.load()
  } catch (error) {
    safeMessage('error', error instanceof Error ? error.message : '问诊加载失败')
  }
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
</script>

<template>
  <AppShell :title="pageTitle">
    <el-radio-group v-if="!page.lockedTrack.value" v-model="page.category.value" @change="reload">
      <el-radio-button value="INPATIENT">住院问诊</el-radio-button>
      <el-radio-button value="OUTPATIENT">门诊问诊</el-radio-button>
    </el-radio-group>
    <div class="toolbar">
      <el-select v-if="page.category.value === 'INPATIENT'" v-model="page.encounterId.value" placeholder="选择住院记录" @change="reload">
        <el-option v-for="item in page.encounters.value" :key="item.encounterId" :label="item.inpatientNo" :value="item.encounterId" />
      </el-select>
      <el-input v-else v-model="page.registrationId.value" placeholder="挂号单号" @change="reload" />
    </div>
    <el-alert v-if="readonly" type="warning" show-icon title="问诊已签名锁定。请到电子病历修订新版本。" />
    <el-alert v-if="page.errorMessage.value" type="error" :title="page.errorMessage.value" />
    <el-form label-width="96px" :disabled="readonly">
      <el-form-item label="主诉" required>
        <el-input v-model="page.form.chiefComplaint" type="textarea" maxlength="1000" />
      </el-form-item>
      <el-form-item label="现病史">
        <el-input v-model="page.form.presentIllness" type="textarea" maxlength="2000" />
      </el-form-item>
      <el-form-item label="既往史">
        <el-input v-model="page.form.pastHistory" type="textarea" maxlength="2000" />
      </el-form-item>
      <el-form-item label="体格检查">
        <el-input v-model="page.form.physicalExam" type="textarea" maxlength="2000" />
      </el-form-item>
      <el-form-item label="初步诊断">
        <el-input v-model="page.form.initialDiagnosis" maxlength="1000" />
      </el-form-item>
      <el-form-item label="备注">
        <el-input v-model="page.form.note" type="textarea" maxlength="2000" />
      </el-form-item>
    </el-form>
    <p v-if="missing.length">生成前仍缺：{{ missing.join('、') }}</p>
    <div class="toolbar">
      <el-button type="primary" :loading="page.saving.value" :disabled="readonly" @click="page.saveDraft()">保存问诊草稿</el-button>
      <el-select v-model="templateCode" placeholder="模板">
        <el-option v-for="item in visibleTemplates" :key="item.code" :label="item.name" :value="item.code" />
      </el-select>
      <el-button :disabled="readonly || !templateCode" @click="generate">保存并生成 AI 病历</el-button>
      <el-button v-if="page.generation.value" @click="page.cancelGeneration()">取消生成</el-button>
      <el-button v-if="page.current.value?.emrRecordId" @click="openEmr">打开病历</el-button>
    </div>
    <p v-if="page.generation.value">生成状态：{{ page.generation.value.status }} {{ page.generation.value.progressPercent ?? '' }}</p>
  </AppShell>
</template>

<style scoped>
.toolbar { display: flex; gap: 8px; margin: 12px 0; flex-wrap: wrap; }
</style>
