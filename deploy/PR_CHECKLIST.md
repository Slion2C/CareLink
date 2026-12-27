# `[shen]` 上游 PR 交付核验单（Wave 7 三组联合 v2.0 全功能收口）

> 用途：按根 `README.md` 模板向团队主仓 `upstream`（`Yu696/CareLink`）提交 `shen → develop` PR 前的自检与交付证据归档。**不要直接推送到 `main` / `develop`，创建 PR 时务必核对 `base: develop`。**

## 一、PR 基本信息

- **负责人及所属小组**：沈组（`shen` 分支）
- **目标仓库与分支**：`upstream`（`Yu696/CareLink`），`base: develop`，`compare: shen`
- **PR 标题**：`[shen] 完成住院病历助手与三组联合 v2.0 全模块前后端、48 表及容器化部署收口`
- **来源分支**：`origin/Slion2C: shen`
- **涉及模块**：
  - 后端 `backend/inpatient-emr-service`：模块 A～M、对外只读共享 J-01～J-06、危急值与 SBAR 交接班 L-01～L-03、高级配置 I-16～I-26、12 个受控 AI 工具，以及三组联合 v2.0 全部 30 个增量接口（`ALG-01～05`、`N-01～05`、`SH-EXAM-01～06`、`SH-CHK-01～04`、`SH-EMR-01～03`、`SH-RX-01～07`）与余组/李组跨组 Port 适配器（含 `COM-18`、`PAY-C04`、`/internal/li/v1` 12 个医技与药房接口）。
  - 前端 `frontend`：登录与 7 角色 RBAC、入院/床位/医嘱/护理/问病/EMR/质控/出院/危急值与交接班（`/handover`）/高级配置（`/config`）以及 **Wave 7D 门诊医生站（`/outpatient`：候诊叫号、过敏史主域、门诊检查检验、门诊处方与药房签到/重开）**。
  - 部署 `deploy`：Docker Compose 编排、前后端多阶段 Dockerfile、Nginx SSE 代理、离线校验与烟雾脚本。
- **需要其他组配合的事项**：
  - 余组公共域（`COM-01`～`12`/`14`～`18`、`R026`/`R035`、`PAY-C01`～`04`、`AI-001`/`002`）提供 `joint` 联调地址与内部服务凭据；原 `COM-13` 过敏史自 v2.0 起已由沈组本地 3 表主写并经 `SH-EMR-01` 对外提供。
  - 李组医技与药房域按三组联合设计 v2.0 提供 `/internal/li/v1` 12 个接口（`LI-CAT-01/02`、`LI-EXAM-01～05`、`LI-AI-01`、`LI-DRUG-01～04`），并调用沈组 `/internal/shen/v1` 8 个内部接口（`SH-EXAM-05`、`SH-CHK-02/04`、`SH-EMR-01～03`、`SH-RX-06/07`）。
  - 联合设计以 `upstream/yu` `docs/三组联合设计/` 与 `upstream/li` `项目规划/li-shen统一_*.md` 为最高准绳；若跨组接口有新增或澄清，需先与相关组负责人确认。

### 本次变更（按根 README 模板）

- **负责人及所属小组**：沈组 / `shen` 分支。
- **改动内容及涉及模块**：数据库全量对齐 v2.0 **48 张表**（Flyway `V1`～`V5`，含既有住院/双轨 EMR/问病 39 表与三组联合新增 9 表）；后端已全量实现 **151 个业务端点**（三组联合 v2.0 全部 **150 个权威契约接口** + Wave 5 本地补充只读查询 `H-02b`，`H-02b` 不计入上游 150 契约总数；外加 `/health`、`/demo-auth` 演示入口）；前端完成全部住院工作台与 `/outpatient` 门诊医生站；`deploy/` 完成容器化部署包与离线静态校验脚本。
- **需要其他组配合的事项**：余组/李组 `joint` 联调地址与内部凭据、以及三组联合端到端联调验收确认。

### 兼容性与部署

