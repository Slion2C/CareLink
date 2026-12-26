<script setup lang="ts">
import type { WorkbenchHomeCtx } from '@/components/workbench/workbenchHomeContext'

const props = defineProps<{ ctx: WorkbenchHomeCtx }>()
const {
  filteredEncounters,
  workbench,
  navAdmissions,
  router,
  filterStatus,
  keyword,
  hasActiveFilter,
  clearFilters,
  resolveBed,
  formatAdmissionType,
  displayName,
  formatEncounterStatus,
  tagTypeOf,
  nameWithId,
  fmtDateTime,
  navEmr,
  navOrders,
  navDischarge,
  openRow,
  navigateWithEncounter,
  patientSectionTitle,
} = props.ctx
</script>

<template>
          <section class="section-card patient-card">
            <div class="patient-card-head">
              <div class="patient-card-title">
                <span class="eyebrow">我的患者</span>
                <h2>{{ patientSectionTitle }}</h2>
                <span class="count-pill calm-mono">
                  {{ filteredEncounters.length }} / {{ workbench.encounters.value.length }}
                </span>
              </div>
              <div class="patient-card-tools">
                <div class="status-segment" role="tablist" aria-label="按患者状态筛选">
                  <button
                    type="button"
                    :class="{ active: filterStatus === 'ALL' }"
                    @click="filterStatus = 'ALL'"
                  >全部</button>
                  <button
                    type="button"
                    :class="{ active: filterStatus === 'IN_HOSPITAL' }"
                    @click="filterStatus = 'IN_HOSPITAL'"
                  >在院</button>
                  <button
                    type="button"
                    :class="{ active: filterStatus === 'PRE_ADMISSION' }"
                    @click="filterStatus = 'PRE_ADMISSION'"
                  >预住院</button>
                </div>
                <el-input
                  v-model="keyword"
                  size="small"
                  clearable
                  placeholder="搜索住院号、患者编号、诊断、床号"
                  class="patient-search"
                />
              </div>
            </div>

            <div v-if="filteredEncounters.length === 0" class="patient-empty">
              <template v-if="hasActiveFilter">
                <strong>当前筛选无匹配患者</strong>
                <span>可调整状态或关键词重新查找</span>
                <el-button size="small" @click="clearFilters">清空筛选</el-button>
              </template>
              <template v-else>
                <strong>当前暂无在管住院患者</strong>
                <span>新入院申请审核通过后会出现在这里</span>
                <el-button
                  v-if="navAdmissions"
                  size="small"
                  type="primary"
                  @click="router.push('/admissions')"
                >
                  前往入院申请
                </el-button>
              </template>
            </div>

            <el-table
              v-else
              :data="filteredEncounters"
              row-key="encounterId"
              class="patient-table"
              @row-click="openRow"
            >
              <el-table-column label="患者与住院号" min-width="190">
                <template #default="{ row }">
                  <div class="cell-stack">
                    <span class="inpatient-no-line">
                      <strong class="calm-mono">{{ row.inpatientNo }}</strong>
                      <span
                        v-if="formatAdmissionType(row.admissionType)"
                        class="admission-type-badge"
                      >{{ formatAdmissionType(row.admissionType) }}</span>
                    </span>
                    <span class="cell-sub">{{ displayName(row.patientName) }} · 患者编号 {{ row.patientId }}</span>
                  </div>
                </template>
              </el-table-column>

              <el-table-column label="床位" min-width="132">
                <template #default="{ row }">
                  <div
                    class="cell-stack"
                    :title="resolveBed(row).isFallbackId ? resolveBed(row).rawBedId ?? '' : undefined"
                  >
                    <span class="bed-badge calm-mono">{{ resolveBed(row).bedLabel }}</span>
                    <span class="cell-sub">{{ resolveBed(row).wardLabel || '病区待定' }}</span>
                  </div>
                </template>
              </el-table-column>

              <el-table-column label="状态" width="100">
                <template #default="{ row }">
                  <el-tag
                    size="small"
                    :type="tagTypeOf(formatEncounterStatus(row.status).tone)"
                  >
                    {{ formatEncounterStatus(row.status).label }}
                  </el-tag>
                </template>
              </el-table-column>

              <el-table-column label="诊断" min-width="170">
                <template #default="{ row }">
                  <span class="ellipsis-text" :title="row.admissionDiagnosisName || '未填写诊断'">
                    {{ row.admissionDiagnosisName || '未填写诊断' }}
                  </span>
                </template>
              </el-table-column>

              <el-table-column label="诊疗团队" min-width="190">
                <template #default="{ row }">
                  <div class="cell-stack team-stack">
                    <span class="cell-sub team-line">责任医生 {{ row.attendingDoctorId ? nameWithId(row.attendingDoctorName, row.attendingDoctorId) : '未分配' }}</span>
                    <span class="cell-sub team-line">住院医师 {{ row.residentDoctorId ? nameWithId(row.residentDoctorName, row.residentDoctorId) : '未分配' }}</span>
                  </div>
                </template>
              </el-table-column>

              <el-table-column label="入院 / 预出院" width="160">
                <template #default="{ row }">
                  <div class="cell-stack">
                    <span class="calm-mono cell-mini">
                      {{ fmtDateTime(row.admissionTime) }}
                    </span>
                    <span class="cell-sub">预出院 {{ row.expectedDischargeDate || '—' }}</span>
                  </div>
                </template>
              </el-table-column>

              <el-table-column label="操作" width="236" fixed="right">
                <template #default="{ row }">
                  <div class="row-actions" @click.stop>
                    <el-button link type="primary" size="small" @click.stop="openRow(row)">详情</el-button>
                    <el-button v-if="navEmr" link type="primary" size="small" @click.stop="navigateWithEncounter(row, 'emr')">病历</el-button>
                    <el-button v-if="navOrders" link size="small" @click.stop="navigateWithEncounter(row, 'orders')">医嘱</el-button>
                    <el-button v-if="navDischarge" link size="small" @click.stop="navigateWithEncounter(row, 'discharge')">出院</el-button>
                  </div>
                </template>
              </el-table-column>
            </el-table>
          </section>
</template>
