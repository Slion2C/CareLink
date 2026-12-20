# AGENTS.md

> 适用于 **OpenCode / Antigravity (AGY) / Grok** 等所有接入本仓库的 AI 编程 Agent。所有回复、评审说明与文档变更统一使用简体中文。

## 1. 项目定位与事实源索引（Source of Truth）

- **项目与分工**：CareLink 大三实训项目 · **沈组（`shen` 分支）负责住院病历助手（住院域）**，对应模块化单体应用 `inpatient-emr-service` 与独立 MySQL schema `inpatient_emr`（38 张表）。余组负责挂号系统与公共基础能力；李组负责处方（暂未并入首期联合契约）。
- **契约优先级（高 → 低，严禁拍脑袋发明字段、状态码或跨组路径）**：
  1. `main` 分支 `docs/余沈两组联合设计/`（跨组路径 `COM/R0/PAY-C/AI`、整数错误码与总表字典的最高准绳；可用 `git show main:docs/余沈两组联合设计/<文件>` 查阅）。
  2. `T4-3_住院病历助手_设计文档/T4-3_住院病历助手_交接文档.md`（v1.3 单文件主入口：38 张表、类定义、111 端点、100 个 DTO）。
  3. `T4-3_住院病历助手_设计文档/database/inpatient_emr_schema.sql` 与 `inpatient_emr_v1_3_joint_migration.sql`（DDL 事实源）。
  4. `T4-3_住院病历助手_设计文档/docs/T4-3_v1_1_前后端契约与业务规则定稿.md` 与 `docs/T4-3_统一技术栈.md`（枚举、7 角色 RBAC、6 项业务规则与技术栈基线）。
- **现有目录边界**：
  - `T4-3_住院病历助手_设计文档/`：已对齐 v1.3 的设计文档包；除非契约变更，开发代码时不顺手改动 Word/PDF。
  - `inpatient-emr-prototype/`：Vue 3.5 前端交互参考原型（仅作 UI/Mock 参考，正式工程代码独立建目录）。
  - 正式工程脚手架建立后（如 `backend/`、`frontend/`），可在对应子目录补充局部 `AGENTS.md` 覆盖细粒度规则（遵循最近优先原则）。

---

## 2. 多 Agent 协作分工与 Herdr 统一视图协同

本仓库采用 **AGY + Grok + OpenCode** 三角职责隔离模式，在 **Herdr 统一视图（同一 Workspace / Tab 的多个 Pane）** 内通过 `herdr` skill 在目标 Pane 处于 `idle` / `done` 状态时进行跨 Pane 调度与交接。

### 2.1 三角角色与独占权（Single Owner）

| 角色 | 核心职责 | 独占权（其他角色不得越权） | 明确禁止 |
| --- | --- | --- | --- |
| **AGY（Antigravity）**<br/>计划、测试与总控 | 需求拆解、契约核对、制定小步计划、编写验收/契约/核心状态机/回归测试、最终全量验收、仲裁分歧 | **唯一 Git `commit`/`push`/PR 权**、**唯一契约/文档/依赖变更审批权**、**最终放行权** | 不得跳过 OpenCode 审查直接合入大范围业务改动 |
| **Grok**<br/>编码实现与修复 | 严格按 AGY 计划与 v1.3 契约编写业务代码、把红灯测试跑绿、补充局部辅助单测、按 OpenCode 审查意见修复缺陷、定位 Bug 根因 | **业务代码主力编写权** | **严禁删改 AGY 的验收/契约测试断言来凑通过**；禁止私自发明字段/状态码、私自新增依赖、私自 `commit`/`push` |
| **OpenCode**<br/>独立 Code Review | 只读审查 Grok 的改动 diff：核查契约一致性、7 角色/病区越权、并发乐观锁与幂等、医疗/财务安全红线、测试覆盖与坏味道 | **审查结论权**（`APPROVE` / `REQUEST_CHANGES`） | **只审不直接改业务代码**（保持审查独立性；最多提供局部 patch 建议） |

### 2.2 标准闭环、测试分层与 Bug 分工

1. **标准开发闭环**：
   `AGY 查契约 + 出计划/验收标准（核心规则先落红灯测试）` → `Grok 编码实现并自测跑绿` → `OpenCode 分级审查` →（存在 `BLOCKER`/`MAJOR`）`Grok 按条修复 → OpenCode 复审` → `AGY 实跑全量验证 + 更新进度 + Git 提交`。
