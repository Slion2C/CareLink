<script setup lang="ts">
import { onUnmounted, ref } from 'vue'
import { useRoute } from 'vue-router'
import AppShell from '@/components/AppShell.vue'
import OutpatientCallPanel from '@/components/outpatient/OutpatientCallPanel.vue'
import OutpatientAllergyPanel from '@/components/outpatient/OutpatientAllergyPanel.vue'
import OutpatientExamPanel from '@/components/outpatient/OutpatientExamPanel.vue'
import OutpatientPrescriptionPanel from '@/components/outpatient/OutpatientPrescriptionPanel.vue'
import { useOutpatientCall } from '@/composables/useOutpatientCall'
import { useAllergy } from '@/composables/useAllergy'
import { useOutpatientExam } from '@/composables/useOutpatientExam'
import { useOutpatientPrescription } from '@/composables/useOutpatientPrescription'

const route = useRoute()
const registrationId = ref(typeof route.query.registrationId === 'string' ? route.query.registrationId : '')
const patientId = ref(typeof route.query.patientId === 'string' ? route.query.patientId : '')
const activeTab = ref('call')

const callStation = useOutpatientCall()
const allergyStation = useAllergy()
const examStation = useOutpatientExam()
const prescriptionStation = useOutpatientPrescription()

onUnmounted(() => {
  callStation.dispose()
  allergyStation.dispose()
  examStation.dispose()
  prescriptionStation.dispose()
})
</script>

<template>
  <AppShell title="门诊医生站">
    <div class="outpatient-station">
      <el-card shadow="never" class="context-bar">
        <div class="context-row">
          <div class="context-title">当前接诊上下文</div>
          <el-input
            v-model="registrationId"
            placeholder="挂号单号 registrationId"
            style="width: 220px"
          />
          <el-input
            v-model="patientId"
            placeholder="患者ID patientId"
            style="width: 200px"
          />
          <el-tag type="info">四面板联动共享该上下文</el-tag>
        </div>
      </el-card>

      <el-tabs v-model="activeTab" type="border-card">
        <el-tab-pane label="候诊签到 / 叫号" name="call">
          <OutpatientCallPanel
            :station="callStation"
            :registration-id="registrationId"
            :patient-id="patientId"
            @update:registration-id="(value) => (registrationId = value)"
            @update:patient-id="(value) => (patientId = value)"
          />
        </el-tab-pane>
        <el-tab-pane label="过敏史" name="allergy">
          <OutpatientAllergyPanel
            :station="allergyStation"
            :registration-id="registrationId"
            :patient-id="patientId"
            @update:patient-id="(value) => (patientId = value)"
          />
        </el-tab-pane>
        <el-tab-pane label="检查检验" name="exam">
          <OutpatientExamPanel
            :station="examStation"
            :registration-id="registrationId"
            :patient-id="patientId"
          />
        </el-tab-pane>
        <el-tab-pane label="处方 / 归档 / 药房签到" name="prescription">
          <OutpatientPrescriptionPanel
            :station="prescriptionStation"
            :registration-id="registrationId"
            :patient-id="patientId"
          />
        </el-tab-pane>
      </el-tabs>
    </div>
  </AppShell>
</template>

<style scoped>
.outpatient-station { display: flex; flex-direction: column; gap: 12px; }
.context-bar { background: #f8fafc; }
.context-row { display: flex; flex-wrap: wrap; align-items: center; gap: 10px; }
.context-title { font-weight: 650; }
</style>
