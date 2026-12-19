<template>
  <div class="floor-hub">
    <!-- 顶部楼层切换、统计与图层滤镜 -->
    <div class="section-card" style="margin-bottom: 14px">
      <div class="hub-toolbar">
        <div class="toolbar-left">
          <el-radio-group v-model="activeFloor" size="small">
            <el-radio-button value="3F">3F · 呼吸三病区</el-radio-button>
            <el-radio-button value="4F">4F · 呼吸二病区（隔离/重症）</el-radio-button>
          </el-radio-group>

          <div class="kpi-strip">
            <button
              v-for="f in filterItems"
              :key="f.key"
              type="button"
              class="kpi-chip"
              :class="{ active: activeFilter === f.key, [`chip-${f.tone}`]: true }"
              @click="activeFilter = f.key"
            >
              <span class="kpi-dot" :class="`dot-${f.tone}`"></span>
              <span>{{ f.label }}</span>
              <strong class="mono">{{ f.count }}</strong>
            </button>
          </div>
        </div>

        <el-space size="small" wrap>
          <el-radio-group v-model="boardMode" size="small">
            <el-radio-button value="operate">运行视图</el-radio-button>
            <el-radio-button value="config">房间配置</el-radio-button>
          </el-radio-group>
          <el-button v-if="boardMode === 'config'" size="small" type="warning" plain @click="resetFloorLayout">
            恢复默认布局
          </el-button>
          <el-switch v-if="boardMode === 'operate'" v-model="showNurseZones" active-text="责任分区" size="small" />
          <el-switch v-if="boardMode === 'operate'" v-model="simulateConflict" active-text="模拟抢床冲突" size="small" />
          <el-button v-if="boardMode === 'operate'" type="primary" size="small" :loading="recLoading" @click="runAiRecommend">
            {{ aiRecommendedMap.size ? '重新 AI 推荐' : 'AI 推荐空床' }}
          </el-button>
          <el-button v-if="aiRecommendedMap.size && boardMode === 'operate'" size="small" text @click="clearAiHighlight">
            清除高亮
          </el-button>
          <el-button size="small" @click="waitingPoolVisible = true">虚拟待床池 ({{ virtualWaitingList.length }})</el-button>
          <el-button size="small" @click="extraVisible = true">临时加床审批</el-button>
          <el-button v-if="archivedExtraBeds.length" size="small" text @click="archiveVisible = true">归档加床 ({{ archivedExtraBeds.length }})</el-button>
        </el-space>
      </div>
    </div>

    <!-- 主平面图与非遮挡侧边详情分栏容器 -->
    <div class="floor-split">
      <div class="section-card floor-canvas-card">
      <div class="floor-meta-bar">
        <div class="floor-title">
          <strong>{{ currentFloorInfo.title }}</strong>
          <span class="floor-sub">{{ currentFloorInfo.subtitle }}</span>
        </div>
        <div class="legend-row">
          <span class="legend-item"><i class="leg-box leg-AVAILABLE"></i>空床可用</span>
          <span class="legend-item"><i class="leg-box leg-OCCUPIED"></i>占用中</span>
          <span class="legend-item"><i class="leg-box leg-RESERVED"></i>已预留</span>
          <span class="legend-item"><i class="leg-box leg-CLEANING"></i>消毒中</span>
          <span class="legend-item"><i class="leg-box leg-MAINTENANCE"></i>维护</span>
          <span class="legend-item"><i class="leg-box leg-EXTRA"></i>临时加床</span>
        </div>
      </div>

      <div v-if="boardMode === 'config'" class="config-banner">
        <span>
          <strong>房间配置模式已开启：</strong>直接点击 CAD 平面图上的任意病房即可修改编制人数（1–4）、房型、性别与隔离属性，保存后自动写入本地持久化（刷新页面长期保留）。
        </span>
      </div>

      <!-- Canvas 2D CAD 建筑平面图 -->
      <CanvasBedMap
        :floor="activeFloor"
        :beds="currentBeds"
        :active-filter="activeFilter"
        :selected-bed-id="selectedBed?.id"
        :ai-recommended-map="aiRecommendedMap"
        :critical-bed-nos="criticalBedNos"
        :allergy-bed-nos="allergyBedNos"
        :locked-bed-ids="lockedBedIds"
        :virtual-waiting-count="virtualWaitingList.length"
        :config-mode="boardMode === 'config'"
        :selected-room-no="selectedRoomNo"
        :room-capacities="currentRoomCapacities"
        :show-nurse-zones="showNurseZones"
        :nurse-zone-map="nurseZoneMap"
        @select-bed="openBedDrawer"
        @open-waiting-pool="waitingPoolVisible = true"
        @select-room="openRoomConfig"
      />

      <!-- AI 推荐摘要提示条 -->
      <div v-if="aiRecommendedMap.size" class="ai-banner">
        <div>
          <strong>AI 已在平面图高亮 {{ aiRecommendedMap.size }} 张推荐空床</strong>
          <span style="margin-left: 8px; font-size: 12px; color: var(--muted)">
            已通过性别与隔离硬约束过滤，请直接点击带脉冲边框的床位确认预留（不会自动写入）。
          </span>
        </div>
        <el-button size="small" text @click="clearAiHighlight">关闭</el-button>
      </div>
    </div>

      <!-- 右侧非遮挡联动床位详情面板（与 CAD 平面图并排，不遮挡任何床位） -->
      <aside v-if="drawerVisible && selectedBed" class="section-card bed-side-panel">
        <div class="side-panel-header">
          <strong>{{ drawerTitle }}</strong>
          <el-button size="small" text @click="drawerVisible = false">关闭 ×</el-button>
        </div>
        <div class="drawer-body side-panel-body">
        <div class="drawer-head-card">
          <div style="display: flex; justify-content: space-between; align-items: center">
            <strong class="mono" style="font-size: 16px">{{ selectedBed.roomNo }}室 · {{ selectedBed.bedCode }}床</strong>
            <span class="badge" :class="bedBadgeClass(selectedBed.status)">{{ bedStatusLabel(selectedBed.status) }}</span>
          </div>
          <div class="drawer-meta mono">
            {{ selectedBed.wardName }} · {{ selectedBed.roomType }} · {{ selectedBed.genderLimit }} · 隔离：{{ selectedBed.isolationLevel }} · ¥{{ selectedBed.dailyFee }}/日 · 乐观锁 v{{ selectedBed.lockVersion }}
          </div>
        </div>

        <!-- AI 推荐依据 -->
        <div v-if="selectedAiCandidate" class="drawer-block drawer-ai">
          <strong>AI 推荐得分：{{ selectedAiCandidate.score }} 分（硬约束已通过）</strong>
          <ul class="reason-list">
            <li v-for="(r, i) in selectedAiCandidate.reasons" :key="i">{{ r }}</li>
          </ul>
          <el-button
            v-if="selectedBed.status === 'AVAILABLE'"
            type="primary"
            size="small"
            style="margin-top: 10px; width: 100%"
            @click="confirmReserve(selectedBed)"
          >
            护士长确认预留此床（{{ simulateConflict ? '将模拟抢床冲突' : '乐观锁校验' }}）
          </el-button>
        </div>

        <!-- 已占用：联动患者全业务 -->
        <template v-if="selectedBed.status === 'OCCUPIED'">
          <div v-if="bedHasCritical(selectedBed)" class="drawer-block drawer-crit">
            <strong>⚠ 当前存在未签收危急值</strong>
            <p style="font-size: 12px; margin-top: 4px">
              {{ criticalSummary(selectedBed) }}，请点击顶栏红色预警条限时处置并写入病程。
            </p>
          </div>

          <div class="drawer-block">
            <div class="block-label">患者安全快照</div>
            <div class="kv-grid">
              <div><span>患者姓名</span><strong>{{ selectedBed.patientName }}</strong></div>
              <div><span>住院号</span><strong class="mono">{{ selectedBed.admissionNo || '—' }}</strong></div>
              <div><span>护理等级</span><strong>{{ bedNursingLevel(selectedBed) }}</strong></div>
              <div>
                <span>过敏史</span>
                <strong :style="bedPatientAllergy(selectedBed) ? 'color: var(--danger)' : ''">
                  {{ bedPatientAllergy(selectedBed) || '无记录' }}
                </strong>
              </div>
            </div>
          </div>

          <div class="drawer-block">
            <div class="block-label">从本床位直达关联业务</div>
            <div class="quick-links">
              <el-button type="primary" plain @click="jumpToPatient('emr')">结构化病历 / 质控</el-button>
              <el-button plain @click="jumpToPatient('orders')">医嘱校对 / AI 意图</el-button>
              <el-button plain @click="router.push({ path: '/inpatient/nursing/tasks', query: { bedCode: selectedBed.bedCode } })">护理任务与双核</el-button>
              <el-button plain @click="jumpToPatient('archives')">留痕与归档日志</el-button>
              <el-button plain @click="jumpToPatient('discharge')">多类型出院结算</el-button>
              <el-button type="warning" plain @click="openTransfer(selectedBed)">发起转床</el-button>
              <el-button v-if="selectedBed.bedType === 'EXTRA'" type="danger" plain @click="simulateExtraDischarge(selectedBed)">模拟出院并转消毒</el-button>
            </div>
          </div>
          <div v-if="otherRoomBeds(selectedBed).length" class="drawer-block">
            <div class="block-label">隔离 / 包房锁床</div>
            <p style="font-size: 12px; color: var(--muted); margin-bottom: 8px">
              一键锁定同房其余 {{ otherRoomBeds(selectedBed).length }} 张床位（隔离或保护性包房），画布将显示锁标并禁止 AI 推荐。
            </p>
            <el-button size="small" :type="isRoomLocked(selectedBed) ? 'default' : 'warning'" style="width: 100%" @click="toggleRoomLock(selectedBed)">
              {{ isRoomLocked(selectedBed) ? '解除同房锁床' : '一键锁定同房其余空床' }}
            </el-button>
          </div>
        </template>

        <!-- 空床：预留与维护 -->
        <template v-else-if="selectedBed.status === 'AVAILABLE'">
          <div class="drawer-block">
            <div class="block-label">快速排床 / 预留</div>
            <p style="font-size: 12px; color: var(--muted); margin-bottom: 10px">
              {{ lockedBedIds.has(selectedBed.id) ? '当前床位已被同房隔离/包房锁定，解除锁床后方可排床。' : (selectedBed.note || '当前为空床状态，可预留给候床患者或切换为维护状态。') }}
            </p>
            <el-button
              v-if="!selectedAiCandidate && !lockedBedIds.has(selectedBed.id)"
              type="primary"
              style="width: 100%; margin-bottom: 8px"
              @click="confirmReserve(selectedBed)"
            >
              预留给候床患者（赵海峰）
            </el-button>
            <el-button v-if="lockedBedIds.has(selectedBed.id)" type="warning" style="width: 100%; margin-bottom: 8px" @click="unlockSingleBed(selectedBed)">
              解除本床隔离锁定
            </el-button>
            <el-button style="width: 100%" @click="toggleMaintenance(selectedBed)">设为维护停用</el-button>
          </div>
        </template>

        <!-- 已预留：释放或确认入住 -->
        <template v-else-if="selectedBed.status === 'RESERVED'">
          <div class="drawer-block">
            <div class="block-label">预留管理</div>
            <p style="font-size: 13px; margin-bottom: 6px">预留对象：<strong>{{ selectedBed.patientName }}</strong></p>
            <p v-if="selectedBed.reserveExpireMinutes" style="font-size: 12px; color: var(--warning); margin-bottom: 12px">
              剩余 {{ selectedBed.reserveExpireMinutes }} 分钟，超时将自动释放床位。
            </p>
            <el-space style="width: 100%" direction="vertical" fill>
              <el-button type="primary" @click="confirmCheckIn(selectedBed)">确认患者到院入住（转 OCCUPIED）</el-button>
              <el-button type="danger" plain @click="handleRelease(selectedBed)">释放预留（转空床）</el-button>
            </el-space>
          </div>
        </template>

        <!-- 消毒中 / 维护中 -->
        <template v-else>
          <div class="drawer-block">
            <div class="block-label">周转处理</div>
            <p style="font-size: 12px; color: var(--muted); margin-bottom: 12px">
              {{ selectedBed.note || '消毒/维护完成前，AI 推荐将自动过滤此床。' }}
            </p>
            <el-button type="success" style="width: 100%" @click="markBedCleanDone(selectedBed)">
              {{ selectedBed.status === 'CLEANING' ? '完成终末消毒（恢复空床）' : '解除维护（恢复空床）' }}
            </el-button>
          </div>
        </template>

        <!-- 临时加床撤销归档闭环 -->
        <div v-if="selectedBed.bedType === 'EXTRA' && (selectedBed.status === 'AVAILABLE' || selectedBed.status === 'CLEANING')" class="drawer-block" style="border-color: var(--warning)">
          <div class="block-label">加床生命周期 · 撤销归档</div>
          <p style="font-size: 12px; color: var(--muted); margin-bottom: 10px">
            已出院/空置的临时加床不会物理删除，撤销后将从平面图收回并写入归档台账（保留病历与计费追溯）。
          </p>
          <el-button type="danger" plain style="width: 100%" @click="archiveExtraBed(selectedBed)">
            撤销加床并归档（保留历史记录）
          </el-button>
        </div>
        </div>
      </aside>
    </div>

    <!-- 转床弹窗 -->
    <el-dialog v-model="transferVisible" title="发起床位转出（原床自动转终末消毒）" width="430px">
      <p style="font-size: 13px; margin-bottom: 12px">
        将 <strong>{{ transferFrom?.bedCode }}床（{{ transferFrom?.patientName }}）</strong> 转至当前楼层空床：
      </p>
      <el-select v-model="transferToId" style="width: 100%" placeholder="选择目标空床">
        <el-option
          v-for="b in availableBeds"
          :key="b.id"
          :label="`${b.bedCode}（${b.roomType} · ${b.genderLimit} · ¥${b.dailyFee}/日）`"
          :value="b.id"
        />
      </el-select>
      <template #footer>
        <el-button @click="transferVisible = false">取消</el-button>
        <el-button type="primary" :disabled="!transferToId" @click="submitTransfer">确认转床</el-button>
      </template>
    </el-dialog>

    <!-- 临时加床审批 -->
    <el-dialog v-model="extraVisible" title="临时加床审批（禁止直接修改普通床）" width="480px">
      <el-alert
        v-if="needsSecondaryReview"
        type="warning"
        show-icon
        :closable="false"
        style="margin-bottom: 12px"
        :title="`已达病区加床上限（${extraBedCount} / ${EXTRA_BED_CAP} 张），本次须由科主任 / 主任医师（CHIEF）二次审批（SECONDARY_REVIEW）`"
      />
      <el-alert
        v-else
        type="info"
        show-icon
        :closable="false"
        style="margin-bottom: 12px"
        :title="`当前临时加床 ${extraBedCount} / ${EXTRA_BED_CAP} 张，护士长（HEAD_NURSE）审批即可放行`"
      />
      <el-form label-width="116px">
        <el-form-item label="目标病房"><el-input v-model="extraForm.roomNo" /></el-form-item>
        <el-form-item label="加床日费用"><el-input-number v-model="extraForm.dailyFee" :min="0" /></el-form-item>
        <el-form-item v-if="needsSecondaryReview" label="二次审批人 (CHIEF)">
          <el-input v-model="extraForm.secondaryApprovedBy" placeholder="请输入科主任/主任医师姓名，如：王德海" />
        </el-form-item>
        <el-form-item label="审批原因"><el-input v-model="extraForm.reason" type="textarea" :rows="3" /></el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="extraVisible = false">取消</el-button>
        <el-button :type="needsSecondaryReview ? 'warning' : 'primary'" @click="submitExtraBed">
          {{ needsSecondaryReview ? '提交 SECONDARY_REVIEW 二次审批并加床' : '确认批准加床' }}
        </el-button>
      </template>
    </el-dialog>

    <!-- 虚拟待床池弹窗 -->
    <el-dialog v-model="waitingPoolVisible" title="虚拟待床池（待分配实体床患者）" width="560px">
      <el-empty v-if="!virtualWaitingList.length" description="当前无虚拟待床患者" />
      <div v-else style="display: flex; flex-direction: column; gap: 10px">
        <div
          v-for="w in virtualWaitingList"
          :key="w.id"
          style="display: flex; justify-content: space-between; align-items: center; gap: 12px; padding: 10px 12px; border: 1px solid var(--border); border-radius: 8px"
        >
          <div>
            <strong>{{ w.patientName }}</strong>
            <span class="mono" style="margin-left: 8px; font-size: 12px; color: var(--muted)">{{ w.gender }} · {{ w.diagnosis }}</span>
            <div style="font-size: 11px; color: var(--muted); margin-top: 2px">{{ w.source }} · 等候 {{ w.waitMinutes }} min</div>
          </div>
          <el-button size="small" type="primary" :disabled="!availableBeds.length" @click="assignWaitingPatient(w)">
            一键分配空床
          </el-button>
        </div>
      </div>
    </el-dialog>

    <!-- 已撤销加床归档台账 -->
    <el-dialog v-model="archiveVisible" title="已撤销加床归档记录（不可物理删除）" width="580px">
      <el-table :data="archivedExtraBeds" size="small">
        <el-table-column prop="bedCode" label="原床号" width="90" />
        <el-table-column prop="roomNo" label="病房" width="75" />
        <el-table-column prop="dailyFee" label="日费用" width="80" />
        <el-table-column prop="archivedAt" label="归档时间" width="150" />
        <el-table-column prop="reason" label="说明" />
      </el-table>
    </el-dialog>

    <!-- 房间编制与床位配置抽屉（CAD 平面图配置模式） -->
    <el-drawer v-model="roomConfigDrawerVisible" :title="`房间配置 · ${selectedRoomNo || ''}室`" size="400px">
      <el-form v-if="selectedRoomNo" label-width="96px">
        <el-form-item label="房间编号">
          <span class="mono" style="font-weight: 700">{{ activeFloor }} · {{ selectedRoomNo }}室</span>
        </el-form-item>
        <el-form-item label="房型">
          <el-select v-model="roomConfigForm.roomType" style="width: 100%">
            <el-option value="单人间" label="单人间" />
            <el-option value="双人间" label="双人间" />
            <el-option value="三人间" label="三人间" />
            <el-option value="四人监护间" label="四人监护间" />
          </el-select>
        </el-form-item>
        <el-form-item label="编制床位数">
          <el-input-number v-model="roomConfigForm.capacity" :min="1" :max="4" />
          <div style="font-size: 11px; color: var(--muted); margin-top: 4px">
            当前已有 {{ currentRoomActualBedsCount }} 张床；增加将自动生成空床，缩减时若尾部床位占用/预留将拦截保存。
          </div>
        </el-form-item>
        <el-form-item label="性别限制">
          <el-radio-group v-model="roomConfigForm.genderLimit" size="small">
            <el-radio-button value="男">男</el-radio-button>
            <el-radio-button value="女">女</el-radio-button>
            <el-radio-button value="不限">不限</el-radio-button>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="隔离级别">
          <el-select v-model="roomConfigForm.isolationLevel" style="width: 100%">
            <el-option value="无" label="无（普通病房）" />
            <el-option value="接触隔离" label="接触隔离" />
            <el-option value="飞沫隔离" label="飞沫隔离" />
            <el-option value="空气隔离" label="空气隔离（负压）" />
          </el-select>
        </el-form-item>
        <el-form-item label="默认日费用">
          <el-input-number v-model="roomConfigForm.defaultDailyFee" :min="0" :step="10" />
        </el-form-item>
        <el-form-item>
          <el-space>
            <el-button type="primary" @click="saveRoomConfig">保存并持久化</el-button>
            <el-button @click="roomConfigDrawerVisible = false">取消</el-button>
          </el-space>
        </el-form-item>
      </el-form>
    </el-drawer>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import CanvasBedMap from '@/components/CanvasBedMap.vue'