- **接口变更及文档链接**：
  - 联合契约：`upstream/yu:docs/三组联合设计/`（`01_三组总体实体类与字段.md`、`02_三组接口文档集合.md`、`03_服务间公共接口.md`）与 `upstream/li:项目规划/li-shen统一_*.md`
  - v2.0 三组联合对齐说明：`T4-3_住院病历助手_设计文档/docs/T4-3_v2_0_三组联合对齐说明.md`（48 张表 / 150 接口全量落地 / 沈李余三组边界）
  - 单文件交接文档：`T4-3_住院病历助手_设计文档/T4-3_住院病历助手_交接文档.md`（v2.0，48 张表 / 150 契约接口全量实现，含 `H-02b` 共 151 业务端点 / 103 基础 Schema / 12 受控 AI 工具）
  - 前后端契约：`T4-3_住院病历助手_设计文档/docs/T4-3_v1_1_前后端契约与业务规则定稿.md`
  - 医生问病模块 M：`T4-3_住院病历助手_设计文档/docs/T4-3_v1_4_医生问病流程设计草案.md`
  - 统一响应 `ApiResponse<T>`（整数码 `200` / `50001`～`50012`）、写接口 `Idempotency-Key`、`BigDecimal` 元两位/数量三位、UTC 时间与 `Asia/Shanghai` 业务日期均已对齐。
- **数据库变更及增量 SQL 路径**：
  - Flyway 迁移（后端启动自动执行）：
    - `backend/inpatient-emr-service/src/main/resources/db/migration/V1__init_inpatient_emr_v1_3.sql`（v1.3 基础 38 张表）
    - `backend/inpatient-emr-service/src/main/resources/db/migration/V2__allow_encounter_reissue.sql`（住院号重发）
    - `backend/inpatient-emr-service/src/main/resources/db/migration/V3__support_outpatient_emr.sql`（门诊/住院双轨 EMR）
    - `backend/inpatient-emr-service/src/main/resources/db/migration/V4__add_consultation_record_and_extend_ai_generation.sql`（第 39 张表 `consultation_record` 与 AI 生成关联扩展）
    - `backend/inpatient-emr-service/src/main/resources/db/migration/V5__three_group_outpatient_and_allergy.sql`（v2.0 三组联合设计新增 9 张表 `S1～S10`：门诊检查/处方/签到与过敏史主域，全库共 48 张表）
  - 设计文档对应 DDL 与增量脚本：
    - `T4-3_住院病历助手_设计文档/database/inpatient_emr_schema.sql`（v2.0 全量 48 表；含 v1.4 39 表与三组联合新增 9 表）
    - `T4-3_住院病历助手_设计文档/database/inpatient_emr_v1_1_migration.sql`
    - `T4-3_住院病历助手_设计文档/database/inpatient_emr_v1_2_id_convention.sql`
    - `T4-3_住院病历助手_设计文档/database/inpatient_emr_v1_3_joint_migration.sql`
    - `T4-3_住院病历助手_设计文档/database/inpatient_emr_v1_4_migration.sql`
    - `T4-3_住院病历助手_设计文档/database/inpatient_emr_v2_0_three_group_migration.sql`
  - 48 张表均使用 InnoDB、utf8mb4、`BIGINT` 服务生成主键（`ASSIGN_ID`，禁用 `AUTO_INCREMENT`）、UTC 时间与逻辑关联；无跨库物理外键。
- **配置、依赖及部署变更**：
  - `deploy/`（`docker-compose.yml`、`backend.Dockerfile`、`frontend.Dockerfile`、`nginx.conf`、`.env.example`、`scripts/*.ps1`、`README.md`）。
  - 后端/前端既有依赖版本未在本 PR 变更；密钥全部通过环境变量注入，无明文密钥入库。

### 验证（Wave 7 基线与 2026-12-27 最新全栈/真容器实测证据）

