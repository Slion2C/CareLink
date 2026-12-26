<script setup lang="ts">
import CanvasBedMap from '@/components/CanvasBedMap.vue'
import type { ConfigManagementCtx } from './configManagementContext'

const props = defineProps<{ ctx: ConfigManagementCtx }>()
const {
  cfg, roomOpen, careOpen, wardOpen, templateOpen, pathwayOpen, layoutOpen,
  schemaError, contentError, layoutNeedsReview, roomForm, careForm, wardForm,
  templateForm, pathwayForm, layoutForm, layoutCadBeds, layoutTitle,
  submitRoom, submitCare, submitWard, submitTemplate, submitPathway, submitLayout,
  formatSchema, formatContent, addPathwayItem, moveItem, addLayoutRoom, addLayoutBed,
  removeLayoutBed, removeLayoutRoom, itemJson, onConditionChange, onActionChange,
  ACTIVE_STATUS, RECORD_TYPES, TEMPLATE_STATUS, PATHWAY_STATUS, ITEM_CATEGORIES,
  GENDER, ISOLATION, BED_TYPES, BED_STATUS, labelOf, bedStatusLabel,
  pathwayItemCategoryLabel, DEPARTMENT_OPTIONS,
} = props.ctx
</script>

<template>
    <el-drawer class="config-modal" v-model="roomOpen" title="房型" size="420px">
      <el-form label-position="top">
        <el-form-item label="编码" required><el-input v-model="roomForm.typeCode" /></el-form-item>
        <el-form-item label="名称" required><el-input v-model="roomForm.typeName" /></el-form-item>
        <el-form-item label="床位数" required><el-input-number v-model="roomForm.bedCount" :min="1" /></el-form-item>
        <el-form-item label="日费用" required><el-input-number v-model="roomForm.dailyFee" :min="0" :precision="2" /></el-form-item>
        <el-form-item label="说明"><el-input v-model="roomForm.description" /></el-form-item>
        <el-form-item label="状态">
          <el-select v-model="roomForm.status"><el-option v-for="item in ACTIVE_STATUS" :key="item" :label="labelOf(item)" :value="item" /></el-select>
        </el-form-item>
        <el-button type="primary" :loading="cfg.saving.value" :disabled="cfg.saving.value" @click="submitRoom">保存</el-button>
      </el-form>
    </el-drawer>

    <el-drawer class="config-modal" v-model="careOpen" title="护理级别" size="420px">
      <el-form label-position="top">
        <el-form-item label="编码" required><el-input v-model="careForm.levelCode" /></el-form-item>
        <el-form-item label="名称" required><el-input v-model="careForm.levelName" /></el-form-item>
        <el-form-item label="顺序" required><el-input-number v-model="careForm.levelOrder" :min="1" /></el-form-item>
        <el-form-item label="日费用" required><el-input-number v-model="careForm.dailyFee" :min="0" :precision="2" /></el-form-item>
        <el-form-item label="说明"><el-input v-model="careForm.description" /></el-form-item>
        <el-form-item label="状态">
          <el-select v-model="careForm.status"><el-option v-for="item in ACTIVE_STATUS" :key="item" :label="labelOf(item)" :value="item" /></el-select>
        </el-form-item>
        <el-button type="primary" :loading="cfg.saving.value" :disabled="cfg.saving.value" @click="submitCare">保存</el-button>
      </el-form>
    </el-drawer>

    <el-drawer class="config-modal" v-model="wardOpen" title="病区" size="420px">
      <el-form label-position="top">
        <el-form-item label="编码" required><el-input v-model="wardForm.wardCode" /></el-form-item>
        <el-form-item label="名称" required><el-input v-model="wardForm.wardName" /></el-form-item>
        <el-form-item label="所属科室" required>
          <el-select v-model="wardForm.departmentId" filterable allow-create default-first-option placeholder="选择科室" style="width: 100%">
            <el-option v-for="item in DEPARTMENT_OPTIONS" :key="item.value" :label="item.label" :value="item.value" />
          </el-select>
        </el-form-item>
        <el-form-item label="位置"><el-input v-model="wardForm.location" /></el-form-item>
        <el-form-item label="性别策略">
          <el-select v-model="wardForm.genderPolicy"><el-option v-for="item in GENDER" :key="item" :label="labelOf(item)" :value="item" /></el-select>
        </el-form-item>
        <el-form-item label="支持隔离"><el-switch v-model="wardForm.isolationSupported" /></el-form-item>
        <el-form-item label="状态">
          <el-select v-model="wardForm.status"><el-option v-for="item in ACTIVE_STATUS" :key="item" :label="labelOf(item)" :value="item" /></el-select>
        </el-form-item>
        <el-button type="primary" :loading="cfg.saving.value" :disabled="cfg.saving.value" @click="submitWard">保存</el-button>
      </el-form>
    </el-drawer>

    <el-drawer class="config-modal" v-model="templateOpen" title="病历模板" size="560px">
      <el-form label-position="top">
        <el-form-item label="编码" required><el-input v-model="templateForm.code" /></el-form-item>
        <el-form-item label="名称" required><el-input v-model="templateForm.name" /></el-form-item>
        <el-form-item label="文书类型">
          <el-select v-model="templateForm.recordType"><el-option v-if="templateForm.recordType && !RECORD_TYPES.includes(templateForm.recordType)" :label="labelOf(templateForm.recordType)" :value="templateForm.recordType" disabled /><el-option v-for="item in RECORD_TYPES" :key="item" :label="labelOf(item)" :value="item" /></el-select>
        </el-form-item>
        <el-form-item label="版本"><el-input v-model="templateForm.templateVersion" /></el-form-item>
        <el-form-item label="提示词编码"><el-input v-model="templateForm.promptCode" /></el-form-item>
        <el-form-item label="生效日期"><el-input v-model="templateForm.effectiveFrom" placeholder="YYYY-MM-DD" /></el-form-item>
        <el-form-item label="说明"><el-input v-model="templateForm.description" type="textarea" :rows="2" /></el-form-item>
        <el-form-item label="章节结构 JSON" :error="schemaError">
          <el-input v-model="templateForm.schemaText" type="textarea" :rows="8" @blur="formatSchema" />
          <el-button style="margin-top: 8px" @click="formatSchema">格式化并校验</el-button>
        </el-form-item>
        <el-form-item label="默认内容 JSON" :error="contentError">
          <el-input v-model="templateForm.contentText" type="textarea" :rows="6" @blur="formatContent" />
          <el-button style="margin-top: 8px" @click="formatContent">格式化并校验</el-button>
        </el-form-item>
        <el-form-item label="状态">
          <el-select v-model="templateForm.status"><el-option v-for="item in TEMPLATE_STATUS" :key="item" :label="labelOf(item)" :value="item" /></el-select>
        </el-form-item>
        <el-button type="primary" :loading="cfg.saving.value" :disabled="cfg.saving.value" @click="submitTemplate">保存</el-button>
      </el-form>
    </el-drawer>

    <el-drawer class="config-modal" v-model="pathwayOpen" title="临床路径" size="640px">
      <el-form label-position="top">
        <el-form-item label="编码" required><el-input v-model="pathwayForm.code" /></el-form-item>
        <el-form-item label="名称" required><el-input v-model="pathwayForm.name" /></el-form-item>
        <el-form-item label="适用科室">
          <el-select v-model="pathwayForm.departmentId" filterable allow-create default-first-option clearable placeholder="可空；选择已有科室" style="width: 100%">
            <el-option v-for="item in DEPARTMENT_OPTIONS" :key="item.value" :label="item.label" :value="item.value" />
          </el-select>
        </el-form-item>
        <el-form-item label="诊断编码" required><el-input v-model="pathwayForm.diagnosisCode" /></el-form-item>
        <el-form-item label="诊断名称"><el-input v-model="pathwayForm.diagnosisName" /></el-form-item>
        <el-form-item label="版本"><el-input v-model="pathwayForm.pathwayVersion" /></el-form-item>
        <el-form-item label="状态">
          <el-select v-model="pathwayForm.status"><el-option v-for="item in PATHWAY_STATUS" :key="item" :label="labelOf(item)" :value="item" /></el-select>
        </el-form-item>
        <div class="items">
          <div class="items__head">
            <strong>路径项目</strong>
            <el-button size="small" @click="addPathwayItem">添加</el-button>
          </div>
          <div v-for="(item, index) in pathwayForm.items" :key="index" class="items__row">
            <el-select v-model="item.category" style="width: 160px">
              <el-option v-for="category in ITEM_CATEGORIES" :key="category" :label="pathwayItemCategoryLabel(category)" :value="category" />
            </el-select>
            <el-input v-model="item.title" placeholder="标题" />
            <el-input-number v-model="item.offsetHours" :min="0" />
            <el-input-number v-model="item.dueOffsetHours" :min="0" :value-on-clear="null" placeholder="时限" />
            <el-checkbox v-model="item.required">必做</el-checkbox>
            <span v-if="item.condition" class="hint">已保留触发条件</span>
            <span v-if="item.action" class="hint">已保留标准动作</span>
            <el-input
              :model-value="itemJson(item.condition)"
              type="textarea"
              :rows="2"
              placeholder="condition JSON"
              @change="onConditionChange(item, $event)"
            />
            <el-input
              :model-value="itemJson(item.action)"
              type="textarea"
              :rows="2"
              placeholder="action JSON"
              @change="onActionChange(item, $event)"
            />
            <el-button :disabled="index === 0" @click="moveItem(index, -1)">上移</el-button>
            <el-button :disabled="index === pathwayForm.items.length - 1" @click="moveItem(index, 1)">下移</el-button>
            <el-button type="danger" link @click="pathwayForm.items.splice(index, 1)">删除</el-button>
          </div>
        </div>
        <el-button type="primary" :loading="cfg.saving.value" :disabled="cfg.saving.value" @click="submitPathway">保存</el-button>
      </el-form>
    </el-drawer>

    <el-drawer class="config-modal" v-model="layoutOpen" :title="layoutTitle" size="760px">
      <el-alert
        v-if="layoutNeedsReview"
        title="首次维护请核对各病房的房型、楼层、性别与隔离配置"
        type="warning"
        show-icon
        :closable="false"
        style="margin-bottom: 12px"
      />
      <CanvasBedMap
        floor="3F"
        :beds="layoutCadBeds"
        active-filter="ALL"
        :ai-recommended-map="new Map()"
        :critical-bed-nos="new Set()"
        :allergy-bed-nos="new Set()"
        config-mode
      />
      <p class="hint">在院和已预约床位不能删除，也不能改成停用或维护。未再提交的空闲床位会逻辑停用。</p>
      <div v-for="(room, roomIndex) in layoutForm.rooms" :key="roomIndex" class="room">
        <div class="room__head">
          <el-input v-model="room.roomNo" placeholder="病房号" style="width: 120px" />
          <el-select v-model="room.roomTypeId" placeholder="房型" style="width: 180px">
            <el-option v-for="type in cfg.roomTypes.value" :key="type.roomTypeId" :label="type.typeName" :value="type.roomTypeId" />
          </el-select>
          <el-input v-model="room.floorNo" placeholder="楼层" style="width: 90px" />
          <el-select v-model="room.genderRestriction" style="width: 120px">
            <el-option v-for="item in GENDER" :key="item" :label="labelOf(item)" :value="item" />
          </el-select>
          <el-select v-model="room.isolationLevel" style="width: 140px">
            <el-option v-for="item in ISOLATION" :key="item" :label="labelOf(item)" :value="item" />
          </el-select>
          <el-button type="danger" link @click="removeLayoutRoom(roomIndex)">移除病房</el-button>
        </div>
        <div v-for="(bed, bedIndex) in room.beds" :key="bedIndex" class="bed">
          <el-tag v-if="bed.protectedBed" type="danger">{{ bedStatusLabel(bed.liveStatus) }}</el-tag>
          <el-input v-model="bed.bedCode" :disabled="bed.protectedBed" placeholder="床位号" style="width: 140px" />
          <el-select v-model="bed.bedType" :disabled="bed.protectedBed" style="width: 140px">
            <el-option v-for="item in BED_TYPES" :key="item" :label="labelOf(item)" :value="item" />
          </el-select>
          <el-select v-model="bed.status" :disabled="bed.protectedBed" style="width: 160px">
            <el-option v-for="item in BED_STATUS" :key="item" :label="bedStatusLabel(item)" :value="item" />
          </el-select>
          <el-button type="danger" link :disabled="bed.protectedBed" @click="removeLayoutBed(room, bedIndex)">删除</el-button>
        </div>
        <el-button size="small" @click="addLayoutBed(room)">加床位</el-button>
      </div>
      <el-button style="margin-top: 12px" @click="addLayoutRoom">加病房</el-button>
      <div style="margin-top: 16px">
        <el-button type="primary" :loading="cfg.saving.value" :disabled="cfg.saving.value" @click="submitLayout">提交布局</el-button>
      </div>
    </el-drawer>
</template>
