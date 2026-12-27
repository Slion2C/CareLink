# CareLink 住院病历助手 · 容器化部署与一键联调

本目录提供 `inpatient-emr-service` 与前端 Vue 3 应用的 Docker Compose 编排包、离线静态校验脚本与运行中实例烟雾验收脚本。部署包只读取环境变量，不包含任何生产密钥；`.env.example` 中的值均为本地演示占位值。

## 目录说明

| 文件 | 用途 |
| --- | --- |
| `backend.Dockerfile` | 后端多阶段构建：`maven:3.9-eclipse-temurin-21` 构建，`eclipse-temurin:21-jre-alpine` 以非 root 用户 `carelink` 运行，暴露 `8082`，健康检查 `/actuator/health` |
| `frontend.Dockerfile` | 前端多阶段构建：`node:22-alpine` 执行 `npm ci` 与 `vite build`，`nginx:1.27-alpine` 以非 root 用户 `nginx` 托管 `dist/` 并反向代理后端，暴露 `8080` |
| `nginx.conf` | SPA `try_files $uri $uri/ /index.html`；`/api/`、`/open/` 代理至 `http://inpatient-emr-service:8082` 并关闭 `proxy_buffering` 支持 SSE；`/internal/` 与 `/actuator/` 不经前端代理暴露（直接 404），内部调用与指标抓取直连后端端口 |
| `docker-compose.yml` | 编排 `mysql`（8.0，自动创建 `inpatient_emr` 与 `utf8mb4`）、`redis`（7-alpine，参考数据缓存与限流计数，关持久化、限内存）、`inpatient-emr-service`、`inpatient-frontend`；MySQL 为后端硬依赖（`service_healthy`），Redis 可降级、非启动硬依赖 |
| `.env.example` | 环境变量示例与 `local-stub` / `joint` 切换说明 |
| `scripts/smoke-check.ps1` | 面向运行中实例的 `/actuator/health`、关键只读端点烟雾验收；默认依赖本地演示 profile 登录，`joint` 环境可用 `-Token` 直接传入 JWT（兼容 Windows PowerShell 5.1） |
| `scripts/validate-deploy.ps1` | 离线静态校验脚本，验证 Compose、Dockerfile、Nginx、环境变量示例与文档完整性 |

## 本地演示态一键启动（local-stub）

前置：本机已安装 Docker Desktop / Docker Engine 与 Docker Compose v2。

```powershell
Set-Location D:\CareLink
Copy-Item deploy\.env.example deploy\.env
# 仅本地演示可直接使用占位值；如需修改端口或口令，请编辑 deploy\.env
docker compose -f deploy\docker-compose.yml --env-file deploy\.env up -d --build
docker compose -f deploy\docker-compose.yml --env-file deploy\.env ps
```

等待 `inpatient-emr-service` 健康后访问：

- 前端入口：`http://localhost:8080`（由 `FRONTEND_PORT` 控制）
- 后端直连：`http://localhost:8082`（由 `BACKEND_PORT` 控制）
- 后端健康检查：`http://localhost:8082/actuator/health`
- 接口文档：默认关闭；本地调试设 `CARELINK_SWAGGER_ENABLED=true` 后访问 `http://localhost:8082/swagger-ui.html`

首次启动时后端 Flyway 会自动执行全部迁移（当前 `V1`～`V19`，以 `backend/inpatient-emr-service/src/main/resources/db/migration/` 为准），在 MySQL 8 的 `inpatient_emr` 库中创建 57 张业务表（不含 `flyway_schema_history`）；`local` profile 打开演示登录与种子字典，可在登录页直接选择 7 个演示角色体验。

### 一键烟雾验收

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File D:\CareLink\deploy\scripts\smoke-check.ps1 -BaseUrl http://localhost:8082 -IncludeFrontend
```

说明：

- 默认（不传 `-Token`）依赖本地演示 profile（`local` / `CARELINK_DEMO_AUTH_ENABLED=true`），脚本会调用 `POST /api/inpatient/v1/demo-auth/token` 获取 `RESIDENT` 演示 JWT，并默认种子病区已存在。
- 在 `joint` 联调或关闭演示登录的环境下，演示登录会失败，请改为传入已有 JWT：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File D:\CareLink\deploy\scripts\smoke-check.ps1 -BaseUrl http://localhost:8082 -Token "<jwt>" -IncludeFrontend
```

- 如仅启动后端，可不传 `-IncludeFrontend`。

### 常用运维命令

```powershell
docker compose -f deploy\docker-compose.yml --env-file deploy\.env logs -f inpatient-emr-service
docker compose -f deploy\docker-compose.yml --env-file deploy\.env down
# 同时清空本地 MySQL 数据卷（Redis 关持久化无数据卷；谨慎，仅本地演示环境）
docker compose -f deploy\docker-compose.yml --env-file deploy\.env down -v
```

## 离线部署包静态校验