- **后端全量测试**：

  ```powershell
  $env:JAVA_HOME = "C:\Program Files\Eclipse Adoptium\jdk-21.0.13.10002-hotspot"
  Set-Location D:\CareLink\backend
  mvn -B test
  ```

  - 最新实测（`2026-12-27`）：`Tests run: 802, Failures: 0, Errors: 0, Skipped: 0`，`BUILD SUCCESS`（Flyway `V1`～`V20` **58 张表**迁移、`ArchitectureTest` 11/11 全硬规则零豁免、生产 Java 全仓 ≤ 1,000 行门禁、幂等/并发/补偿/安全护栏全量通过；v2.0 基线 `ThreeGroupV2ReleaseAuditContractTest` 锁定 150 契约接口 / 含 `H-02b` 151 端点基线并精确覆盖当前 180 个业务端点）。

- **前端三门禁**：

  ```powershell
  Set-Location D:\CareLink\frontend
  npm run type-check
  npm run test
  npm run build
  ```

  - 最新实测（`2026-12-27`）：`type-check` 退出码 `0`；Vitest **`128 files / 624 tests passed`**（含 53 个 `.vue` 全 ≤ 500 行门禁、按需构建与联调行为测试）；`vite build` 退出码 `0`（零 Sass 弃用告警，`vendor-echarts` -50.4%、`vendor-element-plus` -42.9%）。

- **部署包离线校验**：

  ```powershell
  powershell -NoProfile -ExecutionPolicy Bypass -File D:\CareLink\deploy\scripts\validate-deploy.ps1
  ```

  - 最新实测（`2026-12-27`）：退出码 `0`，`[validate-deploy] checks=119 failures=0`、`[validate-deploy] PASS`（含硬依赖 `service_healthy` 与可降级 Redis `service_started + required:false` 校验）。

- **真实 MySQL 8.0 + Redis 7 容器实跑与烟雾验收（`2026-12-27` 已实测通过）**：

  ```powershell
  powershell -NoProfile -ExecutionPolicy Bypass -File D:\CareLink\deploy\scripts\smoke-check.ps1 -BaseUrl http://127.0.0.1:8082
  ```

  - 实测结果：`[smoke] all checks passed`；真实 `mysql:8.0` 容器执行 Flyway `V1`～`V20` 20/20 成功（精确 58 张业务表、V17 `active_patient_id` 生成列与 `uk_encounter_active_patient` 生效）；真实 `redis:7-alpine` 容器缓存键 `ip:cache:*` 与限流键 `ip:ratelimit:*` 实时生效，停机 `docker stop deploy-redis-1` 降级直查仍返回 `200`、恢复后 `PING=PONG`；Vite 代理全链路 API（32/32）与无头 Chrome 14 个核心页面/面板全部通过（0 异常 / 0 控制台错误 / 0 HTTP 5xx）。

- 勾选项：
  - [ ] 已同步 `develop` 并解决冲突（提 PR 前复核）
  - [x] 已完成相关编译、全量单测、部署静态校验及真实 MySQL 8.0 + Redis 7 容器全栈烟雾实测
  - [x] 已同步更新相关文档

## 二、48 张表覆盖摘要