import { useInpatientApi } from '@/composables/useInpatient'
import { useInpatientContextStore } from '@/stores/inpatientContext'
import type { AdmissionRecord, BedCandidate, BedInfo, BedStatus, CriticalValueAlert, NursingTask } from '@/types'

const api = useInpatientApi()
const route = useRoute()
const router = useRouter()
const ctx = useInpatientContextStore()

const showNurseZones = ref(true)
const nursingTasks = ref<NursingTask[]>([])

const activeFloor = ref<'3F' | '4F'>('3F')
const activeFilter = ref<string>('ALL')
const simulateConflict = ref(false)

const beds3F = ref<BedInfo[]>([])
// 4F 演示数据（负压隔离 + 重症监护床位，纯前端展示切换）
const beds4F = ref<BedInfo[]>([
  { id: 'f4-01', wardName: '呼吸二病区', roomNo: '401', bedCode: '04-01', bedType: 'FORMAL', roomType: '单人间', genderLimit: '不限', isolationLevel: '空气隔离', dailyFee: 320, status: 'AVAILABLE', lockVersion: 1 },
  { id: 'f4-02', wardName: '呼吸二病区', roomNo: '402', bedCode: '04-02', bedType: 'FORMAL', roomType: '单人间', genderLimit: '不限', isolationLevel: '飞沫隔离', dailyFee: 280, status: 'OCCUPIED', lockVersion: 2, patientName: '陈国良', admissionNo: 'IP20261218015', note: '负压隔离' },
  { id: 'f4-03', wardName: '呼吸二病区', roomNo: '403', bedCode: '04-03', bedType: 'FORMAL', roomType: '双人间', genderLimit: '男', isolationLevel: '接触隔离', dailyFee: 180, status: 'RESERVED', lockVersion: 1, reserveExpireMinutes: 12, patientName: '急诊绿通-07' },
  { id: 'f4-04', wardName: '呼吸二病区', roomNo: '403', bedCode: '04-04', bedType: 'FORMAL', roomType: '双人间', genderLimit: '男', isolationLevel: '接触隔离', dailyFee: 180, status: 'AVAILABLE', lockVersion: 1 },
  { id: 'f4-05', wardName: '呼吸二病区', roomNo: '404', bedCode: '04-05', bedType: 'FORMAL', roomType: '双人间', genderLimit: '女', isolationLevel: '无', dailyFee: 140, status: 'CLEANING', lockVersion: 3, note: '空气消毒机运行中' },
  { id: 'f4-06', wardName: '呼吸二病区', roomNo: '404', bedCode: '04-06', bedType: 'FORMAL', roomType: '双人间', genderLimit: '女', isolationLevel: '无', dailyFee: 140, status: 'MAINTENANCE', lockVersion: 2, note: '中心供氧阀检修' },
])