2. **审查分级门禁**：
   - `BLOCKER`：契约偏离、越权/医疗安全/财务红线违背、数据破坏 → **必须修复**；
   - `MAJOR`：逻辑缺陷、并发/幂等漏洞、核心规则缺测 → **必须修复**；
   - `MINOR`：命名/可读性/注释微调 → 可顺手修或记录后续优化。
   - 若 Grok 对某条意见有技术异议，不得忽略或擅自跳过，须写明依据交由 **AGY 裁决**。
3. **测试分层归属**：AGY 负责契约测试、核心状态机测试、越权/异常边界与回归测试；Grok 负责让测试通过并补充内部工具方法单测。
4. **Bug 排错分工**：AGY 复现并先补失败回归测试 → Grok 按系统化排错定位根因并修复 → OpenCode 复核无副作用与边界遗漏。
5. **跨 Agent 极简交接单**：
   - **AGY → Grok（任务单）**：目标端点/表编号 + 允许修改范围 + 禁止触碰文件 + 必过测试命令；
   - **Grok → OpenCode（交付单）**：改动文件清单 + 关键实现说明 + 自测命令与输出 + 已知边界；
   - **OpenCode → AGY/Grok（审查单）**：`APPROVE` / `REQUEST_CHANGES` + 按 `BLOCKER/MAJOR/MINOR` 列出 `文件:行号` 与修复要求。

### 2.3 Herdr 统一视图跨 Pane `idle` 协同规范

当各 Agent 运行在同一 Herdr Workspace / Tab 的不同 Pane 内时，跨 Pane 调度必须严格遵守 `herdr` skill 规则：

1. **环境前置检查**：执行任何 `herdr` 控制命令前先确认当前处于 Herdr 托管环境（PowerShell：`$env:HERDR_ENV -eq "1"`；bash：`test "${HERDR_ENV:-}" = 1`）；非 Herdr 环境不得尝试控制外部会话。
2. **统一视图发现与命名**：
   - 先通过 `herdr agent list` 与 `herdr pane list --workspace "$HERDR_WORKSPACE_ID"` 从 JSON 输出读取真实 `pane_id` 与存活 agent 名称（禁止凭侧边栏顺序猜测 ID）。
   - 如需在同一 Tab 内拉起缺失的同级 Pane，使用 `--current --cwd "$PWD" --no-focus`（保持统一视图与当前焦点不被打断），Agent 命名使用唯一小写标识（正则 `[a-z][a-z0-9_-]{0,31}`，建议：`agy-lead`、`grok-coder`、`opencode-reviewer`）。
3. **`idle` / `done` 状态门禁（空闲再派发）**：
   - 派发前先执行 `herdr agent get <agent-name>` 检查生命周期状态：
     - **`idle` 或 `done`**：就绪，可直接下发交接单：`herdr agent prompt <agent-name> "<交接单内容>" --wait --timeout 180000`；
     - **`working`**：目标 Pane 正在执行中，**禁止直接打断或重复塞 Prompt**，先等待其落稳：`herdr agent wait <agent-name> --timeout 180000`；
     - **`blocked`**：目标 Agent 正在等待用户审批/提问（`agent prompt` 会返回 `agent_blocked`），先用 `herdr agent read <agent-name> --source recent-unwrapped --lines 120` 读取界面内容并上报用户，不得擅自代答敏感确认；
     - **`unknown`**：不代表已完成，必须先 `agent read` 核对当前屏幕状态再决定动作。
4. **结果回读与异常防重**：
   - 等待结束后通过 `herdr agent read <agent-name> --source recent-unwrapped --lines 120` 读取完整回报；若滚动缓冲被截断，再要求目标 Agent 将结论写入临时 Markdown 文件并仅回复文件路径。
   - 若返回 `timeout` 或 `agent_prompt_stalled`，**严禁盲目重发同一 Prompt**，必须先 `agent get` + `agent read` 确认是否已送达或卡在审批界面。
5. **Herdr 安全红线**：禁止关闭非自己创建的 Workspace / Tab / Pane；禁止运行 `herdr server stop` 或杀死主 Herdr 进程；单 Agent 非 Herdr 会话时，由当前 Agent 依次履行上述三角色职责并完成自审。

---

## 3. 平衡工程工作流（借鉴 Spec-Kit & Superpowers）

