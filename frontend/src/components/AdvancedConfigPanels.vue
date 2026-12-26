<script setup lang="ts">
import { fmtDateTime, labelOf } from '@/utils/labels'
import { DEPARTMENT_OPTIONS, NURSE_OPTIONS } from '@/utils/clinicalDictionaries'
import { useAdvancedConfigPanels } from '@/components/config/useAdvancedConfigPanels'
import type { AdvancedConfigPanelsProps } from '@/components/config/advancedConfigPanelsContext'
import './AdvancedConfigPanels.styles.scss'

const props = defineProps<AdvancedConfigPanelsProps>()
const state = useAdvancedConfigPanels(props)
const {
  adv, selectedWardId, wardRoomOptions, floorCodeFilter, docSourceTypeFilter, docStatusFilter, floorDialogOpen, floorViewOpen, viewingFloor, floorJsonError, floorForm, zoneDialogOpen, zoneForm, docDialogOpen, docForm, departmentScopeList, skillDialogOpen, skillScopeError, skillForm, DOC_SOURCE_TYPES, DOC_STATUSES, SKILL_STATUSES, ZONE_STATUSES, changeWard, reloadFloorLayouts, reloadNurseZones, reloadRagDocs, reloadRagSkills, openFloorView, openFloorCreate, openFloorEdit, formatFloorJson, submitFloor, openZoneCreate, openZoneEdit, submitZone, openDocCreate, openDocEdit, submitDoc, openSkillCreate, openSkillEdit, formatSkillScope, submitSkill, prettyJson
} = state
</script>