无需 Docker 守护进程即可校验部署包关键约束：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File D:\CareLink\deploy\scripts\validate-deploy.ps1
```

脚本退出码为 `0` 表示 Compose 服务/健康检查/无明文密钥、Dockerfile 多阶段与非 root、Nginx 代理与 SPA 回落、`.env.example` 键完整性等检查全部通过。

## 本地演示态（local-stub）与余组 `joint` 联调切换

默认 `CARELINK_INTEGRATION_MODE=local-stub`：患者/过敏、账号/医护、挂号、公共模拟缴费、公共 AI、受控文件、站内通知等跨组 Port 均使用本地内存桩，无需余组服务即可走通完整业务链。

与余组真实服务联调时，在 `deploy/.env` 中调整（不要提交含真实密钥的 `.env`）：

```dotenv
# 关闭本地演示态与种子，切到真实跨组调用
CARELINK_INTEGRATION_MODE=joint
SPRING_PROFILES_ACTIVE=default
CARELINK_DEMO_AUTH_ENABLED=false
CARELINK_SEED_ENABLED=false
CARELINK_TRUST_GATEWAY_HEADERS=false

# 按余组实际地址填写宿主机可达的公共域地址；Linux 可用 host-gateway 映射替代 host.docker.internal
CARELINK_COMMON_BASE_URL=http://host.docker.internal:8081
CARELINK_REGISTRATION_BASE_URL=http://host.docker.internal:8081
CARELINK_PAY_BASE_URL=http://host.docker.internal:8081
CARELINK_AI_BASE_URL=http://host.docker.internal:8081

# 若启用 Nacos 服务发现 / 配置中心
NACOS_ENABLED=true
NACOS_SERVER_ADDR=host.docker.internal:8848
NACOS_NAMESPACE=carelink-dev
NACOS_GROUP=DEFAULT_GROUP

# 生产或共享环境必须替换以下全部占位密钥
CARELINK_JWT_SECRET=<replace-with-strong-secret>
CARELINK_INTERNAL_SERVICE_ID=<registered-service-id>
CARELINK_INTERNAL_SERVICE_SECRET=<replace-with-strong-secret>
CARELINK_GATEWAY_SECRET=<replace-with-strong-secret>
CARELINK_EMR_SIGNATURE_SECRET=<replace-with-strong-secret>
```

切换后重新执行：

```powershell
docker compose -f deploy\docker-compose.yml --env-file deploy\.env up -d --build
```

联调模式下须确认余组公共接口地址、内部服务身份与密钥已由负责人下发；住院域仍然只通过 Port 适配器访问公共域，不直连余组数据库，不在日志或前端暴露受控文件的实际存储路径。

## Redis 缓存、限流与可观测

- **缓存**：字典/病区/RAG 配置列表、科室与护士展示名、RAG 知识语料走 Redis cache-aside（TTL + 写时失效）；不缓存病历/患者数据与医生资格等鉴权结论。Redis 停机或未配置时自动降级直查，`/actuator/health` 仍为 UP（`carelinkCache` 组件报 degraded 明细）；本地演示无 Redis 可设 `CARELINK_CACHE_ENABLED=false`。
- **限流**：`/api/`、`/open/` 固定窗口 actor/IP 双维度（Redis 计数优先、本地计数兜底），演示登录令牌与 AI 端点分档收紧，健康检查/actuator/内部接口豁免；超限返回 429 与中文提示。compose 内后端只经 nginx 暴露故默认信任 `X-Forwarded-For`，后端端口公网直连时必须设 `CARELINK_RATE_LIMIT_TRUST_FORWARDED_FOR=false`。
- **指标**：`/actuator/health` 公开探活（不露明细）；`/actuator/metrics`、`/actuator/prometheus`、`/actuator/info` 需 ADMIN JWT、内部服务密钥头或 `CARELINK_METRICS_TOKEN`（`Authorization: Bearer <token>`）鉴权，不公开。Prometheus 抓取示例：`scrape_configs` 指向后端 `8082/actuator/prometheus` 并配置 `authorization.credentials` 为该令牌。

## 安全与边界说明

- 所有数据库、Redis、JWT、内部服务与病历签名密钥均通过 `${...}` 环境变量注入；`.env` 已被根 `.gitignore` 忽略，禁止提交真实密钥。
- 仓库根 `.dockerignore` 已排除宿主机 `node_modules`、`dist`、`target`、`.git`、`.env`、`.agent-handoff`、原型与设计文档，避免污染容器构建上下文。
- MySQL 与 Redis 端口默认映射到本机便于调试；对外部署时请移除或限制宿主机端口映射，仅在 `carelink` 容器网络内暴露。
- 后端容器以非 root 用户 `carelink` 运行，前端 Nginx 以非 root 用户 `nginx` 运行。
- 本部署包面向单机演示与首轮联调，不包含 Kubernetes、生产级 TLS 终止、高可用数据库或真实医保/支付密钥配置。