1. **先查契约（Spec-First）**：动任何业务模块前，先核对对应表结构、端点编号（`A`～`L`）、DTO 字段、状态机与权限角色，不凭记忆写接口。
2. **先计划后编码（Plan Before Code）**：涉及跨层改动、新模块脚手架、数据库迁移或跨组适配器时，先列出小步实施计划与验证点，再写代码。
3. **核心逻辑 TDD，常规 CRUD 补测（Balanced TDD）**：
   - **强制先写失败测试再实现（Red → Green → Refactor）**：状态机流转（入院/占床/加床二次审批/医嘱校对与停嘱/三级审签与质控退回/出院门禁）、并发乐观锁、幂等键防重、权限与病区数据范围校验、AI 写工具确认令牌、归档不可变、结算批次锁定与 `PAY-C02` 实付核验。
   - **允许实现后补齐测试**：标准字典查询、配置管理 CRUD、纯展示 DTO 转换。
4. **系统化排错（Systematic Debugging）**：遇报错先复现、读完整堆栈与日志、定位根因后再改，禁止无依据猜测性连环修改或绕过失败测试。
5. **实跑验证门禁（Verification Before Completion）**：未亲手运行对应编译/测试/类型检查命令且退出码为 `0`，**禁止宣称任务完成**；不得把跳过或超时的测试报为通过。

---

## 4. 技术栈与常用命令

> 基线：后端 **Java 21 + Spring Boot 3.3.6 + Spring Cloud 2023.0.4 + Maven + Nacos + OpenFeign + MyBatis-Plus + Flyway + MySQL 8 + Redis 7 + Spring AI 1.0.0-M6 + OpenPDF**；前端 **Vue 3.5 + TypeScript 5.7 + Vite 5.4 + Vue Router 4 + Pinia 2 + Element Plus 2.14 + Axios + ECharts 6**。

| 场景 | 命令（在 `D:\CareLink` 执行；Windows PowerShell 用 `;` 分隔） | 说明 |
| --- | --- | --- |
| 查阅联合设计总文档 | `git show main:docs/余沈两组联合设计/02_服务间接口.md` | 随时核对跨组权威契约 |
| 原型类型检查 | `cd inpatient-emr-prototype; npm run type-check` | `vue-tsc --noEmit` |
| 原型构建检查 | `cd inpatient-emr-prototype; npm run build` | `vite build` |
| 正式后端全量测试 | `cd backend; mvn -B test` | 脚手架就绪后按实际路径更新 |
| 正式后端单测（定点） | `cd backend; mvn -B test -Dtest=<ClassName> -Dsurefire.failIfNoSpecifiedTests=false` | 快速反馈循环 |
| 正式前端测试与构建 | `cd frontend; npm run type-check; npm run test; npm run build` | 脚手架就绪后按实际路径更新 |

**退出条件（Definition of Done）**：改动对应的编译、类型检查、单元测试全部退出码 `0`；无未解释的警告/跳过用例；数据库变更附带可重复验证的 Flyway / SQL 迁移脚本。

---

## 5. 架构分层、统一契约与医疗安全红线

### 5.1 严格分层与代码约定
- **后端**：`Controller`（仅鉴权、参数校验、DTO 转换）→ `AppService`（事务编排、幂等）→ `DomainService` / 聚合根（核心不变量）→ `Repository`（MyBatis-Plus，不用 JPA 写模型）/ `Port` 适配器（OpenFeign / SSE）。禁止 `Controller` 直连 `Repository` 或外部 HTTP。
- **前端**：`View/Page` → `composables/use*.ts` → `api/client.ts`；状态管理统一用 Pinia 2，禁止页面直调底层 HTTP 客户端或硬编码接口响应结构。
- **命名与格式**：Java 4 空格，Vue/TS 2 空格优先 `<script setup lang="ts">`；库表 `snake_case`，JSON `camelCase`；测试命名 Java `*Test.java`、前端 `*.test.ts`。

