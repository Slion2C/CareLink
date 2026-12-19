<template>
  <div class="admin-config-page">
    <div class="section-card">
      <div class="section-title">
        <span>病历模板 / 临床路径 / 病区规则与 RAG 知识库</span>
        <span class="badge badge-info">深色侧栏 · h160 智慧青管理端主题</span>
      </div>
      <div class="section-body">
        <el-tabs v-model="tab">
          <el-tab-pane label="全部配置项" name="all" />
          <el-tab-pane label="病历模板" name="tpl" />
          <el-tab-pane label="临床路径" name="cp" />
          <el-tab-pane label="病区字典" name="ward" />
          <el-tab-pane label="RAG 知识库与 Skill" name="rag" />
        </el-tabs>

        <template v-if="tab !== 'rag'">
          <table class="proto-table" style="margin-top: 8px">
            <thead>
              <tr>
                <th>配置名称</th>
                <th>编码</th>
                <th>版本</th>
                <th>适用范围</th>
                <th>状态</th>
                <th>更新时间</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="c in filtered" :key="c.id">
                <td><strong>{{ c.name }}</strong></td>
                <td class="mono">{{ c.code }}</td>
                <td class="mono">{{ c.version }}</td>
                <td>{{ c.scope }}</td>
                <td>
                  <span class="badge" :class="c.status === 'ACTIVE' ? 'badge-success' : 'badge-warning'">
                    {{ c.status }}
                  </span>
                </td>
                <td class="mono">{{ c.updatedAt }}</td>
              </tr>
            </tbody>
          </table>
        </template>

        <template v-else>
          <div class="rag-admin-grid">
            <!-- 左侧：在线检索测试（先读 Skill/Abstract 粗筛，再混合检索） -->
            <div class="rag-test-box">
              <div class="box-title">
                <strong>分层 RAG 检索测试台</strong>
                <span class="badge badge-accent">模拟 Chroma · 预留 Rerank</span>
              </div>
              <div class="quick-row">
                <el-button size="small" text type="primary" @click="ragQuery = '血清钾 6.8 危急值，氯化钾静脉补钾能否继续执行？'">
                  测试高钾拦截
                </el-button>
                <el-button size="small" text type="primary" @click="ragQuery = '社区获得性肺炎青霉素过敏，莫西沙星替代方案'">
                  测试过敏换药
                </el-button>
                <el-button size="small" text type="primary" @click="ragQuery = '病程记录写体温正常但护理单实测 38.9 跨源冲突'">
                  测试病历冲突
                </el-button>
                <el-button size="small" text type="warning" @click="ragQuery = '某种完全不相关的太空医学设备故障'">
                  测试降级兜底
                </el-button>
              </div>
              <el-input
                v-model="ragQuery"
                size="small"
                clearable
                placeholder="输入一句临床问题，测试 Skill/Abstract 粗筛与混合检索命中效果"
              />
              <div style="margin-top: 8px; display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
                <el-radio-group v-model="ragMode" size="small">
                  <el-radio-button value="GUIDELINE_RULE">规范/指南（设阈值降级）</el-radio-button>
                  <el-radio-button value="CASE_HISTORY">病例/病史（Top-5 不清空）</el-radio-button>
                </el-radio-group>
              </div>
              <RagTracePanel :trace="testTrace" title="实时检索追踪结果" />
            </div>

            <!-- 右侧：ClinicalSkill 与知识库切片概览 -->
            <div class="rag-meta-col">
              <div class="box-title">
                <strong>已注册 ClinicalSkill（{{ skills.length }}）</strong>
              </div>
              <div class="skill-card-list">
                <div v-for="sk in skills" :key="sk.id" class="sk-card">
                  <div class="sk-top">
                    <strong>{{ sk.name }}</strong>
                    <span class="badge badge-info mono">Top-{{ sk.topK }} / ≥{{ sk.minScore }}</span>
                  </div>
                  <div class="sk-abs">{{ sk.abstract }}</div>
                  <div class="sk-tags">
                    <span v-for="sc in sk.ragScope" :key="sc" class="badge badge-neutral mono">{{ sc }}</span>
                  </div>
                </div>
              </div>
            </div>
          </div>

          <div style="margin-top: 16px">
            <div class="box-title" style="margin-bottom: 8px">
              <strong>知识库文档与 Abstract 索引清单（{{ chunks.length }} 条切片）</strong>
              <span class="mono" style="font-size: 11px; color: var(--muted)">后续后端接入 Chroma 0.5.23 + Reranker</span>
            </div>
            <table class="proto-table">
              <thead>
                <tr>
                  <th>文档名称</th>
                  <th>类型</th>
                  <th>轻量 Abstract 索引</th>
                  <th>风险标签</th>
                  <th>权威度</th>
                  <th>版本 / 更新</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="ch in chunks" :key="ch.id">
                  <td><strong>{{ ch.docTitle }}</strong></td>
                  <td><span class="badge badge-neutral mono">{{ ch.sourceType }}</span></td>
                  <td style="max-width: 340px; font-size: 12px">{{ ch.index.abstract }}</td>
                  <td>
                    <div style="display: flex; flex-wrap: wrap; gap: 4px">
                      <span v-for="rt in ch.index.riskTags || []" :key="rt" class="badge badge-warning">{{ rt }}</span>
                    </div>
                  </td>
                  <td class="mono">{{ ch.authority.toFixed(2) }}</td>
                  <td class="mono" style="font-size: 11.5px">{{ ch.index.version }} · {{ ch.index.updatedAt }}</td>
                </tr>
              </tbody>
            </table>
          </div>
        </template>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import RagTracePanel from '@/components/RagTracePanel.vue'