const admissions = ref<AdmissionRecord[]>([])
const criticalValues = ref<CriticalValueAlert[]>([])
const pendingVerifyOrdersCount = ref(0)
const pendingTasksCount = ref(0)

const recLoading = ref(false)
const aiRecommendedMap = ref<Map<string, BedCandidate>>(new Map())

const drawerVisible = ref(false)
const selectedBed = ref<BedInfo | null>(null)

const transferVisible = ref(false)
const transferFrom = ref<BedInfo | null>(null)
const transferToId = ref('')

const extraVisible = ref(false)
const EXTRA_BED_CAP = 2
const extraBedCount = computed(() => beds3F.value.filter((b) => b.bedType === 'EXTRA').length)
const needsSecondaryReview = computed(() => extraBedCount.value >= EXTRA_BED_CAP)
const extraForm = reactive({
  roomNo: '301',
  dailyFee: 60,
  reason: '正式床已满，急诊患者需临时收治并记录加床标识。',
  secondaryApprovedBy: '王德海（科主任·CHIEF）',
})

// 隔离 / 包房锁床集合
const lockedBedIds = ref<Set<string>>(new Set())

// 虚拟待床池（护士站旁可点击区域）
interface WaitingPatient {
  id: string
  patientName: string
  gender: string
  diagnosis: string
  source: string
  waitMinutes: number
}
const waitingPoolVisible = ref(false)
const virtualWaitingList = ref<WaitingPatient[]>([
  { id: 'wp-1', patientName: '赵海峰', gender: '男', diagnosis: '社区获得性肺炎（重症倾向）', source: '急诊留观转入', waitMinutes: 42 },
  { id: 'wp-2', patientName: '林秀兰', gender: '女', diagnosis: 'COPD 急性加重', source: '门诊住院证', waitMinutes: 18 },
])