| 业务域 | 表/聚合范围 | 覆盖状态 |
| --- | --- | --- |
| 入院与住院记录 | 入院申请、住院申请流转、住院记录 `inpatient_encounter`、住院号重发记录 | 已由 Flyway `V1`/`V2` 建表，模块 A/C 契约测试通过 |
| 病区与床位 | 病区、病房、床位、房型、护理级别、床位分配/换床/加床审批 | 已由 `V1` 建表，模块 B/C 契约与并发/版本测试通过 |
| 责任医生与护理 | 责任医生分配、护理任务执行计划/任务/工作量日汇总 | 已由 `V1` 建表，模块 C/E 回归与工作量测试通过 |
| 住院医嘱与费用 | 医嘱、医嘱明细、执行计划、费用项、结算批次/支付关联 | 已由 `V1` 建表，模块 D/H 与 `PAY-C01`～`04` 适配基线就绪 |
| 双轨 EMR 与 AI | `emr_record`、`emr_record_version`、`emr_evidence`、签名、归档、AI 生成任务、上下文快照、工具调用、归档关联 | `V1`/`V3`/`V4` 建表，模块 F/G/K 与 AI 安全闭环测试通过 |
| 质控与对外共享 | 质控退回/版本修订、共享访问与 `emr_evidence.rag_doc_version` 历史锁定 | `V1`/`V3` 建表，模块 G/J 与归档不可变测试通过 |
| 出院流程 | 出院流程、费用锁批、撤销与退费状态机 | `V1` 建表，模块 H 与场景 5/6 回归通过 |
| 高级配置与危急值 | 病区楼层布局 `ward_floor_layout`、责任护士分区 `nurse_zone`/`nurse_zone_room`、RAG 文档 `rag_knowledge_doc`、RAG Skill `rag_skill`、危急值 `critical_value_alert` | `V1` 建表，模块 I/L 契约与回归测试通过 |
| 医生问病 | `consultation_record`（第 39 张表，`V4`） | `V4` 建表，模块 M 与问病流程测试通过 |
| 门诊检查与分项签到（v2.0） | `exam_order`、`exam_request`、`exam_check_in`（`S1～S3`，`V5`） | `V5` 建表，Wave 7B-2 后端与 Wave 7D-1 前端全闭环通过 |
| 门诊处方与药房签到（v2.0） | `prescription`、`prescription_item`、`pharmacy_check_in`（`S4～S6`，`V5`） | `V5` 建表，Wave 7C-2 后端与 Wave 7D-1 前端全闭环通过 |
| 患者过敏史主域（v2.0） | `allergy_profile`、`patient_allergy`、`allergy_event`（`S8～S10`，`V5`） | `V5` 建表，Wave 7A 后端与 Wave 7D-1 前端全闭环通过 |

> 核对方式：MySQL 8 执行 Flyway `V1`～`V5` 后查询 `information_schema.tables WHERE table_schema = 'inpatient_emr'`，预期 `COUNT(*) = 48`（v1.4 既有 39 表 + v2.0 三组联合新增 9 表）。

## 三、接口覆盖摘要（v2.0 全部 150 契约接口已实现，含 `H-02b` 共 151 业务端点）

| 端点组 | 模块范围 | 覆盖要点 | 状态 |
| --- | --- | --- | --- |
| A/B/C | 入院申请、住院号、病区床位、责任医生 | 创建/接收/取消/重发、占床/换床/加床审批、医生指派与接收；角色与病区范围校验 | 已实现并契约通过 |
| D/E | 住院医嘱、护理执行 | 医嘱开立/校对/停嘱/作废、执行计划、护理任务派工/执行/完成/跳过、工作量 | 已实现并契约通过 |
| F/G | 双轨 EMR、质控、签名归档 | 门诊/住院病历版本、AI 证据、签名、归档、质控退回与修订 | 已实现并契约通过 |
| H | 出院与费用结算（含 `H-02b`） | 出院发起、反查、费用锁批、`PAY-C02` 实付核验、完成/取消与退费 | 已实现并场景 5/6 通过 |
| I | 高级配置 I-16～I-26 | 楼层布局版本、责任护士分区、RAG 文档（仅 `fileId`）与 Skill 路由 | 已实现并契约/回归通过 |
| J/K/L | 对外只读共享、AI 工具、危急值/SBAR 交接班 | J-01～J-06 scope 鉴权；K-01/K-02 确认令牌；L-01～L-03 签收与交接班 | 已实现并契约通过 |
| M | 医生问病 | M-01～M-04：`GET/PUT /outpatient-visits/{registrationId}/consultation` 与 `GET/PUT /encounters/{encounterId}/consultation` | 已实现并契约通过 |
| ALG / SH-EMR-01 | 患者过敏史主域（Wave 7A） | `ALG-01～05` Web + `SH-EMR-01` 内部；`COM-18` 本人隔离、`NONE_KNOWN` 新报回落 `UNKNOWN`、`PATIENT` 越权隔离 | 已实现并契约/回归通过 |
| N / LI-EXAM / SH-EXAM | 门诊叫号与检查检验闭环（Wave 7B） | `N-01～05`、`SH-EXAM-01～06`、`SH-CHK-01/02`；`PAY-C01～04` 全字段核验、孤儿单回收、分段锁与李组推送补偿、`LI-AI-01` 降级 | 已实现并契约/并发通过 |
| LI-DRUG / SH-EMR / SH-RX | 病历共享与门诊处方闭环（Wave 7C） | `SH-EMR-02/03` 脱敏摘要、`SH-RX-01～07`、`SH-CHK-03/04`；四重开方门禁、未签名禁归档、发药不改归档、`REJECTED`/`RETURNED` 重开置 `LEGACY` | 已实现并契约/并发通过 |

