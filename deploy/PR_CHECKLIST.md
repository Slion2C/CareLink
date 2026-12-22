# `[shen]` 上游 PR 交付核验单（Wave 6 全功能收口）

> 用途：按根 `README.md` 模板向团队主仓 `upstream`（`Yu696/CareLink`）提交 `shen → develop` PR 前的自检与交付证据归档。**不要直接推送到 `main` / `develop`，创建 PR 时务必核对 `base: develop`。**

## 一、PR 基本信息

- **负责人及所属小组**：沈组（`shen` 分支）
- **目标仓库与分支**：`upstream`（`Yu696/CareLink`），`base: develop`，`compare: shen`
- **PR 标题**：`[shen] 完成住院病历助手全模块后端、双轨 EMR 与前端页面、高级配置及容器化部署`
- **来源分支**：`origin/Slion2C: shen`
- **涉及模块**：
  - 后端 `backend/inpatient-emr-service`：模块 A～M、对外只读共享 J-01～J-06、危急值与 SBAR 交接班 L-01～L-03、高级配置 I-16～I-26、12 个受控 AI 工具与跨组 Port 适配器。
  - 前端 `frontend`：登录与 7 角色 RBAC、入院/床位/医嘱/护理/问病/EMR/质控/出院/危急值与交接班（`/handover`）/高级配置（`/config`）页面。
  - 部署 `deploy`：Docker Compose 编排、前后端多阶段 Dockerfile、Nginx SSE 代理、离线校验与烟雾脚本。
- **需要其他组配合的事项**：
  - 余组公共域（`COM-01`～`12`/`14`～`18`、`R026`/`R035`、`PAY-C01`～`04`、`AI-001`/`002`）提供 `joint` 联调地址与内部服务凭据；原 `COM-13` 过敏史自 v2.0 起移交沈组主写并经 `SH-EMR-01` 对外提供。
  - 李组医技与药房域已纳入三组联合设计 v2.0（`/internal/li/v1` 12 个接口与沈组 `/internal/shen/v1` 8 个接口），数据库 9 张新表已在 Flyway `V5` 就绪，业务接口按 Wave 7A～7D 分波次落地并开展三组联调。
  - 联合设计以 `upstream/yu` `docs/三组联合设计/` 与 `upstream/li` `项目规划/li-shen统一_*.md` 为最高准绳；若跨组接口有新增或澄清，需先与相关组负责人确认。

### 本次变更（按根 README 模板）

- **负责人及所属小组**：沈组 / `shen` 分支。
- **改动内容及涉及模块**：数据库全量对齐 v2.0 **48 张表**（Flyway `V1`～`V5`，含既有住院/双轨 EMR/问病 39 表与三组联合新增 9 表）；后端当前已实现 **121 个业务端点**（v1.4 契约 120 个 + Wave 5 补充的只读查询 `H-02b`，`H-02b` 不计入上游三组联合 150 契约总数；外加 `/health`、`/demo-auth` 演示入口；v2.0 设计目标 150 个接口中的 Wave 7 增量 30 个后续分波次实现）；前端完整住院临床与配置页面；`deploy/` 容器化部署包与校验脚本。
- **需要其他组配合的事项**：余组 `joint` 联调地址与凭据、首轮 6 项联调验收确认，以及 Wave 7 阶段与余组/李组的三组联合联调。

### 兼容性与部署

- **接口变更及文档链接**：
  - 联合契约：`upstream/yu:docs/三组联合设计/`（`01_三组总体实体类与字段.md`、`02_三组接口文档集合.md`、`03_服务间公共接口.md`）与 `upstream/li:项目规划/li-shen统一_*.md`
  - v2.0 三组联合对齐说明：`T4-3_住院病历助手_设计文档/docs/T4-3_v2_0_三组联合对齐说明.md`（48 张表 / 150 接口设计目标 / 沈李余三组边界）
  - 单文件交接文档：`T4-3_住院病历助手_设计文档/T4-3_住院病历助手_交接文档.md`（v2.0，48 张表 / 150 接口设计目标，当前已实现 121 业务端点含 `H-02b` / 103 基础 Schema / 12 受控 AI 工具）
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
  - 新增 `deploy/`（`docker-compose.yml`、`backend.Dockerfile`、`frontend.Dockerfile`、`nginx.conf`、`.env.example`、`scripts/*.ps1`、`README.md`）。
  - 后端/前端既有依赖版本未在本 PR 变更；新增密钥全部通过环境变量注入，无明文密钥入库。

### 验证（实测证据占位，提交前由 AGY 填实跑输出与时间）

- **后端全量测试**：

  ```powershell
  $env:JAVA_HOME = "C:\Program Files\Eclipse Adoptium\jdk-21.0.13.10002-hotspot"
  Set-Location D:\CareLink\backend
  mvn -B test
  ```

  - 实测结果：`Tests run: 256, Failures: 0, Errors: 0, Skipped: 0`，`BUILD SUCCESS`（Flyway `V1`～`V5` 48 表迁移与全量契约/回归通过），完成时间：`2026-12-21T19:24-08:00`
  - 契约与审计：`AdvancedConfigAndReleaseContractTest`（含全服务注册路由覆盖审计 `>= 120`）4/4 通过。