// 已撤销加床归档台账（禁止物理删除）
interface ArchivedExtraBed {
  id: string
  bedCode: string
  roomNo: string
  dailyFee: number
  archivedAt: string
  reason: string
}
const archiveVisible = ref(false)
const archivedBedIds = ref<Set<string>>(new Set())
const archivedExtraBeds = ref<ArchivedExtraBed[]>([])

function otherRoomBeds(bed: BedInfo) {
  return currentBeds.value.filter((b) => b.roomNo === bed.roomNo && b.id !== bed.id)
}
function isRoomLocked(bed: BedInfo) {
  const others = otherRoomBeds(bed)
  return others.length > 0 && others.some((b) => lockedBedIds.value.has(b.id))
}
function toggleRoomLock(bed: BedInfo) {
  const next = new Set(lockedBedIds.value)
  const others = otherRoomBeds(bed)
  if (isRoomLocked(bed)) {
    others.forEach((b) => next.delete(b.id))
    lockedBedIds.value = next
    ElMessage.success(`已解除 ${bed.roomNo}室 其余床位锁床状态`)
  } else {
    let count = 0
    others.forEach((b) => {
      if (b.status === 'AVAILABLE' || b.status === 'RESERVED') {
        next.add(b.id)
        count += 1
      }
    })
    lockedBedIds.value = next
    if (count > 0) {
      ElMessage.warning(`已锁定 ${bed.roomNo}室 其余 ${count} 张床位（隔离/包房模式，禁止 AI 推荐）`)
    } else {
      ElMessage.info(`${bed.roomNo}室 无其余空床可锁定`)
    }
  }
}
function unlockSingleBed(bed: BedInfo) {
  const next = new Set(lockedBedIds.value)
  next.delete(bed.id)
  lockedBedIds.value = next
  ElMessage.success(`已解除 ${bed.bedCode} 床隔离锁定`)
}
function assignWaitingPatient(w: WaitingPatient) {
  const target = availableBeds.value[0]
  if (!target) {
    ElMessage.warning('当前楼层暂无未锁定的可用空床')
    return
  }
  target.status = 'RESERVED'
  target.patientName = `${w.patientName}（待入科）`
  target.reserveExpireMinutes = 30
  target.lockVersion += 1
  virtualWaitingList.value = virtualWaitingList.value.filter((x) => x.id !== w.id)
  waitingPoolVisible.value = false
  ElMessage.success(`已将 ${w.patientName} 从虚拟待床池分配至 ${target.bedCode} 床（预留 30 min）`)
}
function simulateExtraDischarge(bed: BedInfo) {
  bed.status = 'CLEANING'
  bed.patientName = undefined
  bed.admissionNo = undefined
  bed.note = '加床患者已出院，终末消毒完成后可撤销归档'
  bed.lockVersion += 1
  ElMessage.info(`${bed.bedCode}（临时加床）已办理出院并转消毒，完成后可撤销归档`)
}
function archiveExtraBed(bed: BedInfo) {
  const now = new Date()
  const stamp = `${now.getFullYear()}-${String(now.getMonth() + 1).padStart(2, '0')}-${String(now.getDate()).padStart(2, '0')} ${String(now.getHours()).padStart(2, '0')}:${String(now.getMinutes()).padStart(2, '0')}`
  archivedExtraBeds.value.unshift({
    id: bed.id,
    bedCode: bed.bedCode,
    roomNo: bed.roomNo,
    dailyFee: bed.dailyFee,
    archivedAt: stamp,
    reason: '出院/空置后撤销归档，保留病历与计费追溯',
  })
  const next = new Set(archivedBedIds.value)
  next.add(bed.id)
  archivedBedIds.value = next
  drawerVisible.value = false
  selectedBed.value = null
  ElMessage.success(`已撤销并归档加床 ${bed.bedCode}，平面图已收回该槽位`)
}

const currentBeds = computed(() =>
  (activeFloor.value === '3F' ? beds3F.value : beds4F.value).filter((b) => !archivedBedIds.value.has(b.id)),
)
const availableBeds = computed(() =>
  currentBeds.value.filter((b) => b.status === 'AVAILABLE' && !lockedBedIds.value.has(b.id)),
)
const pendingAdmissionsCount = computed(() => admissions.value.filter((a) => a.status === 'SUBMITTED').length)
const criticalBedNos = computed(
  () => new Set(criticalValues.value.filter((c) => c.status === 'UNACKED' && c.admissionNo).map((c) => c.admissionNo)),
)
const allergyBedNos = computed(
  () => new Set(admissions.value.filter((a) => a.allergies?.length).map((a) => a.admissionNo)),
)

const currentFloorInfo = computed(() =>
  activeFloor.value === '3F'
    ? { title: '3F 呼吸与危重症三病区 · 平面图', subtitle: '北排 301–303 室 / 南排 304–305 室 · 中央护士站岛台' }
    : { title: '4F 呼吸二病区（负压隔离区）· 平面图', subtitle: '含空气/飞沫/接触隔离单间与检修床位演示' },
)

const groupedRooms = computed(() => {
  const map = new Map<string, { roomNo: string; roomType: string; genderLimit: string; isolation: string; beds: BedInfo[] }>()
  for (const b of currentBeds.value) {
    if (!map.has(b.roomNo)) {
      map.set(b.roomNo, {
        roomNo: b.roomNo,
        roomType: b.roomType,
        genderLimit: b.genderLimit,
        isolation: b.isolationLevel,
        beds: [],
      })
    }
    map.get(b.roomNo)!.beds.push(b)
  }
  return Array.from(map.values()).sort((a, b) => a.roomNo.localeCompare(b.roomNo))
})

const northRooms = computed(() => groupedRooms.value.slice(0, Math.ceil(groupedRooms.value.length / 2)))
const southRooms = computed(() => groupedRooms.value.slice(Math.ceil(groupedRooms.value.length / 2)))

const filterItems = computed(() => {
  const list = currentBeds.value
  return [
    { key: 'ALL', label: '全部', tone: 'neutral', count: list.length },
    { key: 'AVAILABLE', label: '空床', tone: 'success', count: list.filter((b) => b.status === 'AVAILABLE').length },
    { key: 'OCCUPIED', label: '占用', tone: 'accent', count: list.filter((b) => b.status === 'OCCUPIED').length },
    { key: 'RESERVED', label: '预留', tone: 'info', count: list.filter((b) => b.status === 'RESERVED').length },
    { key: 'TURNOVER', label: '消毒/维护', tone: 'muted', count: list.filter((b) => b.status === 'CLEANING' || b.status === 'MAINTENANCE').length },
    { key: 'CRITICAL', label: '危急值', tone: 'danger', count: list.filter((b) => bedHasCritical(b)).length },
    { key: 'SPECIAL', label: '隔离/加床', tone: 'warning', count: list.filter((b) => b.bedType === 'EXTRA' || b.isolationLevel !== '无').length },
  ]
})