<template>
  <div class="adv-panel">
    <el-alert
      v-if="adv.errorMessage.value"
      :title="adv.errorMessage.value"
      type="error"
      show-icon
      :closable="false"
      style="margin-bottom: 12px"
    />

    <!-- 楼层 CAD 布局 -->
    <section v-if="props.mode === 'floor'">
      <div class="adv-toolbar">
        <el-select
          :model-value="selectedWardId"
          placeholder="选择病区"
          style="width: 220px"
          @change="changeWard"
        >
          <el-option
            v-for="ward in adv.wards.value"
            :key="ward.wardId"
            :label="`${ward.wardName} ${ward.wardCode}`"
            :value="ward.wardId"
          />
        </el-select>
        <el-input
          v-model="floorCodeFilter"
          placeholder="楼层编码过滤（如 3F）"
          clearable
          style="width: 180px"
          @change="reloadFloorLayouts"
        />
        <el-button @click="reloadFloorLayouts">查询</el-button>
        <el-button type="primary" @click="openFloorCreate">保存新版本</el-button>
      </div>

      <el-table v-loading="adv.loading.value" :data="adv.floorLayouts.value" row-key="layoutId">
        <el-table-column prop="floorCode" label="楼层" width="90" />
        <el-table-column prop="layoutVersion" label="版本" width="80" />
        <el-table-column label="激活" width="90">
          <template #default="{ row }">
            <el-tag :type="row.active ? 'success' : 'info'" size="small">
              {{ row.active ? '当前生效' : '历史版本' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="updatedBy" label="更新人" width="120" />
        <el-table-column label="创建时间" min-width="160"><template #default="{ row }">{{ fmtDateTime(row.createdAt) }}</template></el-table-column>
        <el-table-column label="更新时间" min-width="160"><template #default="{ row }">{{ fmtDateTime(row.updatedAt) }}</template></el-table-column>
        <el-table-column label="布局摘要" min-width="220">
          <template #default="{ row }">
            <code class="adv-json">{{ prettyJson(row.layout) }}</code>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="190">
          <template #default="{ row }">
            <el-button link type="primary" @click="openFloorView(row)">查看</el-button>
            <el-button link type="primary" @click="openFloorEdit(row)">编辑新版本</el-button>
          </template>
        </el-table-column>
      </el-table>
    </section>

    <!-- 责任护士分区 -->
    <section v-else-if="props.mode === 'zone'">
      <div class="adv-toolbar">
        <el-select
          :model-value="selectedWardId"
          placeholder="选择病区"
          style="width: 220px"
          @change="changeWard"
        >
          <el-option
            v-for="ward in adv.wards.value"
            :key="ward.wardId"
            :label="`${ward.wardName} ${ward.wardCode}`"
            :value="ward.wardId"
          />
        </el-select>
        <el-button @click="reloadNurseZones">刷新</el-button>
        <el-button type="primary" @click="openZoneCreate">新建分区</el-button>
      </div>

      <el-table v-loading="adv.loading.value" :data="adv.nurseZones.value" row-key="zoneId">
        <el-table-column prop="zoneCode" label="分区编码" width="100" />
        <el-table-column prop="zoneName" label="分区名称" min-width="130" />
        <el-table-column label="责任护士" min-width="140">
          <template #default="{ row }">
            <span>{{ row.primaryNurseName || row.primaryNurseId || '未指定' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="高危独立主核" width="140">
          <template #default="{ row }">
            <el-tag v-if="row.allowSoloHighRisk" type="danger" size="small">高危独立主核</el-tag>
            <el-tag v-else type="info" size="small">需搭班</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="100"><template #default="{ row }">{{ labelOf(row.status) }}</template></el-table-column>
        <el-table-column label="所辖病房" min-width="200">
          <template #default="{ row }">
            <el-tag
              v-for="room in row.rooms"
              :key="room.roomId"
              size="small"
              style="margin: 2px 4px 2px 0"
            >
              {{ room.roomNo ? `${room.roomNo} 房` : '病房' }}
            </el-tag>
            <span v-if="row.rooms.length === 0" class="adv-muted">未绑定病房</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="90">
          <template #default="{ row }">
            <el-button link type="primary" @click="openZoneEdit(row)">编辑</el-button>
          </template>
        </el-table-column>
      </el-table>
    </section>

    <!-- RAG 知识与 Skill 路由 -->
    <section v-else-if="props.mode === 'rag'">
      <h3 class="adv-heading">RAG 知识文档</h3>
      <div class="adv-toolbar">
        <el-select v-model="docSourceTypeFilter" clearable placeholder="来源类型" style="width: 160px" @change="reloadRagDocs">
          <el-option v-for="item in DOC_SOURCE_TYPES" :key="item" :label="labelOf(item)" :value="item" />
        </el-select>
        <el-select v-model="docStatusFilter" clearable placeholder="状态" style="width: 150px" @change="reloadRagDocs">
          <el-option v-for="item in DOC_STATUSES" :key="item" :label="labelOf(item)" :value="item" />
        </el-select>
        <el-button @click="reloadRagDocs">刷新</el-button>
        <el-button type="primary" @click="openDocCreate">新建文档</el-button>
      </div>

      <el-table v-loading="adv.loading.value" :data="adv.ragDocs.value" row-key="docId">
        <el-table-column prop="docCode" label="文档编码" width="120" />
        <el-table-column prop="docTitle" label="标题" min-width="170" />
        <el-table-column label="来源" width="110"><template #default="{ row }">{{ labelOf(row.sourceType) }}</template></el-table-column>
        <el-table-column prop="version" label="版本" width="90" />
        <el-table-column prop="authorityScore" label="权威分" width="90" />
        <el-table-column prop="ownerDept" label="维护科室" width="120" />
        <el-table-column label="受控文件 ID" width="130">
          <template #default="{ row }">
            <span>{{ row.fileId ? '已关联文件' : '未关联' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="110"><template #default="{ row }">{{ labelOf(row.status) }}</template></el-table-column>
        <el-table-column label="操作" width="90">
          <template #default="{ row }">
            <el-button link type="primary" @click="openDocEdit(row)">编辑</el-button>
          </template>
        </el-table-column>
      </el-table>

      <h3 class="adv-heading" style="margin-top: 20px">RAG Skill 路由</h3>
      <div class="adv-toolbar">
        <el-button @click="reloadRagSkills">刷新 Skill</el-button>
        <el-button type="primary" @click="openSkillCreate">新建 Skill</el-button>
      </div>

      <el-table v-loading="adv.loading.value" :data="adv.ragSkills.value" row-key="skillId">
        <el-table-column prop="skillCode" label="Skill 编码" width="130" />
        <el-table-column prop="skillName" label="名称" min-width="150" />
        <el-table-column label="触发关键词" min-width="150">
          <template #default="{ row }">
            <el-tag v-for="word in row.triggerKeywords" :key="word" size="small" style="margin: 2px 4px 2px 0">
              {{ word }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="检索范围" min-width="200">
          <template #default="{ row }">
            <code class="adv-json">{{ prettyJson(row.ragScope) }}</code>
          </template>
        </el-table-column>
        <el-table-column prop="topK" label="topK" width="80" />
        <el-table-column label="minScore" width="100">
          <template #default="{ row }">
            <span>{{ row.minScore == null ? '—' : row.minScore }}</span>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="100"><template #default="{ row }">{{ labelOf(row.status) }}</template></el-table-column>
        <el-table-column label="操作" width="90">
          <template #default="{ row }">
            <el-button link type="primary" @click="openSkillEdit(row)">编辑</el-button>
          </template>
        </el-table-column>
      </el-table>
    </section>

    <!-- 楼层布局查看 -->
    <el-dialog class="advanced-modal" v-model="floorViewOpen" title="楼层布局详情" width="600px">
      <template v-if="viewingFloor">
        <p>楼层：{{ viewingFloor.floorCode }}；版本：{{ viewingFloor.layoutVersion }}；状态：{{ viewingFloor.active ? '当前生效' : '历史版本' }}</p>
        <pre class="adv-pre">{{ prettyJson(viewingFloor.layout) }}</pre>
      </template>
    </el-dialog>

    <!-- 楼层布局编辑 -->
    <el-dialog class="advanced-modal" v-model="floorDialogOpen" title="楼层 CAD 布局（保存新版本）" width="620px">
      <el-form label-position="top">
        <el-form-item label="楼层编码" required>
          <el-input v-model="floorForm.floorCode" maxlength="16" placeholder="例如 3F" />
        </el-form-item>
        <el-form-item label="布局 JSON 对象" required :error="floorJsonError">
          <el-input v-model="floorForm.layoutText" type="textarea" :rows="10" @blur="formatFloorJson" />
          <el-button size="small" style="margin-top: 8px" @click="formatFloorJson">格式化并校验</el-button>
        </el-form-item>
        <el-form-item label="保存后是否激活">
          <el-switch v-model="floorForm.active" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="floorDialogOpen = false">取消</el-button>
        <el-button type="primary" :loading="adv.saving.value" :disabled="adv.saving.value" @click="submitFloor">
          保存新版本
        </el-button>
      </template>
    </el-dialog>

    <!-- 责任护士分区编辑 -->
    <el-dialog class="advanced-modal" v-model="zoneDialogOpen" :title="zoneForm.zoneId ? '编辑责任护士分区' : '新建责任护士分区'" width="560px">
      <el-form label-position="top">
        <el-form-item label="分区编码" required>
          <el-input v-model="zoneForm.zoneCode" placeholder="如 A" />
        </el-form-item>
        <el-form-item label="分区名称" required>
          <el-input v-model="zoneForm.zoneName" placeholder="如 A 区" />
        </el-form-item>
        <el-form-item label="责任护士">
          <el-select v-model="zoneForm.primaryNurseId" filterable allow-create default-first-option clearable placeholder="可空；选择在岗住院护士" style="width: 100%">
            <el-option v-for="item in NURSE_OPTIONS" :key="item.value" :label="item.label" :value="item.value" />
          </el-select>
        </el-form-item>
        <el-form-item label="允许高危患者独立主核">
          <el-switch v-model="zoneForm.allowSoloHighRisk" />
        </el-form-item>
        <el-form-item label="状态">
          <el-select v-model="zoneForm.status">
            <el-option v-for="item in ZONE_STATUSES" :key="item" :label="labelOf(item)" :value="item" />
          </el-select>
        </el-form-item>
        <el-form-item label="所辖病房" required>
          <el-select v-model="zoneForm.roomIds" multiple filterable placeholder="选择所辖病房（至少 1 间）" style="width: 100%">
            <el-option v-for="item in wardRoomOptions" :key="item.value" :label="item.label" :value="item.value" />
          </el-select>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="zoneDialogOpen = false">取消</el-button>
        <el-button type="primary" :loading="adv.saving.value" :disabled="adv.saving.value" @click="submitZone">
          保存分区
        </el-button>
      </template>
    </el-dialog>

    <!-- RAG 文档编辑 -->
    <el-dialog class="advanced-modal" v-model="docDialogOpen" :title="docForm.docId ? '编辑 RAG 知识文档' : '新建 RAG 知识文档'" width="680px">
      <el-form label-position="top">
        <div class="adv-grid">
          <el-form-item label="文档编码" required><el-input v-model="docForm.docCode" /></el-form-item>
          <el-form-item label="标题" required><el-input v-model="docForm.docTitle" /></el-form-item>
          <el-form-item label="来源类型" required>
            <el-select v-model="docForm.sourceType">
              <el-option v-for="item in DOC_SOURCE_TYPES" :key="item" :label="labelOf(item)" :value="item" />
            </el-select>
          </el-form-item>
          <el-form-item label="版本" required><el-input v-model="docForm.version" /></el-form-item>
          <el-form-item label="权威分值（0～1）" required>
            <el-input-number v-model="docForm.authorityScore" :min="0" :max="1" :step="0.05" :precision="3" />
          </el-form-item>
          <el-form-item label="维护科室" required>
            <el-select v-model="docForm.ownerDept" filterable allow-create default-first-option placeholder="选择维护科室" style="width: 100%">
              <el-option v-for="item in DEPARTMENT_OPTIONS" :key="item.value" :label="item.label" :value="item.value" />
            </el-select>
          </el-form-item>
          <el-form-item label="受控文件 ID（仅填 fileId）">
            <el-input v-model="docForm.fileId" placeholder="正整数，可空" />
          </el-form-item>
          <el-form-item label="状态" required>
            <el-select v-model="docForm.status">
              <el-option v-for="item in DOC_STATUSES" :key="item" :label="labelOf(item)" :value="item" />
            </el-select>
          </el-form-item>
          <el-form-item label="适用科室">
            <el-select v-model="departmentScopeList" multiple filterable allow-create default-first-option placeholder="选择适用科室（可多选）" style="width: 100%">
              <el-option v-for="item in DEPARTMENT_OPTIONS" :key="item.value" :label="item.label" :value="item.value" />
            </el-select>
          </el-form-item>
          <el-form-item label="Chroma 集合"><el-input v-model="docForm.chromaCollection" /></el-form-item>
        </div>
        <el-form-item label="摘要" required>
          <el-input v-model="docForm.abstractText" type="textarea" :rows="3" maxlength="2000" />
        </el-form-item>
        <el-form-item label="ICD 编码（逗号分隔）">
          <el-input v-model="docForm.icdCodesText" placeholder="例如 I20.0, I25.1" />
        </el-form-item>
        <el-form-item label="风险标签（逗号分隔）">
          <el-input v-model="docForm.riskTagsText" placeholder="例如 抗栓, 出血风险" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="docDialogOpen = false">取消</el-button>
        <el-button type="primary" :loading="adv.saving.value" :disabled="adv.saving.value" @click="submitDoc">
          保存文档
        </el-button>
      </template>
    </el-dialog>

    <!-- RAG Skill 编辑 -->
    <el-dialog class="advanced-modal" v-model="skillDialogOpen" :title="skillForm.skillId ? '编辑 RAG Skill' : '新建 RAG Skill'" width="640px">
      <el-form label-position="top">
        <div class="adv-grid">
          <el-form-item label="Skill 编码" required><el-input v-model="skillForm.skillCode" /></el-form-item>
          <el-form-item label="名称" required><el-input v-model="skillForm.skillName" /></el-form-item>
          <el-form-item label="topK（1～50）">
            <el-input-number v-model="skillForm.topK" :min="1" :max="50" :step="1" />
          </el-form-item>
          <el-form-item label="minScore（0～1，可空）">
            <el-input-number v-model="skillForm.minScore" :min="0" :max="1" :step="0.05" :precision="3" :value-on-clear="null" />
          </el-form-item>
          <el-form-item label="状态" required>
            <el-select v-model="skillForm.status">
              <el-option v-for="item in SKILL_STATUSES" :key="item" :label="labelOf(item)" :value="item" />
            </el-select>
          </el-form-item>
        </div>
        <el-form-item label="触发关键词（逗号或换行分隔）" required>
          <el-input v-model="skillForm.triggerKeywordsText" type="textarea" :rows="2" placeholder="例如 冠脉, 抗栓" />
        </el-form-item>
        <el-form-item label="摘要" required>
          <el-input v-model="skillForm.abstractText" type="textarea" :rows="3" maxlength="1000" />
        </el-form-item>
        <el-form-item label="ragScope JSON（非空数组或对象）" required :error="skillScopeError">
          <el-input v-model="skillForm.ragScopeText" type="textarea" :rows="6" @blur="formatSkillScope" />
          <el-button size="small" style="margin-top: 8px" @click="formatSkillScope">格式化并校验</el-button>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="skillDialogOpen = false">取消</el-button>
        <el-button type="primary" :loading="adv.saving.value" :disabled="adv.saving.value" @click="submitSkill">
          保存 Skill
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.adv-panel { min-width: 0; }
.adv-panel :focus-visible { outline: 2px solid var(--accent); outline-offset: 2px; }
.adv-panel .calm-mono { font-variant-numeric: tabular-nums; }
.adv-panel .section-card { border-radius: var(--radius-lg); }
@media (max-width: 960px) { .adv-panel { min-width: 0; } }
@media (prefers-reduced-motion: reduce) { .adv-panel * { transition-duration: 0.01ms !important; } }
</style>