- **前端三门禁**：

  ```powershell
  Set-Location D:\CareLink\frontend
  npm run type-check
  npm run test
  npm run build
  ```

  - 实测结果：`type-check` 退出码 `0`；Vitest `21 files / 97 tests passed`；`vite build` 退出码 `0`（6.87s）；完成时间：`2026-12-21T05:22-08:00`

- **部署包离线校验**：

  ```powershell
  powershell -NoProfile -ExecutionPolicy Bypass -File D:\CareLink\deploy\scripts\validate-deploy.ps1
  ```

  - 实测结果：退出码 `0`，`[validate-deploy] checks=101 failures=0`、`[validate-deploy] PASS`（`smoke-check.ps1` PowerShell AST 语法解析通过），完成时间：`2026-12-21T19:24-08:00`

- **运行中实例烟雾验收（首轮联调环境执行后填实）**：

  ```powershell
  powershell -NoProfile -ExecutionPolicy Bypass -File D:\CareLink\deploy\scripts\smoke-check.ps1 -BaseUrl http://localhost:8082 -IncludeFrontend
  ```

  - 结果占位：`[smoke] all checks passed`；环境地址与完成时间：`____`

- 勾选项：
  - [ ] 已同步 `develop` 并解决冲突（提 PR 前复核）
  - [x] 已完成相关编译、全量单测与部署静态校验（本机无 Docker CLI，运行态 `docker compose up` 与联调烟雾留待联调环境执行）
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
| 门诊检查与分项签到（v2.0） | `exam_order`、`exam_request`、`exam_check_in`（`S1～S3`，`V5`） | `V5` 已建表并通过 `FlywaySchemaMigrationTest`；业务接口 Wave 7B 落地 |
| 门诊处方与药房签到（v2.0） | `prescription`、`prescription_item`、`pharmacy_check_in`（`S4～S6`，`V5`） | `V5` 已建表并通过 `FlywaySchemaMigrationTest`；业务接口 Wave 7C 落地 |
| 患者过敏史主域（v2.0） | `allergy_profile`、`patient_allergy`、`allergy_event`（`S8～S10`，`V5`） | `V5` 已建表并通过 `FlywaySchemaMigrationTest`；业务接口 Wave 7A 落地 |

> 核对方式：MySQL 8 执行 Flyway `V1`～`V5` 后查询 `information_schema.tables WHERE table_schema = 'inpatient_emr'`，预期 `COUNT(*) = 48`（v1.4 既有 39 表 + v2.0 三组联合新增 9 表）。

## 三、接口覆盖摘要（当前已实现 121 业务端点 / v2.0 目标 150 接口）

| 端点组 | 模块范围 | 覆盖要点 | 状态 |
| --- | --- | --- | --- |
| A/B/C | 入院申请、住院号、病区床位、责任医生 | 创建/接收/取消/重发、占床/换床/加床审批、医生指派与接收；角色与病区范围校验 | 已实现并契约通过 |
| D/E | 住院医嘱、护理执行 | 医嘱开立/校对/停嘱/作废、执行计划、护理任务派工/执行/完成/跳过、工作量 | 已实现并契约通过 |
| F/G | 双轨 EMR、质控、签名归档 | 门诊/住院病历版本、AI 证据、签名、归档、质控退回与修订 | 已实现并契约通过 |
| H | 出院与费用结算 | 出院发起、费用锁批、`PAY-C02` 实付核验、完成/取消与退费 | 已实现并场景 5/6 通过 |
| I | 高级配置 I-16～I-26 | 楼层布局版本、责任护士分区、RAG 文档（仅 `fileId`）与 Skill 路由 | 已实现并契约/回归通过 |
| J/K/L | 对外只读共享、AI 工具、危急值/SBAR 交接班 | J-01～J-06 scope 鉴权；K-01/K-02 确认令牌；L-01～L-03 签收与交接班 | 已实现并契约通过 |
| M | 医生问病 | M-01～M-04：`GET/PUT /outpatient-visits/{registrationId}/consultation` 与 `GET/PUT /encounters/{encounterId}/consultation` | 已实现并契约通过 |

- 全服务注册路由由 `AdvancedConfigAndReleaseContractTest` 收官审计：`routes.size() >= 120`；**当前已实现业务端点共 121 个**（v1.4 契约 120 个 + Wave 5 补充的只读查询 `H-02b`；`H-02b` 不计入三组联合上游 150 契约总数；另含 `/health`、`/demo-auth` 演示入口）。
- **v2.0 三组联合设计目标共 150 个接口**（v1.4 契约 120 + Wave 7 新增 30：`N-01～05`、`SH-EXAM-01～06`、`SH-CHK-01～04`、`SH-EMR-01～03`、`SH-RX-01～07`、`ALG-01～05`），新增 30 个接口按 Wave 7A～7C 分波次交付。
- 核对结果：`AdvancedConfigAndReleaseContractTest.shouldRegisterAllInpatientEndpointsIncludingI16ToI26` 通过（实测业务注册路由 ≥ 120，涵盖模块 A～M、J、K、L、I-16～I-26 与 H-02b）。