const selectedAiCandidate = computed(() => (selectedBed.value ? aiRecommendedMap.value.get(selectedBed.value.id) || null : null))
const drawerTitle = computed(() => (selectedBed.value ? `床位详情与联动 · ${selectedBed.value.bedCode}` : '床位详情'))

function bedHasCritical(bed: BedInfo) {
  return Boolean(bed.admissionNo && criticalValues.value.some((c) => c.status === 'UNACKED' && c.admissionNo === bed.admissionNo))
}
function criticalSummary(bed: BedInfo) {
  const c = criticalValues.value.find((x) => x.status === 'UNACKED' && x.admissionNo === bed.admissionNo)
  return c ? `${c.itemName} ${c.valueText}（已过 ${c.elapsedMinutes} 分钟）` : ''
}
function findAdm(bed: BedInfo) {
  return bed.admissionNo ? admissions.value.find((a) => a.admissionNo === bed.admissionNo) : undefined
}
function bedPatientAllergy(bed: BedInfo) {
  return findAdm(bed)?.allergies?.[0] || ''
}
function bedNursingLevel(bed: BedInfo) {
  return findAdm(bed)?.nursingLevel || 'II级'
}

function matchesFilter(bed: BedInfo) {
  const f = activeFilter.value
  if (f === 'ALL') return true
  if (f === 'TURNOVER') return bed.status === 'CLEANING' || bed.status === 'MAINTENANCE'
  if (f === 'CRITICAL') return bedHasCritical(bed)
  if (f === 'SPECIAL') return bed.bedType === 'EXTRA' || bed.isolationLevel !== '无'
  return bed.status === f
}

function bedStatusLabel(s: BedStatus) {
  return { AVAILABLE: '空床可用', RESERVED: '已预留', OCCUPIED: '占用中', CLEANING: '终末消毒中', MAINTENANCE: '维护停用' }[s]
}
function bedStatusShort(s: BedStatus) {
  return { AVAILABLE: '空床', RESERVED: '已预留', OCCUPIED: '占用', CLEANING: '消毒中', MAINTENANCE: '维护中' }[s]
}
function bedBadgeClass(s: BedStatus) {
  return { AVAILABLE: 'badge-success', RESERVED: 'badge-info', OCCUPIED: 'badge-accent', CLEANING: 'badge-neutral', MAINTENANCE: 'badge-danger' }[s]
}

// =================================================================
// 房间配置模式（CAD 平面图点选改人数 + localStorage 持久化）
// =================================================================
const STORAGE_PREFIX = 'cloudbrain:floorplan:v1:'
const boardMode = ref<'operate' | 'config'>('operate')
const selectedRoomNo = ref<string | null>(null)
const roomConfigDrawerVisible = ref(false)
const roomCapacities3F = ref<Record<string, number>>({})
const roomCapacities4F = ref<Record<string, number>>({})
const currentRoomCapacities = computed(() => (activeFloor.value === '3F' ? roomCapacities3F.value : roomCapacities4F.value))

const roomConfigForm = reactive({
  roomType: '双人间',
  capacity: 2,
  genderLimit: '不限' as '男' | '女' | '不限',
  isolationLevel: '无',
  defaultDailyFee: 120,
})

const currentRoomActualBedsCount = computed(() => {
  if (!selectedRoomNo.value) return 0
  return currentBeds.value.filter((b) => b.roomNo === selectedRoomNo.value).length
})

function persistFloorLayout(floor: '3F' | '4F') {
  try {
    const payload = {
      beds: floor === '3F' ? beds3F.value : beds4F.value,
      roomCapacities: floor === '3F' ? roomCapacities3F.value : roomCapacities4F.value,
      updatedAt: new Date().toISOString(),
    }
    localStorage.setItem(`${STORAGE_PREFIX}${floor}`, JSON.stringify(payload))
  } catch {
    // 忽略无痕模式或存储配额异常
  }
}

function restoreFloorLayout(floor: '3F' | '4F'): boolean {
  try {
    const raw = localStorage.getItem(`${STORAGE_PREFIX}${floor}`)
    if (!raw) return false
    const parsed = JSON.parse(raw)
    if (Array.isArray(parsed?.beds) && parsed.beds.length) {
      if (floor === '3F') {
        beds3F.value = parsed.beds
        roomCapacities3F.value = parsed.roomCapacities || {}
      } else {
        beds4F.value = parsed.beds
        roomCapacities4F.value = parsed.roomCapacities || {}
      }
      return true
    }
  } catch {
    return false
  }
  return false
}

function openRoomConfig(roomNo: string) {
  selectedRoomNo.value = roomNo
  const roomBeds = currentBeds.value.filter((b) => b.roomNo === roomNo)
  const first = roomBeds[0]
  if (!first) return
  const savedCap = currentRoomCapacities.value[roomNo]
  const inferredCap = first.roomType.includes('四人')
    ? 4
    : first.roomType.includes('三人')
      ? 3
      : first.roomType.includes('双人')
        ? 2
        : 1
  roomConfigForm.roomType = first.roomType
  roomConfigForm.capacity = Math.max(savedCap || inferredCap, roomBeds.length)
  roomConfigForm.genderLimit = (first.genderLimit as '男' | '女' | '不限') || '不限'
  roomConfigForm.isolationLevel = first.isolationLevel || '无'
  roomConfigForm.defaultDailyFee = first.dailyFee || 120
  roomConfigDrawerVisible.value = true
}

function saveRoomConfig() {
  if (!selectedRoomNo.value) return
  const roomNo = selectedRoomNo.value
  const listRef = activeFloor.value === '3F' ? beds3F : beds4F
  const capRef = activeFloor.value === '3F' ? roomCapacities3F : roomCapacities4F
  const targetCap = Math.min(4, Math.max(1, Number(roomConfigForm.capacity) || 1))
  const roomBeds = listRef.value.filter((b) => b.roomNo === roomNo && !archivedBedIds.value.has(b.id))

  // 缩容安全校验：尾部即将被停用的床位若处于占用或预留状态，拦截保存
  if (targetCap < roomBeds.length) {
    const toRemove = roomBeds.slice(targetCap)
    const busy = toRemove.filter((b) => b.status === 'OCCUPIED' || b.status === 'RESERVED')
    if (busy.length) {
      ElMessage.error(
        `无法缩减至 ${targetCap} 床：${busy.map((b) => b.bedCode).join('、')} 当前为占用或预留状态，请先转床或办理出院。`,
      )
      return
    }
    const removeIds = new Set(toRemove.map((b) => b.id))
    listRef.value = listRef.value.filter((b) => !removeIds.has(b.id))
  }

  // 同步更新房间内既有床位属性（房型、性别、隔离级别）
  listRef.value.forEach((b) => {
    if (b.roomNo === roomNo) {
      b.roomType = roomConfigForm.roomType
      b.genderLimit = roomConfigForm.genderLimit
      b.isolationLevel = roomConfigForm.isolationLevel
      b.lockVersion += 1
    }
  })

  // 扩容自动生成对应数量的标准空床
  const existingCount = listRef.value.filter((b) => b.roomNo === roomNo && !archivedBedIds.value.has(b.id)).length
  if (targetCap > existingCount) {
    const wardName = roomBeds[0]?.wardName || (activeFloor.value === '3F' ? '呼吸三病区' : '呼吸二病区')
    const floorPrefix = activeFloor.value === '3F' ? '03' : '04'
    for (let i = existingCount; i < targetCap; i++) {
      const seq = String(Math.floor(Math.random() * 80) + 20)
      const bedCode = `${floorPrefix}-${roomNo.slice(-1)}${i + 1}`
      listRef.value.push({
        id: `cfg-${activeFloor.value}-${roomNo}-${Date.now()}-${i}-${seq}`,
        wardName,
        roomNo,
        bedCode,
        bedType: 'FORMAL',
        roomType: roomConfigForm.roomType,
        genderLimit: roomConfigForm.genderLimit,
        isolationLevel: roomConfigForm.isolationLevel,
        dailyFee: roomConfigForm.defaultDailyFee,
        status: 'AVAILABLE',
        lockVersion: 1,
        note: '由护士长在 CAD 房间配置模式中新增',
      })
    }
  }

  capRef.value = { ...capRef.value, [roomNo]: targetCap }
  persistFloorLayout(activeFloor.value)
  roomConfigDrawerVisible.value = false
  ElMessage.success(`已保存 ${roomNo}室 配置（${targetCap} 人 · ${roomConfigForm.roomType}），已持久化至本地`)
}

