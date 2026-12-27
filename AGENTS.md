# AGENTS.md

> 适用于接入本仓库的所有 AI 编程 Agent（当前为同一 Herdr Tab 内的三个 OpenCode Pane）。所有回复、评审说明与文档变更统一使用简体中文。

## 1. 项目定位与事实源索引（Source of Truth）

- **项目与分工**：CareLink 大三实训项目 · **沈组（`shen` 分支）负责住院病历助手（住院域 + 门诊/住院双轨电子病历与医生问病 + 三组联合门诊检查/处方/签到与过敏史主域）**，对应模块化单体应用 `inpatient-emr-service` 与独立 MySQL schema `inpatient_emr`（**当前共 58 张表**：v2.0 基线 48 张表——既有 39 张 + 三组联合新增 9 张 `S1～S10` 入 Flyway `V5`——其后 V7 助手会话/记忆 +2、V9 叫号队列 +1、V11 护理级别分期评估 +1、V14 护理改派历史 +1、V15 写操作幂等快照 +1、V17 诊疗计划同步任务 +1、V19 导出文件与补偿 Outbox +2、V20 DB 审计日志 +1，V10/V12/V13/V16/V18 只加列或索引；业务端点当前 180 个，迁移 V1～V20，增量见 `T4-3_住院病历助手_设计文档/docs/T4-3_变更说明_2026-12-24.md` §8～§10）。余组负责挂号系统与公共基础能力（34 张表）；李组负责检查执行与药房（13 张表，经 `/internal/li/v1` 与 `/internal/shen/v1` 联调）。
- **契约优先级（高 → 低，严禁拍脑袋发明字段、状态码或跨组路径）**：
  1. `upstream/yu` `docs/三组联合设计/`（`01_三组总体实体类与字段.md`、`02_三组接口文档集合.md`、`03_服务间公共接口.md`）及 `upstream/li` `项目规划/li-shen统一_*.md`（三组联合最高准绳，含 95 表 / 317 接口、过敏史归沈组 `SH-EMR-01`、`COM-18`/`PAY-C04` 与沈李双向接口）。
  2. `T4-3_住院病历助手_设计文档/docs/T4-3_v2_0_三组联合对齐说明.md` 与 `T4-3_住院病历助手_交接文档.md`（**v2.0 沈组主入口**：v2.0 基线 48 张表、150 个接口、12 个受控 AI 工具；当前代码已增至 58 张表 / 180 个业务端点，增量以变更说明 §8～§10 为准）。
  3. `T4-3_住院病历助手_设计文档/database/inpatient_emr_schema.sql`、`inpatient_emr_v1_3_joint_migration.sql`、`inpatient_emr_v1_4_migration.sql` 与 `inpatient_emr_v2_0_three_group_migration.sql`（v2.0 DDL 事实源，对应 Flyway `V1`～`V5`；当前迁移已至 `V20`，以 `backend/inpatient-emr-service/src/main/resources/db/migration/` 为准）。
  4. `T4-3_住院病历助手_设计文档/docs/T4-3_v1_1_前后端契约与业务规则定稿.md`、`docs/T4-3_v1_4_医生问病流程设计草案.md` 与 `docs/T4-3_统一技术栈.md`（枚举、角色 RBAC、业务规则与技术栈基线）。
- **现有目录边界**：
  - `T4-3_住院病历助手_设计文档/`：Markdown / SQL / HTML 与 6 份 Word/PDF 规格说明书（`docs/01~06_*.docx/.pdf` + `docs_txt/`）已于 **2026-12-27** 统一重生成并同步至最新工程状态（**v2.1：58 张表 / 180 个业务端点 / Flyway V1～V20 / ArchUnit 11/11 / 真实 MySQL 8.0 + Redis 7 容器实跑**，保留 v2.0 联合设计 48 表 / 150 契约接口基线索引，增量详见 `docs/T4-3_变更说明_2026-12-24.md` §8～§10）；`01_系统架构图` 已同步更新。
  - `inpatient-emr-prototype/`：Vue 3.5 前端交互参考原型（仅作 UI/Mock 参考，正式工程代码独立建目录）。
  - 正式工程脚手架建立后（如 `backend/`、`frontend/`），可在对应子目录补充局部 `AGENTS.md` 覆盖细粒度规则（遵循最近优先原则）。

---

## 2. 多 Agent 协作分工与 Herdr 统一视图协同

