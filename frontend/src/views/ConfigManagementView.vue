<script setup lang="ts">
import { computed, onMounted } from 'vue'
import AppShell from '@/components/AppShell.vue'
import AdvancedConfigPanels from '@/components/AdvancedConfigPanels.vue'
import { bedStatusLabel, labelOf, nameWithId, pathwayItemCategoryLabel } from '@/utils/labels'
import { DEPARTMENT_OPTIONS } from '@/utils/clinicalDictionaries'
import ConfigDrawers from '@/components/config/ConfigDrawers.vue'
import { useConfigManagement } from '@/components/config/useConfigManagement'
import type { ConfigManagementCtx } from '@/components/config/configManagementContext'
import './ConfigManagementView.styles.scss'

// 配置常量标记：OUTPATIENT_INITIAL / OUTPATIENT_FOLLOWUP
const state = useConfigManagement()
const { cfg, openRoom, openCare, openWard, openTemplate, openPathway, openLayout } = state
const ctx: ConfigManagementCtx = {
  ...state,
  labelOf, nameWithId, bedStatusLabel, pathwayItemCategoryLabel, DEPARTMENT_OPTIONS,
}
</script>

<template>
  <AppShell title="基础配置">
    <div class="config-page">
    <el-alert
      v-if="cfg.errorMessage.value"
      :title="cfg.errorMessage.value"
      type="error"
      show-icon
      :closable="false"
      style="margin-bottom: 12px"
    />
    <section class="config-card">
    <el-tabs>
      <el-tab-pane label="房型字典">
        <el-button type="primary" @click="openRoom()">新建房型</el-button>
        <el-table v-loading="cfg.loading.value" :data="cfg.roomTypes.value" style="margin-top: 12px">
          <el-table-column prop="typeCode" label="编码" />
          <el-table-column prop="typeName" label="名称" />
          <el-table-column prop="bedCount" label="床位数" width="90" />
          <el-table-column prop="dailyFee" label="日费用" width="100" />
          <el-table-column label="状态" width="110"><template #default="{ row }">{{ labelOf(row.status) }}</template></el-table-column>
          <el-table-column label="操作" width="90">
            <template #default="{ row }">
              <el-button link type="primary" @click="openRoom(row)">编辑</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>

      <el-tab-pane label="护理级别">
        <el-button type="primary" @click="openCare()">新建级别</el-button>
        <el-table v-loading="cfg.loading.value" :data="cfg.careLevels.value" style="margin-top: 12px">
          <el-table-column prop="levelCode" label="编码" />
          <el-table-column prop="levelName" label="名称" />
          <el-table-column prop="levelOrder" label="顺序" width="80" />
          <el-table-column prop="dailyFee" label="日费用" width="100" />
          <el-table-column label="状态" width="110"><template #default="{ row }">{{ labelOf(row.status) }}</template></el-table-column>
          <el-table-column label="操作" width="90">
            <template #default="{ row }">
              <el-button link type="primary" @click="openCare(row)">编辑</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>

      <el-tab-pane label="病区与床位布局">
        <el-button type="primary" @click="openWard()">新建病区</el-button>
        <el-table v-loading="cfg.loading.value" :data="cfg.wards.value" style="margin-top: 12px">
          <el-table-column prop="wardCode" label="编码" />
          <el-table-column prop="wardName" label="名称" />
          <el-table-column label="科室">
            <template #default="{ row }">{{ nameWithId(row.departmentName, row.departmentId, '名称未记录') }}</template>
          </el-table-column>
          <el-table-column label="性别策略" width="110"><template #default="{ row }">{{ labelOf(row.genderPolicy) }}</template></el-table-column>
          <el-table-column label="状态" width="110"><template #default="{ row }">{{ labelOf(row.status) }}</template></el-table-column>
          <el-table-column label="操作" width="180">
            <template #default="{ row }">
              <el-button link type="primary" @click="openWard(row)">编辑</el-button>
              <el-button link type="primary" @click="openLayout(row.wardId)">床位布局</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>

      <el-tab-pane label="病历模板">
        <el-button type="primary" @click="openTemplate()">新建模板</el-button>
        <el-table v-loading="cfg.loading.value" :data="cfg.emrTemplates.value" style="margin-top: 12px">
          <el-table-column prop="code" label="编码" />
          <el-table-column prop="name" label="名称" />
          <el-table-column label="文书类型"><template #default="{ row }">{{ labelOf(row.recordType) }}</template></el-table-column>
          <el-table-column prop="templateVersion" label="版本" width="90" />
          <el-table-column label="状态" width="110"><template #default="{ row }">{{ labelOf(row.status) }}</template></el-table-column>
          <el-table-column label="操作" width="90">
            <template #default="{ row }">
              <el-button link type="primary" @click="openTemplate(row)">编辑</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>

      <el-tab-pane label="临床路径">
        <el-button type="primary" @click="openPathway()">新建路径</el-button>
        <el-table v-loading="cfg.loading.value" :data="cfg.clinicalPathways.value" style="margin-top: 12px">
          <el-table-column prop="code" label="编码" />
          <el-table-column prop="name" label="名称" />
          <el-table-column prop="diagnosisCode" label="诊断" width="120" />
          <el-table-column prop="pathwayVersion" label="版本" width="90" />
          <el-table-column label="状态" width="110"><template #default="{ row }">{{ labelOf(row.status) }}</template></el-table-column>
          <el-table-column label="项目数" width="90">
            <template #default="{ row }">{{ row.items?.length ?? 0 }}</template>
          </el-table-column>
          <el-table-column label="操作" width="90">
            <template #default="{ row }">
              <el-button link type="primary" @click="openPathway(row)">编辑</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>

      <el-tab-pane label="楼层 CAD 布局">
        <AdvancedConfigPanels mode="floor" />
      </el-tab-pane>

      <el-tab-pane label="责任护士分区">
        <AdvancedConfigPanels mode="zone" />
      </el-tab-pane>

      <el-tab-pane label="RAG 知识与 Skill">
        <AdvancedConfigPanels mode="rag" />
      </el-tab-pane>
    </el-tabs>
    </section>
    <ConfigDrawers :ctx="ctx" />
    </div>
  </AppShell>
</template>

<style scoped>
.config-page { min-width: 0; }
.config-page :focus-visible { outline: 2px solid var(--accent); outline-offset: 2px; }
.config-page .calm-mono { font-variant-numeric: tabular-nums; }
.config-page .config-card { border-radius: var(--radius-lg); }
@media (max-width: 860px) { .config-page { min-width: 0; } }
@media (prefers-reduced-motion: reduce) { .config-page * { transition-duration: 0.01ms !important; } }
</style>