### 5.2 联合设计硬契约（v1.3）
- **统一响应**：`ApiResponse<T>` 含 `code`（**整数**，成功 `200`，沈组失败 `50001`～`50012`，日志可附原 `IP-*` 码）、`message`、`data`、`traceId`（透传 `X-Request-Id`）、`timestamp`（带偏移 ISO 8601）。
- **ID 与时间**：数据库主键 `BIGINT` 服务生成（MyBatis-Plus `ASSIGN_ID`，禁用 `AUTO_INCREMENT`），HTTP 统一按 **字符串** 传输；库内时间 **UTC**，院内业务日期按 `Asia/Shanghai`；金额单位元、`BigDecimal` 保留两位，数量最多三位小数。
- **幂等**：写操作携带 `Idempotency-Key`（1～64 字符），24 小时内同请求重放原结果，同键异体返回 HTTP `409` / 业务码 `50008`。
- **跨组只走 Port 适配器，严禁跨库 JOIN 或直连他域数据库**：
  - 患者/过敏：`COM-02`～`04`、`COM-13`（必传 `purpose` 与业务依据）
  - 账号/科室/医护：`COM-01`、`COM-05`～`09`、`COM-14`～`16`（`userId` / `doctorId` / `nurseId` 严禁混用；住院仅选 `INPATIENT`/`BOTH` 护士）
  - 挂号来源：`R026`、`R035`（写入 `sourceRegistrationId`，不代替 `sourceVisitId`；急诊/院内无挂号单不调 `R026`）
  - 公共模拟缴费：`PAY-C01`～`03`（`batchNo = bizOrderNo`，`payerUserId` 必须为患者或授权代办账号；预交金/真实医保试算/Webhook 不在首期契约内）
  - 公共 AI：`AI-001`（SSE）、`AI-002`（结构化，`sceneCode`）；受控文件：`COM-11`/`12`/`17`（用 `fileId`，禁暴露 `storageUri` 或预签名路径）；站内通知：`COM-10`（`userIds[]`，禁传病历原文）。

### 5.3 临床与财务不可变底线
- **AI 安全闭环**：AI 仅生成 `DRAFT` 草稿或建议，**严禁直接落正式病历、直接开立正式医嘱或绕过确认执行写工具**；写工具必须校验医生确认令牌与数据范围。
- **签名与归档不可变**：已签名/归档病历不可原地改写，修订必须产生新版本；归档遵循「先写 `PENDING_UPLOAD` 取 `archiveId` → 调 `COM-12` → 校验版本一致后置 `ACTIVE`」；质控退回旧归档标 `SUPERSEDED`，对外接口 `J-01`/`J-05` 仅返回最新有效版本并透出 `qcRevisionNotice`。
- **事实不虚构**：过敏史 `UNKNOWN` 不得显示为无过敏，查询失败禁返空数组；医保类型未知必须存 `NULL`，**严禁默认填 `SELF_PAY`**；RAG 检索不足或超时必须显式降级，不编造临床依据；历史病历证据锁定 `rag_doc_version`。
- **结算与红冲**：出院完成（`H-03`）前必须由服务端重新调 `PAY-C02` 核对实付金额与归属，禁止信任前端状态；严禁物理 `DELETE` 已记账费用项；住院域严禁保存支付商户私钥。

---

## 6. 三级边界（Always / Ask First / Never）

- **Always（必须做）**：改动前读对应契约；核心业务规则配单测；写接口落实乐观锁/幂等/角色（7 角色 RBAC）与病区数据范围校验；每次踩坑被纠正后，将教训补入本文件或子目录 `AGENTS.md`。
- **Ask First（先确认再做）**：新增第三方依赖或中间件；修改已冻结表结构/DTO/错误码（需先与余组/负责人确认并同步更新文档）；调整正式工程目录划分；向远端 `origin` 推送或创建 PR。
- **Never（严禁做）**：在代码或日志中写入密钥、Token、真实患者数据或病历原文；直连余组数据库或新增旧占位路径兼容路由；使用 JPA 替代 MyBatis-Plus 写模型或恢复 `AUTO_INCREMENT`；强推（`--force`）任何长期分支，或直接向 `upstream` 的 `main`/`develop` 推送。

---

## 7. Git、分支与 PR 规范

- **仓库拓扑**：`origin` 为个人 Fork（`Slion2C/CareLink`，仅保留 `main` 文档技术总分支与 `shen` 开发分支）；`upstream` 为团队主仓（`Yu696/CareLink`）。
- **开发分支**：日常开发仅在 `shen`（或从 `shen` 切出的短期主题分支，合回 `shen` 后清理）提交，不要污染本地 `main`。
- **Commit 格式**：严格遵循 `README.md` 的 `<type>(<scope>): <description>`（小写英文类型与模块名、半角冒号后留空格，如 `feat(admission): 实现住院申请创建与 COM-02 医保快照校验`），禁止 `update`、`修改` 等无意义提交信息。
- **PR 规范**：向团队上游提 PR 时务必核对 `base: develop`（非 `main`），标题格式 `[shen] 变更摘要`，正文按 `README.md` 模板填写变更范围、兼容性/SQL 路径与实测结果。