本仓库当前采用 **同一 Herdr Tab 内三个 OpenCode Pane** 的三角职责隔离模式：**OpenCode-主控**（承接原 AGY 职责）、**OpenCode-实现**（承接原 Grok 职责）、**OpenCode-审查**（承接原独立 Code Review 职责）。三方在 **Herdr 统一视图（同一 Workspace / Tab 的多个 Pane）** 内通过 `herdr-core` 的 `hc` CLI 在目标 Pane 处于 `idle` / `done` 状态时进行跨 Pane 调度与交接。角色分工以对话中的明确指派和 `hc ls --table` / `hc get <t>` 的实时信息为准，不按 Agent 类型区分。

### 2.1 三角角色与独占权（Single Owner）

| 角色 | 核心职责 | 独占权（其他角色不得越权） | 明确禁止 |
| --- | --- | --- | --- |
| **OpenCode-主控**<br/>计划、测试与总控（对应原 AGY 职责） | 需求拆解、契约核对、制定小步计划、编写验收/契约/核心状态机/回归测试、最终全量验收、仲裁分歧 | **唯一 Git `commit`/`push`/PR 权**、**唯一契约/文档/依赖变更审批权**、**最终放行权** | 不得跳过 OpenCode-审查直接合入大范围业务改动 |
| **OpenCode-实现**<br/>编码实现与修复（对应原 Grok 职责） | 严格按主控计划与当前契约优先级中的 v2.0 / v1.4 适用契约编写业务代码、把红灯测试跑绿、补充局部辅助单测、按审查意见修复缺陷、定位 Bug 根因 | **业务代码主力编写权** | **严禁删改主控的验收/契约测试断言来凑通过**；禁止私自发明字段/状态码、私自新增依赖、私自 `commit`/`push` |
| **OpenCode-审查**<br/>独立 Code Review（对应原 OpenCode 职责） | 只读审查实现 Pane 的改动 diff：核查契约一致性、7 角色/病区越权、并发乐观锁与幂等、医疗/财务安全红线、测试覆盖与坏味道 | **审查结论权**（`APPROVE` / `REQUEST_CHANGES`） | **只审不直接改业务代码**（保持审查独立性；最多提供局部 patch 建议） |

### 2.2 标准闭环、测试分层与 Bug 分工

1. **标准开发闭环**：
   `OpenCode-主控 查契约 + 出计划/验收标准（核心规则先落红灯测试）` → `OpenCode-实现 编码实现并自测跑绿` → `OpenCode-审查 分级审查` →（存在 `BLOCKER`/`MAJOR`）`OpenCode-实现 按条修复 → OpenCode-审查 复审` → `OpenCode-主控 实跑全量验证 + 更新进度 + Git 提交`。
2. **审查分级门禁**：
   - `BLOCKER`：契约偏离、越权/医疗安全/财务红线违背、数据破坏 → **必须修复**；
   - `MAJOR`：逻辑缺陷、并发/幂等漏洞、核心规则缺测 → **必须修复**；
   - `MINOR`：命名/可读性/注释微调 → 可顺手修或记录后续优化。
   - 若 OpenCode-实现对某条意见有技术异议，不得忽略或擅自跳过，须写明依据交由 **OpenCode-主控裁决**。
3. **测试分层归属**：OpenCode-主控负责契约测试、核心状态机测试、越权/异常边界与回归测试；OpenCode-实现负责让测试通过并补充内部工具方法单测。
4. **Bug 排错分工**：OpenCode-主控复现并先补失败回归测试 → OpenCode-实现按系统化排错定位根因并修复 → OpenCode-审查复核无副作用与边界遗漏。
5. **跨 Agent 极简交接单**：
   - **OpenCode-主控 → OpenCode-实现（任务单）**：目标端点/表编号 + 允许修改范围 + 禁止触碰文件 + 必过测试命令；
   - **OpenCode-实现 → OpenCode-审查（交付单）**：改动文件清单 + 关键实现说明 + 自测命令与输出 + 已知边界；
   - **OpenCode-审查 → OpenCode-主控/实现（审查单）**：`APPROVE` / `REQUEST_CHANGES` + 按 `BLOCKER/MAJOR/MINOR` 列出 `文件:行号` 与修复要求。

### 2.3 Herdr-Core（`hc`）统一视图跨 Pane `idle` 协同规范