async function resetFloorLayout() {
  localStorage.removeItem(`${STORAGE_PREFIX}${activeFloor.value}`)
  if (activeFloor.value === '3F') {
    roomCapacities3F.value = {}
    beds3F.value = await api.getBeds()
  } else {
    roomCapacities4F.value = {}
    beds4F.value = [
      { id: 'f4-01', wardName: '呼吸二病区', roomNo: '401', bedCode: '04-01', bedType: 'FORMAL', roomType: '单人间', genderLimit: '不限', isolationLevel: '空气隔离', dailyFee: 320, status: 'AVAILABLE', lockVersion: 1 },
      { id: 'f4-02', wardName: '呼吸二病区', roomNo: '402', bedCode: '04-02', bedType: 'FORMAL', roomType: '单人间', genderLimit: '不限', isolationLevel: '飞沫隔离', dailyFee: 280, status: 'OCCUPIED', lockVersion: 2, patientName: '陈国良', admissionNo: 'IP20261218015', note: '负压隔离' },
      { id: 'f4-03', wardName: '呼吸二病区', roomNo: '403', bedCode: '04-03', bedType: 'FORMAL', roomType: '双人间', genderLimit: '男', isolationLevel: '接触隔离', dailyFee: 180, status: 'RESERVED', lockVersion: 1, reserveExpireMinutes: 12, patientName: '急诊绿通-07' },
      { id: 'f4-04', wardName: '呼吸二病区', roomNo: '403', bedCode: '04-04', bedType: 'FORMAL', roomType: '双人间', genderLimit: '男', isolationLevel: '接触隔离', dailyFee: 180, status: 'AVAILABLE', lockVersion: 1 },
      { id: 'f4-05', wardName: '呼吸二病区', roomNo: '404', bedCode: '04-05', bedType: 'FORMAL', roomType: '双人间', genderLimit: '女', isolationLevel: '无', dailyFee: 140, status: 'CLEANING', lockVersion: 3, note: '空气消毒机运行中' },
      { id: 'f4-06', wardName: '呼吸二病区', roomNo: '404', bedCode: '04-06', bedType: 'FORMAL', roomType: '双人间', genderLimit: '女', isolationLevel: '无', dailyFee: 140, status: 'MAINTENANCE', lockVersion: 2, note: '中心供氧阀检修' },
    ]
  }
  selectedRoomNo.value = null
  roomConfigDrawerVisible.value = false
  ElMessage.success(`已恢复 ${activeFloor.value} 默认平面图布局`)
}

async function load() {
  const [b, adms, cvs, ords, tasks] = await Promise.all([
    api.getBeds(),
    api.getAdmissions(),
    api.getCriticalValues(),
    api.getOrders(),
    api.getNursingTasks(),
  ])
  if (!restoreFloorLayout('3F')) beds3F.value = b
  restoreFloorLayout('4F')
  admissions.value = adms
  criticalValues.value = cvs
  pendingVerifyOrdersCount.value = ords.filter((o) => o.status === 'PENDING_VERIFY').length
  nursingTasks.value = tasks
  pendingTasksCount.value = tasks.filter((t) => t.status === 'PENDING').length
  if (typeof route.query.bedCode === 'string' && route.query.bedCode) {
    focusBedByCode(route.query.bedCode)
  } else if (selectedBed.value) {
    const refreshed = currentBeds.value.find((x) => x.id === selectedBed.value?.id)
    if (refreshed) selectedBed.value = refreshed
  }
}

const nurseZoneMap = computed(() => {
  const calcTone = (nurseName: string): 'success' | 'accent' | 'danger' => {
    const active = nursingTasks.value.filter(
      (t) => t.assignee.includes(nurseName) && (t.status === 'PENDING' || t.status === 'IN_PROGRESS'),
    )
    let score = 0
    for (const t of active) {
      if (t.highRisk || /氯化钾|高危|去甲肾上腺素|输血/.test(t.title)) score += 32
      else if (/静滴|输液|泵/.test(t.title)) score += 18
      else if (/标本|采血|血气/.test(t.title)) score += 12
      else score += 8
    }
    if (score >= 55) return 'danger'
    if (score >= 28) return 'accent'
    return 'success'
  }
  const zA = { zoneLabel: 'A区', nurseName: '林晓雯', tone: calcTone('林晓雯') }
  const zB = { zoneLabel: 'B区', nurseName: '周雨桐', tone: calcTone('周雨桐') }
  const zC = { zoneLabel: 'C区', nurseName: '陈思佳', tone: calcTone('陈思佳') }
  return {
    '301': zA,
    '302': zA,
    '303': zC,
    '304': zB,
    '305': zB,
    '401': zC,
    '402': zC,
    '403': zA,
    '404': zB,
  }
})

function focusBedByCode(code: string) {
  let target = beds3F.value.find((b) => b.bedCode === code)
  if (target) {
    activeFloor.value = '3F'
  } else {
    target = beds4F.value.find((b) => b.bedCode === code)
    if (target) activeFloor.value = '4F'
  }
  if (target) {
    boardMode.value = 'operate'
    selectedBed.value = target
    drawerVisible.value = true
  }
}

watch(
  () => route.query.bedCode,
  (code) => {
    if (typeof code === 'string' && code) focusBedByCode(code)
  },
)

function openBedDrawer(bed: BedInfo) {
  selectedBed.value = bed
  drawerVisible.value = true
}

async function runAiRecommend() {
  recLoading.value = true
  try {
    if (activeFloor.value === '3F') {
      const list = await api.recommendBeds('男', '无')
      aiRecommendedMap.value = new Map(list.map((c) => [c.bedId, c]))
    } else {
      const picks = beds4F.value.filter((b) => b.status === 'AVAILABLE')
      aiRecommendedMap.value = new Map(
        picks.map((b, i) => [
          b.id,
          {
            bedId: b.id,
            bedCode: b.bedCode,
            wardName: b.wardName,
            roomType: b.roomType,
            dailyFee: b.dailyFee,
            score: 96 - i * 6,
            hardConstraintsPassed: true,
            lockVersion: b.lockVersion,
            reasons: [`隔离属性匹配（${b.isolationLevel}）`, '距中央护士站较近'],
          },
        ]),
      )
    }
    if (!aiRecommendedMap.value.size) {
      ElMessage.warning('当前楼层暂无满足硬约束的空床，可发起临时加床审批')
    } else {
      ElMessage.success(`已在平面图高亮 ${aiRecommendedMap.value.size} 张 AI 推荐床位`)
    }
  } finally {
    recLoading.value = false
  }
}

function clearAiHighlight() {
  aiRecommendedMap.value = new Map()
}

async function confirmReserve(bed: BedInfo) {
  try {
    if (activeFloor.value === '3F') {
      await api.reserveBed(bed.id, '赵海峰（待到院）', 'IP20261219014', bed.lockVersion, simulateConflict.value)
      await load()
    } else {
      if (simulateConflict.value) {
        bed.lockVersion += 1
        bed.status = 'RESERVED'
        bed.patientName = '并发占床（他科急诊）'
        throw new Error(`乐观锁冲突：${bed.bedCode} 床刚被他人预留，已刷新状态`)
      }
      bed.status = 'RESERVED'
      bed.lockVersion += 1
      bed.reserveExpireMinutes = 30
      bed.patientName = '赵海峰（待到院）'
    }
    clearAiHighlight()
    drawerVisible.value = false
    ElMessage.success(`已预留 ${bed.bedCode} 床（30 分钟超时自动释放）`)
  } catch (e: any) {
    ElMessage.error(e.message)
    await load()
  }
}

