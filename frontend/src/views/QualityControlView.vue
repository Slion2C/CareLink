<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import AppShell from '@/components/AppShell.vue'
import { filterQcRows, qcKpis, qcMatchLabel, qcReturnBlockedReason, useQualityControl, type QcRow } from '@/composables/useQualityControl'
import { safeMessage } from '@/composables/clinicalAsync'
import { useRolePermissions } from '@/composables/useRolePermissions'

const router = useRouter()
const qc = useQualityControl()
const { canQcReturnEmr } = useRolePermissions()
const filter = reactive({ status: '', keyword: '', onlyConflicts: false })
const visible = computed(() => filterQcRows(qc.rows.value, filter))
const kpis = computed(() => qcKpis(qc.rows.value))
const matchLabel = computed(() => qcMatchLabel(visible.value.length))
const returnOpen = ref(false)
const reason = ref('')
const active = ref<QcRow | null>(null)

onMounted(() => {
  void qc.reload()
})

function openRecord(row: QcRow) {
  void router.push({
    path: '/emr',
    query: { category: 'INPATIENT', encounterId: row.encounterId, recordId: row.recordId },
  })
}

function askReturn(row: QcRow) {
  active.value = row
  reason.value = ''
  returnOpen.value = true
}

async function submitReturn() {
  const blocked = qcReturnBlockedReason(reason.value)
  if (blocked || !active.value) {
    if (blocked) {
      safeMessage('warning', blocked)
    }
    return
  }
  try {
    const updated = await qc.returnRecord(active.value, reason.value)
    if (updated) {
      returnOpen.value = false
    }
  } catch (error) {
    safeMessage('error', error instanceof Error ? error.message : '质控退回失败')
  }
}
</script>

<template>
  <AppShell title="质控看板">
    <el-row :gutter="12">
      <el-col :span="4"><el-statistic title="总数" :value="kpis.total" /></el-col>
      <el-col :span="5"><el-statistic title="待审签" :value="kpis.pendingSign" /></el-col>
      <el-col :span="5"><el-statistic title="质控退回" :value="kpis.returned" /></el-col>
      <el-col :span="5"><el-statistic title="未解冲突" :value="kpis.unresolved" /></el-col>
      <el-col :span="5"><el-statistic title="已归档" :value="kpis.archived" /></el-col>
    </el-row>
    <div class="toolbar">
      <el-select v-model="filter.status" clearable placeholder="状态">
        <el-option label="草稿" value="DRAFT" />
        <el-option label="待审签" value="PENDING_SIGN" />
        <el-option label="已签名" value="SIGNED" />
        <el-option label="质控退回" value="RETURNED_QC" />
        <el-option label="已归档" value="ARCHIVED" />
      </el-select>
      <el-input v-model="filter.keyword" placeholder="住院号、患者、病历号或标题" />
      <el-checkbox v-model="filter.onlyConflicts">只看未解冲突</el-checkbox>
      <span>{{ matchLabel }}</span>
      <el-button @click="qc.reload()">刷新</el-button>
    </div>
    <el-alert v-if="qc.notice.value" type="success" :title="qc.notice.value" />
    <el-alert v-if="qc.errorMessage.value" type="error" :title="qc.errorMessage.value" />
    <el-table v-loading="qc.loading.value" :data="visible">
      <el-table-column prop="inpatientNo" label="住院号" />
      <el-table-column prop="title" label="病历" />
      <el-table-column prop="status" label="状态" />
      <el-table-column prop="unresolvedConflicts" label="未解冲突" />
      <el-table-column label="操作">
        <template #default="{ row }">
          <el-button link @click="openRecord(row)">打开</el-button>
          <el-button v-if="canQcReturnEmr && (row.status === 'SIGNED' || row.status === 'ARCHIVED')" link @click="askReturn(row)">质控退回</el-button>
        </template>
      </el-table-column>
    </el-table>
    <el-dialog v-model="returnOpen" title="质控退回">
      <el-input v-model="reason" type="textarea" placeholder="退回原因必填" />
      <template #footer>
        <el-button type="primary" @click="submitReturn">确认退回</el-button>
      </template>
    </el-dialog>
  </AppShell>
</template>

<style scoped>
.toolbar { display: flex; gap: 8px; margin: 12px 0; flex-wrap: wrap; }
</style>