- 全服务注册路由由 `ThreeGroupV2ReleaseAuditContractTest` 审计：**已实现业务端点共 151 个**（v2.0 三组联合权威契约全部 **150 个接口** = v1.4 基线 120 + Wave 7 增量 30，另含 Wave 5 本地补充只读查询 `H-02b`，`H-02b` 不计入上游 150 契约总数；外加 `/health`、`/demo-auth` 演示入口）。
- 核对结果：`ThreeGroupV2ReleaseAuditContractTest.shouldRegisterAllThreeGroupV2BusinessEndpoints` 与 `AdvancedConfigAndReleaseContractTest` 全部通过。

## 四、三组联调验收核对表（住院 6 项 + 三组联合门诊 4 项）

| # | 验收项 | 验收标准 | 证据/结论 |
| --- | --- | --- | --- |
| 1 | 住院主链闭环 | 入院申请 → 接收/占床 → 责任医生 → 医嘱/校对/护理 → 双轨病历编辑 → 签名 → 归档 → 出院结算主链可完整走通 | [ ] 待联调实测，记录时间与操作人：`____` |
| 2 | 医疗安全红线 | 未签名不可归档、确认令牌不可复用；危急值签收仅医生三角色可操作且自动生成 `DRAFT` 病程草稿；归档不可变、质控退回产生新版本 | [ ] 待联调实测，通过/阻断项：`____` |
| 3 | 幂等与并发 | 重复 `Idempotency-Key` 返回同一结果，同键异体 409/50008；床位/开方/签到不可并发双占，版本冲突返回 409/50007 且前端自动刷新保留提示 | [ ] 待联调实测，通过/阻断项：`____` |
| 4 | 权限与病区范围 | 7 角色院内 RBAC + `PATIENT` 严格隔离；跨病区/跨患者返回 403/50003；`/handover` 与 `/outpatient` 仅临床六角色可达，`ADMIN` 回落 `/config` | [ ] 待联调实测，通过/阻断项：`____` |
| 5 | AI 与外部依赖降级 | AI 生成失败/超时可转手工编辑不阻塞主链；RAG 检索不足、过敏查档失败或李组相互作用知识不足（`unchecked=true`）显式降级/424，不编造临床结论 | [ ] 待联调实测，通过/阻断项：`____` |
| 6 | 高级配置与对外共享 | I-16～I-26 配置落库并驱动 RAG/Skill 路由与分区标志；J-01～J-06 与 `SH-EMR-02/03` scope 鉴权返回脱敏摘要与最新有效归档，容器化部署烟雾验收通过 | [ ] 待联调实测，通过/阻断项：`____` |
| 7 | 过敏史主域三组联调 | 患者经 `COM-18` 自报 `PENDING`，医生/护士复核 `CONFIRMED`/`EXCLUDED`/`NONE_KNOWN`；李组经 `SH-EMR-01` 读取权威过敏史；`UNKNOWN` 硬拦截门诊开方 | [ ] 待三组联调实测：`____` |
| 8 | 门诊候诊与检查闭环 | `N-01～05` 签到叫号 → `SH-EXAM-01～03` 走余组 `PAY-C01`/`C02` 实付核验并推送李组 `LI-EXAM-01` → `SH-CHK-01/02` 签到入队 → 李组 `SH-EXAM-05` 回写结果并生成 `LI-AI-01` 建议；撤单走 `PAY-C04`/`LI-EXAM-05`/`PAY-C03` | [ ] 待三组联调实测：`____` |
| 9 | 门诊处方与药房闭环 | `SH-RX-01` 四重安全门禁开方 → `SH-RX-05` 归档已签门诊病历 → `SH-CHK-03/04` 药房签到 → 李组 `SH-RX-06` 读方审方建药费单发药 → `SH-RX-07` 回写 `DISPENSED` 且已归档病历不变 | [ ] 待三组联调实测：`____` |
| 10 | 药房驳回/缺药重开闭环 | 李组 `SH-RX-07` 回写 `REJECTED`/`RETURNED`（带 `returnReason` 与 `shortages`）→ 通知原医生 → 医生在 `/outpatient` 带 `previousPrescriptionNo` 重开，原方同事务置 `LEGACY` 且 `LEGACY` 禁签/禁推 | [ ] 待三组联调实测：`____` |
| 11 | 检查项目可开状态（`04` 修正） | 按李组《04_检查项目可开状态接口修改说明》§8 核对 4 项：(1) 启用且至少一台仪器非维修 `orderable=true` 可建单；(2) 仪器全维修 `ALL_EQUIPMENT_MAINTENANCE` 列表置灰且拒单；(3) 停用 `DISABLED` 拒单；(4) 查列表后提交前全维修时 `SH-EXAM-01` 实时调 `LI-CAT-02` 复核拒单 | [ ] 待三组联调实测：`____` |