async function handleRelease(bed: BedInfo) {
  if (activeFloor.value === '3F') {
    await api.releaseBed(bed.id)
    await load()
  } else {
    bed.status = 'AVAILABLE'
    bed.patientName = undefined
    bed.reserveExpireMinutes = undefined
    bed.lockVersion += 1
  }
  drawerVisible.value = false
  ElMessage.success(`${bed.bedCode} 床预留已释放`)
}

function confirmCheckIn(bed: BedInfo) {
  bed.status = 'OCCUPIED'
  bed.admissionNo = bed.admissionNo || 'IP20261219014'
  bed.reserveExpireMinutes = undefined
  bed.lockVersion += 1
  ElMessage.success(`${bed.patientName} 已办理入科占床 ${bed.bedCode}`)
}

function toggleMaintenance(bed: BedInfo) {
  bed.status = 'MAINTENANCE'
  bed.note = '已手动停用维护，暂停参与 AI 推荐'
  bed.lockVersion += 1
  ElMessage.info(`${bed.bedCode} 已设为维护停用`)
}

function markBedCleanDone(bed: BedInfo) {
  bed.status = 'AVAILABLE'
  bed.note = '消毒/维护完成，可参与排床'
  bed.lockVersion += 1
  ElMessage.success(`${bed.bedCode} 已恢复为空床可用`)
}

function openTransfer(bed: BedInfo) {
  transferFrom.value = bed
  transferToId.value = availableBeds.value[0]?.id || ''
  transferVisible.value = true
}

async function submitTransfer() {
  if (!transferFrom.value || !transferToId.value) return
  if (activeFloor.value === '3F') {
    const res = await api.transferBed(transferFrom.value.id, transferToId.value)
    await load()
    ElMessage.success(`转床完成：转入 ${res.to.bedCode}，原床 ${res.from.bedCode} 转终末消毒`)
  } else {
    const to = beds4F.value.find((b) => b.id === transferToId.value)
    if (to) {
      to.status = 'OCCUPIED'
      to.patientName = transferFrom.value.patientName
      to.admissionNo = transferFrom.value.admissionNo
      transferFrom.value.status = 'CLEANING'
      transferFrom.value.patientName = undefined
      transferFrom.value.admissionNo = undefined
      ElMessage.success(`转床完成：转入 ${to.bedCode}，原床转终末消毒`)
    }
  }
  transferVisible.value = false
  drawerVisible.value = false
}

async function submitExtraBed() {
  try {
    const level = needsSecondaryReview.value ? 'SECONDARY_REVIEW' : 'HEAD_NURSE'
    await api.createExtraBed(
      extraForm.roomNo,
      extraForm.reason,
      extraForm.dailyFee,
      level,
      needsSecondaryReview.value ? extraForm.secondaryApprovedBy : undefined,
    )
    extraVisible.value = false
    activeFloor.value = '3F'
    await load()
    ElMessage.success(
      level === 'SECONDARY_REVIEW'
        ? `已通过 SECONDARY_REVIEW 二次审批（${extraForm.secondaryApprovedBy}），临时加床已添加到平面图`
        : '临时加床审批通过（HEAD_NURSE），已添加到平面图对应病房',
    )
  } catch (e: any) {
    ElMessage.error(e?.message || '临时加床审批失败')
  }
}

function jumpToPatient(section: 'emr' | 'orders' | 'archives' | 'discharge') {
  if (!selectedBed.value?.admissionNo) return
  const adm = findAdm(selectedBed.value)
  ctx.setPatient({
    admissionNo: selectedBed.value.admissionNo,
    patientName: selectedBed.value.patientName || '',
    wardName: selectedBed.value.wardName,
    bedCode: selectedBed.value.bedCode,
    diagnosis: adm?.diagnosis || '在院观察',
    allergies: adm?.allergies || [],
  })
  const bedCode = selectedBed.value.bedCode
  drawerVisible.value = false
  router.push({
    path: `/inpatient/patients/${selectedBed.value.admissionNo}/${section}`,
    query: section === 'discharge' || section === 'archives' ? { bedCode, from: 'bed' } : undefined,
  })
}

onMounted(load)
</script>

<style scoped>
.hub-toolbar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 12px;
  padding: 12px 18px;
}
.toolbar-left { display: flex; align-items: center; flex-wrap: wrap; gap: 12px; }
.kpi-strip { display: flex; flex-wrap: wrap; gap: 6px; }
.kpi-chip {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 4px 10px;
  border-radius: 999px;
  border: 1px solid var(--border);
  background: var(--surface);
  font-size: 12px;
  color: var(--fg);
  transition: all 0.15s;
}
.kpi-chip:hover { border-color: var(--accent); }
.kpi-chip.active { background: var(--accent-soft); border-color: var(--accent); color: var(--accent); }
.kpi-dot { width: 7px; height: 7px; border-radius: 50%; }
.dot-neutral { background: var(--muted); }
.dot-success { background: var(--success); }
.dot-accent { background: var(--accent); }
.dot-info { background: var(--info); }
.dot-muted { background: oklch(68% 0.01 160); }
.dot-danger { background: var(--danger); }
.dot-warning { background: var(--warning); }

.floor-split {
  display: flex;
  align-items: stretch;
  gap: 14px;
  width: 100%;
  min-width: 0;
}
.floor-canvas-card { margin-bottom: 0; flex: 1; min-width: 0; box-sizing: border-box; overflow: hidden; }
.bed-side-panel {
  width: 340px;
  flex-shrink: 0;
  margin-bottom: 0;
  display: flex;
  flex-direction: column;
  max-height: 700px;
  overflow: hidden;
  border-color: color-mix(in oklch, var(--accent) 45%, var(--border));
}
.side-panel-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 12px 16px;
  border-bottom: 1px solid var(--border);
  background: color-mix(in oklch, var(--accent-soft) 45%, var(--surface));
  font-size: 13px;
}
.side-panel-body {
  padding: 14px 16px;
  overflow-y: auto;
  flex: 1;
}
@media (max-width: 1100px) {
  .floor-split { flex-direction: column; }
  .bed-side-panel { width: 100%; max-height: none; }
}
.floor-meta-bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px 14px;
  padding: 12px 16px;
  border-bottom: 1px solid var(--border);
  box-sizing: border-box;
  width: 100%;
}
.config-banner {
  padding: 9px 16px;
  font-size: 12px;
  color: var(--accent);
  background: var(--accent-soft);
  border-bottom: 1px solid color-mix(in oklch, var(--accent) 28%, var(--border));
}
.floor-title { display: flex; align-items: baseline; flex-wrap: wrap; gap: 6px 10px; min-width: 0; }
.floor-sub { font-size: 12px; color: var(--muted); }
.legend-row { display: flex; flex-wrap: wrap; gap: 6px 12px; font-size: 11px; color: var(--muted); }
.legend-item { display: inline-flex; align-items: center; gap: 5px; white-space: nowrap; }
.leg-box { display: inline-block; width: 12px; height: 9px; border-radius: 2px; border: 1px solid var(--border); }
.leg-AVAILABLE { background: var(--success-soft); border-color: var(--success); }
.leg-OCCUPIED { background: var(--accent-soft); border-color: var(--accent); }
.leg-RESERVED { background: var(--info-soft); border-color: var(--info); }
.leg-CLEANING { background: var(--fg-soft); border-color: var(--muted); }
.leg-MAINTENANCE { background: var(--danger-soft); border-color: var(--danger); }
.leg-EXTRA { background: var(--warning-soft); border-style: dashed; border-color: var(--warning); }

.floor-scroll { overflow-x: auto; padding: 18px; background: var(--bg); }
.floor-plan {
  min-width: 920px;
  display: grid;
  gap: 14px;
  padding: 16px;
  border: 2px solid var(--border);
  border-radius: 16px;
  background: var(--surface);
}

.ward-row {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(250px, 1fr));
  gap: 14px;
}