当三个 OpenCode Pane（主控 / 实现 / 审查）运行在同一 `herdr-core` Tab 内时，跨 Pane 调度必须严格遵守 `hc --skill` 规则（**本机使用 `herdr-core` 的 `hc` CLI，不是旧版 desktop `herdr`**）：

1. **环境前置检查**：执行任何 `hc` 控制命令前先确认当前处于 `herdr-core` 托管环境（PowerShell：`$env:HC_TERMINAL_ID` 与 `$env:HC_TERMINAL_SOCKET` 非空）；`$env:HC_TERMINAL_ID` 即当前 Agent 自身地址。
2. **统一视图发现**：
   - 执行 `hc ls --table`（或 `hc ls` 读取 JSON）查看同一 Tab（`WHERE`）内的活跃终端、Agent 类型（当前均为 `opencode`）与实时状态；各 Pane 的职责需结合对话中的角色指派或交接单确认，实际终端 ID 以 `hc ls --table`、`hc get <t>` 与 `$env:HC_TERMINAL_ID` 的实时结果为准（如使用占位符 `<主控ID>` / `<实现ID>` / `<审查ID>`），禁止凭印象猜测或写死终端 ID。
   - 如需补充新终端，使用 `hc run --bg --name <role> --cwd <repo-path> ...`；但若同 Tab 内已有对应的存活 Agent Pane，直接复用现有终端，不重复拉起。
3. **`idle` / `done` 状态门禁（空闲再派发）**：
   - 派发前先执行 `hc get <t>` 检查目标 Pane 生命周期状态（来自 OSC 7501 报告，不凭屏幕文本猜测）：
     - **`idle` 或 `done`**：就绪，可直接下发交接单（长任务单建议先写入 `.agent-handoff/` 临时文件，再传路径）：
       `hc send <t> "<简洁指令与任务单路径>。完成或阻塞时请执行 hc send $env:HC_TERMINAL_ID 汇报结果。"`
     - **`working`**：目标 Pane 正在执行中，**禁止打断或重复塞消息**，先用 `hc wait <t>` 等待其停止工作（每次工具调用最多一次 `hc wait`，禁止在循环里轮询或 `sleep`）；
     - **`blocked`**：目标 Agent 正在等待用户审批/提问（`hc send` 会拒绝），先用 `hc read --lines 100 <t>` 查看界面并上报用户，**严禁使用 `--force` 绕过权限确认**；
     - **`error`**：先 `hc read --lines 100 <t>` 定位原因再决定后续动作。
4. **结果回读与防双向互等死锁（实战铁律）**：
   - **主控派发**给子 Agent 前先 `hc get <t>` 确认 `idle`/`done` 再 `hc send <t>`，随后**结束本轮释放主控为 `idle`**，避免长期阻塞导致子 Agent 回报排队；
   - **子 Agent 回报**给主控时，**直接执行 `hc send <主控ID> "..."`，严禁先执行 `hc wait <主控ID>`**（否则会与主控形成双向互等死锁）。
   - 收到 `<hc from="<t> ...">...</hc>` 子 Agent 回报后，必须先阅读实际改动或报告文件再做结论，禁止凭预期臆断成功。
   - 若子 Agent 回报被截断，用 `hc read --lines 120 <t>` 读取完整输出，或要求其把长报告写入 `.agent-handoff/` 文件并仅回传路径。
   - 若 `send --wait` 返回 `not_started` 或超时，**严禁盲目重发**，先 `hc get <t>` + `hc read --lines 100 <t>` 核实是否已送达。
5. **Herdr-Core 安全红线**：禁止执行 `hc server stop` / `hc server restart` 影响用户全部终端；禁止 `hc kill` 非自己启动的同级 Pane；单 Agent 非 `herdr-core` 环境时，由当前 Agent 依次履行三角色职责并完成自审。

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
| 查阅三组联合设计总文档 | `git show upstream/yu:docs/三组联合设计/02_三组接口文档集合.md` | 随时核对三组联合跨组权威契约（同步至 `main` 后亦可读 `main:docs/三组联合设计/`） |
| 原型类型检查 | `cd inpatient-emr-prototype; npm run type-check` | `vue-tsc --noEmit` |
| 原型构建检查 | `cd inpatient-emr-prototype; npm run build` | `vite build` |
| 正式后端全量测试 | `$env:JAVA_HOME = "C:\Program Files\Eclipse Adoptium\jdk-21.0.13.10002-hotspot"; cd backend; mvn -B test` | 显式指定本机 JDK 21，避免回落到 JDK 17 |
| 正式后端单测（定点） | `$env:JAVA_HOME = "C:\Program Files\Eclipse Adoptium\jdk-21.0.13.10002-hotspot"; cd backend; mvn -B test -Dtest=<ClassName> -Dsurefire.failIfNoSpecifiedTests=false` | 快速反馈循环 |
| 正式前端测试与构建 | `cd frontend; npm run type-check; npm run test; npm run build` | 含 `vue-tsc`、Vitest 与 `vite build` |

