<script setup lang="ts">
import type { WorkbenchHomeCtx } from '@/components/workbench/workbenchHomeContext'

const props = defineProps<{ ctx: WorkbenchHomeCtx }>()
const {
  todos,
  handleTodoClick,
  quickModules,
  router,
  WorkbenchDashboard,
  workbench,
  navBeds,
} = props.ctx
</script>

<template>
        <aside class="side-column">
          <section class="section-card todo-card">
            <div class="side-card-head">
              <span class="eyebrow">临床待办</span>
              <h3>临床待办与快捷入口</h3>
            </div>
            <div class="todo-list">
              <button
                v-for="todo in todos"
                :key="todo.key"
                type="button"
                class="todo-row"
                :class="{ active: todo.count > 0 }"
                @click="handleTodoClick(todo.key)"
              >
                <span class="todo-main">
                  <strong>{{ todo.label }}</strong>
                  <small>{{ todo.hint }}</small>
                </span>
                <span class="todo-count calm-mono">{{ todo.count }}</span>
                <span class="todo-arrow" aria-hidden="true">→</span>
              </button>
            </div>
            <div v-if="quickModules.length" class="quick-chips">
              <el-button
                v-for="module in quickModules"
                :key="module.key"
                size="small"
                plain
                @click="router.push(module.path)"
              >
                {{ module.label }}
              </el-button>
            </div>
          </section>

          <WorkbenchDashboard
            :in-hospital="workbench.inHospitalCount.value"
            :pre-admission="workbench.preAdmissionCount.value"
            :pending-accept="workbench.pendingAcceptCount.value"
            :empty-beds="workbench.emptyBedCount.value"
            :encounters="workbench.encounters.value"
            :ward-beds="workbench.wardBeds.value"
            :can-open-beds="navBeds"
            @open-beds="router.push('/beds')"
          />
        </aside>
</template>