## 四、6 项首轮联调验收核对表

| # | 验收项 | 验收标准 | 证据/结论 |
| --- | --- | --- | --- |
| 1 | 主链闭环 | 入院申请 → 接收/占床 → 责任医生 → 医嘱/校对/护理 → 双轨病历编辑 → 签名 → 归档 → 出院结算主链可完整走通 | [ ] 待联调实测，记录时间与操作人：`____` |
| 2 | 医疗安全红线 | 未签名不可归档、确认令牌不可复用；危急值签收仅医生三角色可操作且自动生成 `DRAFT` 病程草稿；归档不可变、质控退回产生新版本 | [ ] 待联调实测，通过/阻断项：`____` |
| 3 | 幂等与并发 | 重复 `Idempotency-Key` 返回同一结果，同键异体 409/50008；床位不可并发占用，危急值/EMR/出院版本冲突返回 409/50007 且前端自动刷新保留提示 | [ ] 待联调实测，通过/阻断项：`____` |
| 4 | 权限与病区范围 | 7 角色 RBAC 正确，ADMIN 无临床签字权；跨病区/跨患者访问返回 403/50003；`/handover` 仅临床六角色可达，ADMIN 回落 `/config` | [ ] 待联调实测，通过/阻断项：`____` |
| 5 | AI 与外部依赖降级 | AI 生成失败/超时可转手工编辑不阻塞主链；RAG 检索不足或外部依赖失败显式降级/424 不编造依据；病历/日志无真实患者敏感信息与密钥 | [ ] 待联调实测，通过/阻断项：`____` |
| 6 | 高级配置与对外共享 | I-16～I-26 配置落库并驱动 RAG/Skill 路由与分区标志；J-01～J-06 scope 鉴权返回最新有效归档并在质控退回时透出 `qcRevisionNotice`；容器化部署烟雾验收通过 | [ ] 待联调实测，通过/阻断项：`____` |

## 五、Flyway `V1`～`V5` 路径与执行证据占位

| 版本 | 路径 | 内容摘要 | 实测证据占位 |
| --- | --- | --- | --- |
| `V1` | `backend/inpatient-emr-service/src/main/resources/db/migration/V1__init_inpatient_emr_v1_3.sql` | v1.3 基础 38 张表、索引与字典 | [ ] `flyway_schema_history` 成功版本、执行时间：`____` |
| `V2` | `backend/inpatient-emr-service/src/main/resources/db/migration/V2__allow_encounter_reissue.sql` | 住院号重发与索引调整 | [ ] 成功/时间：`____` |
| `V3` | `backend/inpatient-emr-service/src/main/resources/db/migration/V3__support_outpatient_emr.sql` | 门诊双轨 EMR 字段与约束 | [ ] 成功/时间：`____` |
| `V4` | `backend/inpatient-emr-service/src/main/resources/db/migration/V4__add_consultation_record_and_extend_ai_generation.sql` | 第 39 张表 `consultation_record` 与 AI 生成关联扩展 | [ ] 成功/时间：`____` |
| `V5` | `backend/inpatient-emr-service/src/main/resources/db/migration/V5__three_group_outpatient_and_allergy.sql` | v2.0 三组联合新增 9 张表（`S1～S10`：检查/处方/签到与过敏史主域） | [ ] 成功/时间：`____` |
| 表数核对 | `information_schema.tables WHERE table_schema='inpatient_emr'` | 预期 48 张表（v1.4 39 表 + v2.0 9 表） | [ ] 实测表数：`____` |

## 六、安全与边界复核清单

- [ ] 未修改联合设计冻结字段/状态码/错误码；如确需调整已获负责人确认并同步文档。
- [ ] 无跨库 JOIN、无直连余组数据库、无旧占位路径兼容路由。
- [ ] 无 JPA 写模型、无 `AUTO_INCREMENT` 主键、无物理删除已记账费用项。
- [ ] 日志/前端/脚本无真实密钥、Token、患者敏感信息；`storage` 实际路径字段不出现在高级配置前端 DTO/页面（仅受控 `fileId`）。
- [ ] 过敏 `UNKNOWN` 不显示为无过敏，医保类型未知存 `NULL` 不默认 `SELF_PAY`，危急值/RAG 失败显式降级。
- [ ] 未提交 `deploy/.env`、后端 `target/`、前端 `dist/`、`.agent-handoff/` 等本地临时产物。
- [ ] 创建 PR 前确认 GitHub 页面 `base: develop`，标题以 `[shen]` 开头，正文按根 `README.md` 模板填写并附本核验单实测证据。