.room-box {
  position: relative;
  border: 1.5px solid var(--border);
  border-radius: 12px;
  padding: 12px;
  background: color-mix(in oklch, var(--bg) 55%, var(--surface));
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.room-iso {
  border-color: color-mix(in oklch, var(--danger) 45%, var(--border));
  background: color-mix(in oklch, var(--danger) 3%, var(--surface));
}
.room-door {
  position: absolute;
  bottom: -2px;
  left: 50%;
  transform: translateX(-50%);
  width: 34px;
  height: 4px;
  background: var(--surface);
  border-left: 2px solid var(--accent);
  border-right: 2px solid var(--accent);
}
.room-door-top { bottom: auto; top: -2px; }

.room-header { display: flex; justify-content: space-between; align-items: center; gap: 6px; }
.room-title { display: flex; align-items: baseline; gap: 6px; font-size: 13px; }
.room-type { font-size: 11px; color: var(--muted); }
.room-tags { display: flex; align-items: center; gap: 4px; }
.gender-tag { font-size: 10px; padding: 1px 6px; border-radius: 999px; background: var(--fg-soft); color: var(--muted); }
.g-男 { background: var(--info-soft); color: var(--info); }
.g-女 { background: color-mix(in oklch, var(--danger) 10%, transparent); color: var(--danger); }
.iso-mini { font-size: 10px; padding: 1px 6px; }

.room-beds { display: grid; gap: 10px; }
.beds-col-1 { grid-template-columns: 1fr; }
.beds-col-2 { grid-template-columns: repeat(2, 1fr); }
.beds-col-3 { grid-template-columns: repeat(3, 1fr); }

/* 长方形可视化床位 */
.bed-rect {
  position: relative;
  display: flex;
  align-items: stretch;
  min-height: 78px;
  border-radius: 8px;
  border: 1.5px solid var(--border);
  background: var(--surface);
  padding: 0;
  overflow: hidden;
  text-align: left;
  transition: transform 0.15s, box-shadow 0.15s, opacity 0.2s, border-color 0.15s;
}
.bed-rect:hover { transform: translateY(-2px); box-shadow: var(--shadow-md); }
.bed-pillow { width: 10px; flex-shrink: 0; background: var(--border); }
.bed-inner { flex: 1; padding: 8px 10px; display: flex; flex-direction: column; justify-content: space-between; min-width: 0; }

.bed-AVAILABLE { border-color: color-mix(in oklch, var(--success) 55%, var(--border)); background: color-mix(in oklch, var(--success) 6%, var(--surface)); }
.bed-AVAILABLE .bed-pillow { background: var(--success); }

.bed-OCCUPIED { border-color: color-mix(in oklch, var(--accent) 55%, var(--border)); background: color-mix(in oklch, var(--accent) 7%, var(--surface)); }
.bed-OCCUPIED .bed-pillow { background: var(--accent); }

.bed-RESERVED { border-color: color-mix(in oklch, var(--info) 55%, var(--border)); background: color-mix(in oklch, var(--info) 7%, var(--surface)); }
.bed-RESERVED .bed-pillow { background: var(--info); }

.bed-CLEANING { background: var(--fg-soft); border-style: dashed; }
.bed-CLEANING .bed-pillow { background: var(--muted); }

.bed-MAINTENANCE { border-color: color-mix(in oklch, var(--danger) 45%, var(--border)); background: color-mix(in oklch, var(--danger) 5%, var(--surface)); }
.bed-MAINTENANCE .bed-pillow { background: var(--danger); }

.bed-extra { border-style: dashed; }
.bed-dimmed { opacity: 0.25; }
.bed-selected { outline: 2px solid var(--accent); outline-offset: 2px; }
.bed-critical { border-color: var(--danger) !important; box-shadow: 0 0 0 2px color-mix(in oklch, var(--danger) 22%, transparent); }

@keyframes aiPulse {
  0%, 100% { box-shadow: 0 0 0 0 color-mix(in oklch, var(--accent) 45%, transparent); }
  50% { box-shadow: 0 0 0 5px color-mix(in oklch, var(--accent) 12%, transparent); }
}
.bed-ai-pick {
  opacity: 1 !important;
  border-color: var(--accent) !important;
  border-width: 2px;
  animation: aiPulse 1.6s infinite;
}

.bed-row-top { display: flex; justify-content: space-between; align-items: center; gap: 4px; }
.bed-code { font-size: 11px; color: var(--muted); font-weight: 600; }
.bed-main-label { font-size: 14px; font-weight: 700; color: var(--fg); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.bed-sub-label { font-size: 10px; color: var(--muted); }

.flag-badge { font-size: 10px; padding: 1px 5px; border-radius: 4px; font-weight: 600; }
.flag-crit { background: var(--danger); color: #fff; }
.flag-extra { background: var(--warning-soft); color: var(--warning); }
.flag-allergy { background: var(--danger-soft); color: var(--danger); }
.ai-score { font-size: 10px; padding: 1px 5px; border-radius: 4px; background: var(--accent); color: #fff; font-weight: 600; }

/* 中央走廊与护士站 */
.corridor-band {
  display: grid;
  grid-template-columns: 96px 1fr 310px 1fr 96px;
  gap: 10px;
  align-items: center;
  padding: 10px 12px;
  border-radius: 10px;
  background: color-mix(in oklch, var(--accent) 4%, var(--bg));
  border: 1px dashed var(--border);
}
.facility-box {
  display: grid;
  place-items: center;
  padding: 8px 6px;
  border-radius: 8px;
  border: 1px solid var(--border);
  background: var(--surface);
  font-size: 12px;
  color: var(--fg);
  text-align: center;
}
.facility-box small { font-size: 10px; color: var(--muted); }
.facility-dirty { background: var(--fg-soft); }
.corridor-lane { text-align: center; font-size: 11px; color: var(--muted); letter-spacing: 0.04em; }

.nurse-station-island {
  padding: 10px 14px;
  border-radius: 12px;
  border: 1.5px solid var(--accent);
  background: var(--surface);
  box-shadow: var(--shadow-sm);
}
.island-title { display: flex; align-items: center; justify-content: center; gap: 6px; color: var(--accent); font-size: 13px; margin-bottom: 6px; }
.island-stats { display: flex; justify-content: space-between; gap: 6px; }
.island-link {
  flex: 1;
  padding: 4px 6px;
  border-radius: 6px;
  background: var(--bg);
  font-size: 11px;
  color: var(--fg);
  text-align: center;
  transition: background 0.15s;
}
.island-link:hover { background: var(--accent-soft); color: var(--accent); }

.ai-banner {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 10px 18px;
  border-top: 1px solid var(--border);
  background: var(--accent-light);
  font-size: 13px;
}

.drawer-body { padding: 18px; display: grid; gap: 14px; }
.drawer-head-card { padding: 12px 14px; border-radius: 10px; background: var(--bg); border: 1px solid var(--border); }
.drawer-meta { font-size: 11px; color: var(--muted); margin-top: 4px; line-height: 1.5; }
.drawer-block { padding: 12px 14px; border-radius: 10px; border: 1px solid var(--border); background: var(--surface); }
.drawer-ai { background: var(--accent-light); border-color: color-mix(in oklch, var(--accent) 45%, var(--border)); }
.drawer-crit { background: color-mix(in oklch, var(--danger) 7%, var(--surface)); border-color: color-mix(in oklch, var(--danger) 40%, var(--border)); }
.block-label { font-size: 12px; font-weight: 600; color: var(--muted); margin-bottom: 8px; }
.kv-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 10px; font-size: 12px; }
.kv-grid div { display: flex; flex-direction: column; gap: 2px; }
.kv-grid span { color: var(--muted); font-size: 11px; }
.quick-links { display: grid; grid-template-columns: 1fr 1fr; gap: 8px; }
.quick-links .el-button { margin-left: 0 !important; }
.reason-list { margin: 6px 0 0 18px; font-size: 12px; }
</style>