import { useInpatientApi } from '@/composables/useInpatient'
import { CLINICAL_SKILLS, RAG_KNOWLEDGE_CHUNKS, runHierarchicalRag } from '@/mock/ragKnowledgeBase'
import type { AdminConfigItem } from '@/types'

const api = useInpatientApi()
const tab = ref('all')
const configs = ref<AdminConfigItem[]>([])
const skills = CLINICAL_SKILLS
const chunks = RAG_KNOWLEDGE_CHUNKS
const ragQuery = ref('血清钾 6.8 危急值，氯化钾静脉补钾能否继续执行？')
const ragMode = ref<'GUIDELINE_RULE' | 'CASE_HISTORY'>('GUIDELINE_RULE')

const testTrace = computed(() =>
  runHierarchicalRag(ragQuery.value, {
    mode: ragMode.value,
    topK: ragMode.value === 'CASE_HISTORY' ? 5 : 3,
  }),
)

const filtered = computed(() => {
  if (tab.value === 'tpl') return configs.value.filter((c) => c.code.startsWith('TPL_'))
  if (tab.value === 'cp') return configs.value.filter((c) => c.code.startsWith('CP_'))
  if (tab.value === 'ward') return configs.value.filter((c) => c.code.startsWith('WARD_'))
  return configs.value
})

onMounted(async () => {
  configs.value = await api.getAdminConfigs()
})
</script>

<style scoped>
.rag-admin-grid {
  display: grid;
  grid-template-columns: minmax(0, 1.35fr) minmax(260px, 1fr);
  gap: 14px;
  margin-top: 8px;
}
@media (max-width: 1000px) {
  .rag-admin-grid { grid-template-columns: 1fr; }
}
.rag-test-box, .rag-meta-col {
  padding: 12px 14px;
  border-radius: 10px;
  border: 1px solid var(--border);
  background: var(--bg);
}
.box-title {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  margin-bottom: 8px;
  font-size: 13px;
}
.quick-row { display: flex; flex-wrap: wrap; gap: 4px; margin-bottom: 8px; }
.skill-card-list { display: flex; flex-direction: column; gap: 8px; }
.sk-card {
  padding: 9px 10px;
  border-radius: 8px;
  border: 1px solid var(--border);
  background: var(--surface);
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.sk-top { display: flex; justify-content: space-between; align-items: center; gap: 6px; font-size: 12.5px; }
.sk-abs { font-size: 11.5px; color: var(--muted); line-height: 1.4; }
.sk-tags { display: flex; flex-wrap: wrap; gap: 4px; }
</style>