**退出条件（Definition of Done）**：改动对应的编译、类型检查、单元测试全部退出码 `0`；无未解释的警告/跳过用例；数据库变更附带可重复验证的 Flyway / SQL 迁移脚本。

---

## 5. 架构分层、统一契约与医疗安全红线

### 5.1 严格分层与代码约定
- **后端**：`Controller`（仅鉴权、参数校验、DTO 转换）→ `AppService`（事务编排、幂等）→ `DomainService` / 聚合根（核心不变量）→ `Repository`（MyBatis-Plus，不用 JPA 写模型）/ `Port` 适配器（OpenFeign / SSE）。禁止 `Controller` 直连 `Repository` 或外部 HTTP。
- **前端**：`View/Page` → `composables/use*.ts` → `api/client.ts`；状态管理统一用 Pinia 2，禁止页面直调底层 HTTP 客户端或硬编码接口响应结构。
- **命名与格式**：Java 4 空格，Vue/TS 2 空格优先 `<script setup lang="ts">`；库表 `snake_case`，JSON `camelCase`；测试命名 Java `*Test.java`、前端 `*.test.ts`。

### 5.2 联合设计硬契约（v1.3 / v1.4 / v2.0）
- **统一响应**：`ApiResponse<T>` 含 `code`（**整数**，成功 `200`，沈组失败 `50001`～`50012`，日志可附原 `IP-*` 码）、`message`、`data`、`traceId`（透传 `X-Request-Id`）、`timestamp`（带偏移 ISO 8601）。
- **ID 与时间**：数据库主键 `BIGINT` 服务生成（MyBatis-Plus `ASSIGN_ID`，禁用 `AUTO_INCREMENT`），HTTP 统一按 **字符串** 传输；库内时间 **UTC**，院内业务日期按 `Asia/Shanghai`；金额单位元、`BigDecimal` 保留两位，数量最多三位小数。
- **幂等**：写操作携带 `Idempotency-Key`（1～64 字符），24 小时内同请求重放原结果，同键异体返回 HTTP `409` / 业务码 `50008`。
- **跨组只走 Port 适配器，严禁跨库 JOIN 或直连他域数据库**：
  - 患者身份与授权：`COM-02`～`04`（必传 `purpose` 与业务依据）、`COM-18`（本人关系校验）；**三组联合 v2.0 起过敏史由沈组本地 3 表（`allergy_profile`/`patient_allergy`/`allergy_event`）主写并经 `SH-EMR-01` 对外提供，原 `COM-13` 逐步下线**
  - 账号/科室/医护：`COM-01`、`COM-05`～`09`、`COM-14`～`16`（`userId` / `doctorId` / `nurseId` 严禁混用；住院仅选 `INPATIENT`/`BOTH` 护士）
  - 挂号来源：`R026`、`R035`（写入 `sourceRegistrationId`，不代替 `sourceVisitId`；急诊/院内无挂号单不调 `R026`；医生问病与门诊病历场景 `R035` 支持 `patientId` 可选，非空时仍严格匹配归属）
  - 公共模拟缴费：`PAY-C01`～`04`（住院 `INPATIENT_SETTLEMENT` / 门诊检查 `EXAM_ORDER` / 药费 `PRESCRIPTION`，`batchNo = bizOrderNo`，`payerUserId` 必须为患者或授权代办账号；`PAY-C04` 关闭未付缴费单）
  - 李组医技与药房：`/internal/li/v1` 12 个接口（`LI-CAT-01/02`、`LI-EXAM-01～05`、`LI-AI-01`、`LI-DRUG-01～04`）；沈组对李组开放 `/internal/shen/v1` 9 个接口（`SH-EXAM-05`、`SH-CHK-02/04`、`SH-EMR-01～03`、`SH-RX-06/07`，及 Phase 5 住院检查回写 `POST /inpatient-order-plans/{planId}/exam-execution`，正式契约编号待三组确认）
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