## 五、Flyway `V1`～`V5` 路径与执行证据占位

| 版本 | 路径 | 内容摘要 | 实测证据占位 |
| --- | --- | --- | --- |
| `V1` | `backend/inpatient-emr-service/src/main/resources/db/migration/V1__init_inpatient_emr_v1_3.sql` | v1.3 基础 38 张表、索引与字典 | [ ] `flyway_schema_history` 成功版本、执行时间：`____` |
| `V2` | `backend/inpatient-emr-service/src/main/resources/db/migration/V2__allow_encounter_reissue.sql` | 住院号重发与索引调整 | [ ] 成功/时间：`____` |
| `V3` | `backend/inpatient-emr-service/src/main/resources/db/migration/V3__support_outpatient_emr.sql` | 门诊双轨 EMR 字段与约束 | [ ] 成功/时间：`____` |
| `V4` | `backend/inpatient-emr-service/src/main/resources/db/migration/V4__add_consultation_record_and_extend_ai_generation.sql` | 第 39 张表 `consultation_record` 与 AI 生成关联扩展 | [ ] 成功/时间：`____` |
| `V5` | `backend/inpatient-emr-service/src/main/resources/db/migration/V5__three_group_outpatient_and_allergy.sql` | v2.0 三组联合新增 9 张表（`S1～S10`：检查/处方/签到与过敏史主域） | [ ] 成功/时间：`____` |
| 表数核对 | `information_schema.tables WHERE table_schema='inpatient_emr'` | 预期 48 张表（v1.4 39 表 + v2.0 9 表） | [ ] 实测表数：`____` |

### 增量迁移补充（Flyway `V6`～`V20`，当前代码共 58 张表 / 180 业务端点，2026-12-27）

