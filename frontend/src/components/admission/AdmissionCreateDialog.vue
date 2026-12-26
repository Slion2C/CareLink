<script setup lang="ts">
import type { AdmissionListCtx } from '@/components/admission/useAdmissionList'

const props = defineProps<{ ctx: AdmissionListCtx }>()
const {
  drawerOpen, draft, queuePatientOptions, onPatientSelect, departmentLabel, admissions, createDraft,
} = props.ctx
</script>

<template>
    <el-dialog v-model="drawerOpen" class="admission-modal" title="新建入院申请" width="720px" align-center>
      <el-form label-position="top" class="create-form">
        <el-form-item label="患者" required>
          <el-select
            v-model="draft.patientId"
            filterable
            allow-create
            default-first-option
            placeholder="从今日候诊队列选择患者（急诊可录入编号）"
            style="width: 100%"
            @change="onPatientSelect"
          >
            <el-option v-for="item in queuePatientOptions" :key="item.value" :label="item.label" :value="item.value" />
          </el-select>
        </el-form-item>
        <el-form-item label="来源">
          <el-select v-model="draft.sourceType">
            <el-option label="门诊" value="OUTPATIENT" />
            <el-option label="急诊" value="EMERGENCY" />
            <el-option label="院内转入" value="INTERNAL" />
            <el-option label="转院" value="TRANSFER" />
          </el-select>
        </el-form-item>
        <el-form-item v-if="draft.sourceType === 'OUTPATIENT'" label="门诊挂号单号（自动带入）">
          <el-input v-model="draft.sourceRegistrationId" placeholder="选择患者后自动带入" disabled />
        </el-form-item>
        <template v-else>
          <el-form-item label="绿通"><el-switch v-model="draft.greenChannel" /></el-form-item>
          <el-form-item label="资料待补"><el-switch v-model="draft.missingInfoFlag" /></el-form-item>
        </template>
        <el-form-item label="拟收治科室" required>
          <el-select v-model="draft.targetDepartmentId">
            <el-option
              v-if="draft.targetDepartmentId && !['1001', '1002', '1003'].includes(draft.targetDepartmentId)"
              :label="draft.targetDepartmentId === draft.applicantDepartmentId ? '本科室' : '拟收治科室'"
              :value="draft.targetDepartmentId"
              disabled
            />
            <el-option label="心内科" value="1001" />
            <el-option label="呼吸科" value="1002" />
            <el-option label="检验科" value="1003" />
          </el-select>
        </el-form-item>
        <el-form-item label="申请科室（自动）"><el-input :model-value="departmentLabel(draft.applicantDepartmentId)" disabled /></el-form-item>
        <el-form-item label="入院理由" required class="full"><el-input v-model="draft.admissionReason" type="textarea" :rows="3" placeholder="症状、病程、为什么需要住院治疗" /></el-form-item>
        <el-form-item label="初步诊断"><el-input v-model="draft.preliminaryDiagnosisName" placeholder="如 社区获得性肺炎" /></el-form-item>
        <el-form-item label="医保类型">
          <el-select v-model="draft.insuranceType" clearable placeholder="未知请留空">
            <el-option label="职工医保" value="EMPLOYEE_MI" />
            <el-option label="居民医保" value="RESIDENT_MI" />
            <el-option label="自费" value="SELF_PAY" />
            <el-option label="商业保险" value="COMMERCIAL" />
            <el-option label="跨省" value="CROSS_PROVINCE" />
          </el-select>
          <p class="hint">医保未知时留空，不要默认成自费。</p>
        </el-form-item>
        <div class="form-actions">
          <el-button
            :loading="admissions.saving.value"
            :disabled="admissions.saving.value"
            @click="createDraft(false)"
          >保存草稿</el-button>
          <el-button
            type="primary"
            :loading="admissions.saving.value"
            :disabled="admissions.saving.value"
            @click="createDraft(true)"
          >保存并提交申请</el-button>
        </div>
      </el-form>
    </el-dialog>
</template>