| 版本 | 路径 | 内容摘要 |
| --- | --- | --- |
| `V6` | `backend/inpatient-emr-service/src/main/resources/db/migration/V6__allergy_cross_reactivity_rag.sql` | 过敏交叉反应 RAG 知识种子（表 +0） |
| `V7` | `backend/inpatient-emr-service/src/main/resources/db/migration/V7__assistant_session_memory.sql` | 新增 `assistant_session`、`assistant_memory`（表 +2） |
| `V8` | `backend/inpatient-emr-service/src/main/resources/db/migration/V8__assistant_audit_encounter_nullable.sql` | `ai_tool_call.encounter_id` 改可空（表 +0） |
| `V9` | `backend/inpatient-emr-service/src/main/resources/db/migration/V9__outpatient_call_queue.sql` | 新增 `outpatient_call_queue` 门诊叫号持久化表（表 +1） |
| `V10` | `backend/inpatient-emr-service/src/main/resources/db/migration/V10__charge_category_insurance_split.sql` | `inpatient_charge_item` 增加费用分类与医保拆分列（表 +0） |
| `V11` | `backend/inpatient-emr-service/src/main/resources/db/migration/V11__care_level_assessment.sql` | 新增 `care_level_assessment` 护理级别分期评估表（表 +1） |
| `V12` | `backend/inpatient-emr-service/src/main/resources/db/migration/V12__outpatient_call_arrived_at.sql` | `outpatient_call_queue` 增加 `arrived_at` 到诊时间列（表 +0） |
| `V13` | `backend/inpatient-emr-service/src/main/resources/db/migration/V13__order_safety_gates.sql` | 医嘱安全门禁例外理由与皮试审计列（表 +0） |
| `V14` | `backend/inpatient-emr-service/src/main/resources/db/migration/V14__state_machine_trace_batch_b.sql` | 新增 `nursing_task_reassign_history` 护理改派历史表 + 医生/出院留痕列（表 +1） |
| `V15` | `backend/inpatient-emr-service/src/main/resources/db/migration/V15__idempotency_record.sql` | 新增 `idempotency_record` 24h 写操作幂等快照表（表 +1） |
| `V16` | `backend/inpatient-emr-service/src/main/resources/db/migration/V16__performance_indexes.sql` | 住院/护理/危急值高频查询复合索引（表 +0） |
| `V17` | `backend/inpatient-emr-service/src/main/resources/db/migration/V17__idempotency_concurrency_compensation.sql` | 幂等占位令牌、在院防重生成列、床号自然序键与 `treatment_plan_sync_task`（表 +1） |
| `V18` | `backend/inpatient-emr-service/src/main/resources/db/migration/V18__ai_generation_owner_lease.sql` | `emr_ai_generation` 所有权令牌与租约到期列（表 +0） |
| `V19` | `backend/inpatient-emr-service/src/main/resources/db/migration/V19__export_store_compensation_outbox.sql` | 新增 `emr_export_file` 与 `compensation_task` 异步补偿 Outbox（表 +2） |
| `V20` | `backend/inpatient-emr-service/src/main/resources/db/migration/V20__audit_log.sql` | 新增 `audit_log` 数据库审计日志表（表 +1；累计 **58 张表**，全服务注册 **180 个业务端点**，见 `T4-3_变更说明_2026-12-24.md` §8～§10） |

## 六、安全与边界复核清单

- [ ] 未修改联合设计冻结字段/状态码/错误码；如确需调整已获负责人确认并同步文档。
- [ ] 无跨库 JOIN、无直连余组/李组数据库、无旧占位路径兼容路由。
- [ ] 无 JPA 写模型、无 `AUTO_INCREMENT` 主键、无物理删除已记账费用项。
- [ ] 日志/前端/脚本无真实密钥、Token、患者敏感信息；`storageUri` 实际路径字段不出现在前端 DTO/页面（仅受控 `fileId`）。
- [ ] 过敏 `UNKNOWN` 不显示为无过敏，医保类型未知存 `NULL` 不默认 `SELF_PAY`，危急值/RAG/相互作用知识不足（`unchecked=true`）显式降级。
- [ ] 未提交 `deploy/.env`、后端 `target/`、前端 `dist/`、`.agent-handoff/` 等本地临时产物。
- [ ] 创建 PR 前确认 GitHub 页面 `base: develop`，标题以 `[shen]` 开头，正文按根 `README.md` 模板填写并附本核验单实测证据。
