$ErrorActionPreference = "Stop"

$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$deployDir = Split-Path -Parent $scriptDir
$rootDir = Split-Path -Parent $deployDir
$failures = New-Object System.Collections.Generic.List[string]
$checks = 0

function Add-Failure {
    param([string]$Message)
    $script:failures.Add($Message) | Out-Null
    Write-Host ("[FAIL] " + $Message)
}

function Check-True {
    param([bool]$Condition, [string]$Message)
    $script:checks = $script:checks + 1
    if ($Condition) {
        Write-Host ("[PASS] " + $Message)
    } else {
        Add-Failure $Message
    }
}

function Read-RequiredFile {
    param([string]$Path)
    if (-not (Test-Path -LiteralPath $Path)) {
        Add-Failure ("Missing required file: " + $Path)
        return ""
    }
    return [System.IO.File]::ReadAllText($Path)
}

$composePath = Join-Path $deployDir "docker-compose.yml"
$backendDockerfilePath = Join-Path $deployDir "backend.Dockerfile"
$frontendDockerfilePath = Join-Path $deployDir "frontend.Dockerfile"
$nginxPath = Join-Path $deployDir "nginx.conf"
$envExamplePath = Join-Path $deployDir ".env.example"
$smokePath = Join-Path $scriptDir "smoke-check.ps1"
$readmePath = Join-Path $deployDir "README.md"
$prChecklistPath = Join-Path $deployDir "PR_CHECKLIST.md"
$dockerignorePath = Join-Path $rootDir ".dockerignore"
$designDocDir = Get-ChildItem -LiteralPath $rootDir -Directory | Where-Object { $_.Name -like "T4-3_*" } | Select-Object -First 1
$handoffDocPath = if ($designDocDir) { Join-Path $designDocDir.FullName ($designDocDir.Name.Replace("设计文档", "交接文档") + ".md") } else { "" }
$v2AlignDocPath = if ($designDocDir) { Join-Path (Join-Path $designDocDir.FullName "docs") "T4-3_v2_0_三组联合对齐说明.md" } else { "" }
$designReadmePath = if ($designDocDir) { Join-Path $designDocDir.FullName "README.md" } else { "" }
$designIndexHtmlPath = if ($designDocDir) { Join-Path $designDocDir.FullName "00_交付索引.html" } else { "" }

$compose = Read-RequiredFile $composePath
$backendDockerfile = Read-RequiredFile $backendDockerfilePath
$frontendDockerfile = Read-RequiredFile $frontendDockerfilePath
$nginx = Read-RequiredFile $nginxPath
$envExample = Read-RequiredFile $envExamplePath
$smoke = Read-RequiredFile $smokePath
$readme = Read-RequiredFile $readmePath
$prChecklist = Read-RequiredFile $prChecklistPath
$dockerignore = Read-RequiredFile $dockerignorePath
$handoffDoc = if ($handoffDocPath) { Read-RequiredFile $handoffDocPath } else { "" }
$v2AlignDoc = if ($v2AlignDocPath) { Read-RequiredFile $v2AlignDocPath } else { "" }
$designReadme = if ($designReadmePath) { Read-RequiredFile $designReadmePath } else { "" }
$designIndexHtml = if ($designIndexHtmlPath) { Read-RequiredFile $designIndexHtmlPath } else { "" }

# ---- docker-compose.yml ----
Check-True ($compose -match '(?m)^\s{2}mysql:\s*$') "compose defines mysql service"
Check-True ($compose -match '(?m)^\s{2}redis:\s*$') "compose defines redis service"
Check-True ($compose -match '(?m)^\s{2}inpatient-emr-service:\s*$') "compose defines inpatient-emr-service"
Check-True ($compose -match '(?m)^\s{2}inpatient-frontend:\s*$') "compose defines inpatient-frontend"
Check-True ($compose -match 'image:\s*mysql:8\.0') "compose uses mysql:8.0"
Check-True ($compose -match 'image:\s*redis:7-alpine') "compose uses redis:7-alpine"
Check-True ($compose -match 'utf8mb4') "compose configures utf8mb4 for mysql"
$healthcheckCount = ([regex]::Matches($compose, '(?m)^\s*healthcheck:\s*$')).Count
Check-True ($healthcheckCount -ge 4) "compose defines healthcheck for all 4 services"
$healthyDependsCount = ([regex]::Matches($compose, 'condition:\s*service_healthy')).Count
Check-True ($healthyDependsCount -ge 2) "compose depends_on uses service_healthy for hard dependencies (mysql + backend)"
Check-True ($compose -match 'condition:\s*service_started' -and $compose -match 'required:\s*false') "compose marks degradable redis dependency as service_started + required:false"
Check-True ($compose -match 'context:\s*\.\.') "compose build context points to repository root"
Check-True ($compose -match 'dockerfile:\s*deploy/backend\.Dockerfile') "compose references deploy/backend.Dockerfile"
Check-True ($compose -match 'dockerfile:\s*deploy/frontend\.Dockerfile') "compose references deploy/frontend.Dockerfile"
Check-True ($compose -match '\$\{MYSQL_ROOT_PASSWORD\}') "compose references MYSQL_ROOT_PASSWORD via env interpolation"
Check-True ($compose -match '\$\{MYSQL_PASSWORD\}') "compose references MYSQL_PASSWORD via env interpolation"
Check-True ($compose -match '\$\{REDIS_PASSWORD\}') "compose references REDIS_PASSWORD via env interpolation"
Check-True ($compose -match '\$\{CARELINK_JWT_SECRET\}') "compose references CARELINK_JWT_SECRET via env interpolation"
Check-True ($compose -match '\$\{CARELINK_GATEWAY_SECRET') "compose maps CARELINK_GATEWAY_SECRET"
Check-True ($compose -match '\$\{CARELINK_TRUST_GATEWAY_HEADERS') "compose maps CARELINK_TRUST_GATEWAY_HEADERS"
Check-True ($compose -match '\$\{NACOS_ENABLED') "compose maps NACOS_ENABLED"
Check-True ($compose -match '\$\{NACOS_SERVER_ADDR') "compose maps NACOS_SERVER_ADDR"
Check-True ($compose -match '\$\{NACOS_NAMESPACE') "compose maps NACOS_NAMESPACE"
Check-True ($compose -match '\$\{NACOS_GROUP') "compose maps NACOS_GROUP"
Check-True ($compose -match '\$\{CARELINK_LI_BASE_URL') "compose maps CARELINK_LI_BASE_URL"
foreach ($tokenKey in @("CARELINK_YU_SERVICE_TOKEN", "CARELINK_LI_SERVICE_TOKEN", "CARELINK_LI_EXAM_TOKEN", "CARELINK_SHEN_GRANT_KEY", "CARELINK_LI_GRANT_PRIVATE_KEY", "CARELINK_LI_GRANT_KID", "CARELINK_YU_JWT_ENABLED", "CARELINK_YU_JWT_KEY", "CARELINK_YU_AUTH_BASE_URL", "CARELINK_YU_INBOUND_TOKEN", "CARELINK_LI_INBOUND_TOKEN", "CARELINK_LI_EMR_READ_ENABLED", "CARELINK_INBOUND_SERVICE_TOKEN", "CARELINK_INTERNAL_ACCEPT_SERVICE_TOKEN", "CARELINK_INTERNAL_SERVICE_TOKEN_ACTOR_ENABLED", "CARELINK_INTERNAL_SERVICE_TOKEN_ACTOR_NOT_REQUIRED", "CARELINK_LOCAL_AI_ENABLED", "CARELINK_LOCAL_AI_BASE_URL", "CARELINK_LOCAL_AI_API_KEY", "CARELINK_LOCAL_AI_MODEL", "CARELINK_LOCAL_AI_TIMEOUT_MS", "CARELINK_LOCAL_AI_TEMPERATURE", "CARELINK_SNOWFLAKE_WORKER_ID", "CARELINK_SNOWFLAKE_DATACENTER_ID", "CARELINK_APP_NAME", "CARELINK_NACOS_GROUP")) {
    Check-True ($compose -match ('\$\{' + $tokenKey)) ("compose maps " + $tokenKey)
}

$secretAssignments = [regex]::Matches(
    $compose,
    '(?m)^\s*(MYSQL_ROOT_PASSWORD|MYSQL_PASSWORD|REDIS_PASSWORD|CARELINK_JWT_SECRET|CARELINK_INTERNAL_SERVICE_SECRET|CARELINK_GATEWAY_SECRET|CARELINK_EMR_SIGNATURE_SECRET|CARELINK_YU_SERVICE_TOKEN|CARELINK_LI_SERVICE_TOKEN|CARELINK_LI_EXAM_TOKEN|CARELINK_SHEN_GRANT_KEY|CARELINK_LI_GRANT_PRIVATE_KEY|CARELINK_YU_JWT_KEY|CARELINK_YU_INBOUND_TOKEN|CARELINK_LI_INBOUND_TOKEN|CARELINK_INBOUND_SERVICE_TOKEN|CARELINK_LOCAL_AI_API_KEY)\s*:\s*(.+?)\s*$'
)
$hardcodedSecrets = New-Object System.Collections.Generic.List[string]
foreach ($match in $secretAssignments) {
    $key = $match.Groups[1].Value
    $value = $match.Groups[2].Value.Trim()
    if (-not $value.StartsWith('${')) {
        $hardcodedSecrets.Add($key) | Out-Null
    }
}
Check-True ($secretAssignments.Count -ge 5) "compose declares secret env references"
Check-True ($hardcodedSecrets.Count -eq 0) ("compose contains no hardcoded passwords/secrets (" + ($hardcodedSecrets -join ", ") + ")")

# ---- backend.Dockerfile ----
$backendFromCount = ([regex]::Matches($backendDockerfile, '(?m)^FROM\s+')).Count
Check-True ($backendFromCount -ge 2) "backend Dockerfile is multi-stage"
Check-True ($backendDockerfile -match 'maven:3\.9-eclipse-temurin-21') "backend builder uses maven:3.9-eclipse-temurin-21"
Check-True ($backendDockerfile -match 'eclipse-temurin:21-jre-alpine') "backend runtime uses eclipse-temurin:21-jre-alpine"
Check-True ($backendDockerfile -match '(?m)^USER\s+(?!root\b)\S+') "backend runtime switches to non-root USER"
Check-True ($backendDockerfile -match '(?m)^EXPOSE\s+8082') "backend exposes port 8082"
Check-True ($backendDockerfile -match 'HEALTHCHECK') "backend defines HEALTHCHECK"
Check-True ($backendDockerfile -match '/actuator/health') "backend healthcheck targets /actuator/health"
Check-True (-not ($backendDockerfile -match '(?i)(password|secret)\s*=\s*["''][^"'']+["'']')) "backend Dockerfile has no inline secret"

# ---- frontend.Dockerfile ----
$frontendFromCount = ([regex]::Matches($frontendDockerfile, '(?m)^FROM\s+')).Count
Check-True ($frontendFromCount -ge 2) "frontend Dockerfile is multi-stage"
Check-True ($frontendDockerfile -match 'node:22-alpine') "frontend builder uses node:22-alpine"
Check-True ($frontendDockerfile -match 'nginx:1\.27-alpine') "frontend runtime uses nginx:1.27-alpine"
Check-True ($frontendDockerfile -match 'COPY deploy/nginx\.conf') "frontend copies deploy/nginx.conf"
Check-True ($frontendDockerfile -match '/usr/share/nginx/html') "frontend copies dist into nginx html root"
Check-True ($frontendDockerfile -match '(?m)^USER\s+(?!root\b)\S+') "frontend runtime switches to non-root USER"
Check-True ($frontendDockerfile -match '(?m)^EXPOSE\s+8080') "frontend exposes port 8080"
Check-True ($frontendDockerfile -match 'HEALTHCHECK') "frontend defines HEALTHCHECK"

# ---- nginx.conf ----
Check-True ($nginx -match 'try_files\s+\$uri\s+\$uri/\s+/index\.html') "nginx SPA fallback try_files configured"
Check-True ($nginx -match 'proxy_pass\s+http://inpatient-emr-service:8082') "nginx proxies to inpatient-emr-service:8082"
$proxyPassCount = ([regex]::Matches($nginx, 'proxy_pass\s+http://inpatient-emr-service:8082')).Count
Check-True ($proxyPassCount -eq 2) "nginx proxies only /api/ and /open/ (internal not publicly proxied)"
Check-True ($nginx -match '(?m)^\s*location\s+/api/\s*\{') "nginx defines /api/ location"
Check-True ($nginx -match '(?m)^\s*location\s+/open/\s*\{') "nginx defines /open/ location"
Check-True ($nginx -match '(?m)^\s*location\s+/internal/\s*\{\s*return\s+404;') "nginx blocks /internal/ with 404"
Check-True ($nginx -match 'proxy_buffering\s+off') "nginx disables proxy_buffering for SSE"

# ---- .env.example ----
$requiredEnvKeys = @(
    "FRONTEND_PORT",
    "BACKEND_PORT",
    "MYSQL_PORT",
    "REDIS_PORT",
    "MYSQL_DATABASE",
    "MYSQL_USER",
    "MYSQL_PASSWORD",
    "MYSQL_ROOT_PASSWORD",
    "REDIS_PASSWORD",
    "SPRING_PROFILES_ACTIVE",
    "CARELINK_DEMO_AUTH_ENABLED",
    "CARELINK_SEED_ENABLED",
    "CARELINK_INTEGRATION_MODE",
    "CARELINK_JWT_SECRET",
    "CARELINK_INTERNAL_SERVICE_ID",
    "CARELINK_INTERNAL_SERVICE_SECRET",
    "CARELINK_GATEWAY_SECRET",
    "CARELINK_TRUST_GATEWAY_HEADERS",
    "CARELINK_EMR_SIGNATURE_SECRET",
    "NACOS_ENABLED",
    "NACOS_SERVER_ADDR",
    "NACOS_NAMESPACE",
    "NACOS_GROUP",
    "CARELINK_LI_BASE_URL",
    "CARELINK_YU_SERVICE_TOKEN",
    "CARELINK_LI_SERVICE_TOKEN",
    "CARELINK_LI_EXAM_TOKEN",
    "CARELINK_SHEN_GRANT_KEY",
    "CARELINK_LI_GRANT_PRIVATE_KEY",
    "CARELINK_LI_GRANT_KID",
    "CARELINK_YU_JWT_ENABLED",
    "CARELINK_YU_JWT_KEY",
    "CARELINK_YU_AUTH_BASE_URL",
    "CARELINK_APP_NAME",
    "CARELINK_NACOS_GROUP",
    "CARELINK_YU_INBOUND_TOKEN",
    "CARELINK_LI_INBOUND_TOKEN",
    "CARELINK_LI_EMR_READ_ENABLED",
    "CARELINK_INBOUND_SERVICE_TOKEN",
    "CARELINK_INTERNAL_ACCEPT_SERVICE_TOKEN",
    "CARELINK_INTERNAL_SERVICE_TOKEN_ACTOR_ENABLED",
    "CARELINK_INTERNAL_SERVICE_TOKEN_ACTOR_NOT_REQUIRED",
    "CARELINK_LOCAL_AI_ENABLED",
    "CARELINK_LOCAL_AI_BASE_URL",
    "CARELINK_LOCAL_AI_API_KEY",
    "CARELINK_LOCAL_AI_MODEL",
    "CARELINK_LOCAL_AI_TIMEOUT_MS",
    "CARELINK_LOCAL_AI_TEMPERATURE",
    "CARELINK_SNOWFLAKE_WORKER_ID",
    "CARELINK_SNOWFLAKE_DATACENTER_ID"
)
foreach ($key in $requiredEnvKeys) {
    # 服务令牌在示例中留空（真实值联调时注入），其余键须有占位值。
    $valuePattern = if ($key -like '*_SERVICE_TOKEN' -or $key -like '*_INBOUND_TOKEN' -or $key -like '*_API_KEY' -or $key -eq 'CARELINK_SHEN_GRANT_KEY' -or $key -eq 'CARELINK_LI_GRANT_PRIVATE_KEY' -or $key -eq 'CARELINK_YU_JWT_KEY' -or $key -like 'CARELINK_SNOWFLAKE_*') { '=.*$' } else { '=.+$' }
    $pattern = '(?m)^' + [regex]::Escape($key) + $valuePattern
    Check-True ($envExample -match $pattern) (".env.example defines " + $key)
}
Check-True ($envExample -match 'local-stub') ".env.example documents local-stub mode"
Check-True ($envExample -match 'CARELINK_INTEGRATION_MODE=joint') ".env.example documents joint mode switch"
Check-True ($envExample -match '(?i)placeholder|local-demo|change-me') ".env.example marks values as local demo placeholders"

# ---- .dockerignore ----
Check-True ($dockerignore -match '(?m)^\*\*/node_modules\s*$') ".dockerignore ignores **/node_modules"
Check-True ($dockerignore -match '(?m)^frontend/dist\s*$') ".dockerignore ignores frontend/dist"
Check-True ($dockerignore -match '(?m)^backend/target\s*$') ".dockerignore ignores backend/target"
Check-True ($dockerignore -match '(?m)^\.git\s*$') ".dockerignore ignores .git"
Check-True ($dockerignore -match '(?m)^\.env\s*$') ".dockerignore ignores .env"
Check-True ($dockerignore -match '(?m)^deploy/\.env\s*$') ".dockerignore ignores deploy/.env"
Check-True ($dockerignore -match '(?m)^\.agent-handoff\s*$') ".dockerignore ignores .agent-handoff"
Check-True ($dockerignore -match '(?m)^inpatient-emr-prototype\s*$') ".dockerignore ignores inpatient-emr-prototype"
Check-True ($dockerignore -match '(?m)^T4-3_') ".dockerignore ignores design document directory"

# ---- scripts and docs ----
Check-True ($smoke -match '/actuator/health') "smoke-check.ps1 checks /actuator/health"
Check-True ($smoke -match 'demo-auth/token') "smoke-check.ps1 supports local demo login"
Check-True ($smoke -match '\$Token') "smoke-check.ps1 supports -Token for joint/non-demo environments"
Check-True (-not ($smoke -match '&&|\|\|')) "smoke-check.ps1 avoids && and || for PowerShell 5.1"
Check-True ($readme -match 'docker compose') "deploy/README.md documents Docker Compose startup"
Check-True ($readme -match 'joint') "deploy/README.md documents joint integration mode"
Check-True ($readme -match '-Token') "deploy/README.md documents smoke-check -Token option"
Check-True ($prChecklist -match 'base:\s*develop') "PR_CHECKLIST.md specifies base: develop"
Check-True ($prChecklist -match '## 二、48 张表覆盖摘要') "PR_CHECKLIST.md documents 48 tables coverage section (three-group v2.0)"
Check-True ($prChecklist -match 'COUNT\(\*\)\s*=\s*48') "PR_CHECKLIST.md expects COUNT(*) = 48 after Flyway V1-V5"
Check-True ($prChecklist -match '150') "PR_CHECKLIST.md records 150 three-group v2.0 contract interfaces"
Check-True ($prChecklist -match '151') "PR_CHECKLIST.md records 151 implemented business endpoints"
Check-True ($prChecklist -match 'H-02b') "PR_CHECKLIST.md explains 151 endpoint accounting with H-02b"
Check-True ($prChecklist -match 'ThreeGroupV2ReleaseAuditContractTest') "PR_CHECKLIST.md references ThreeGroupV2ReleaseAuditContractTest"
Check-True ($prChecklist -match '/outpatient') "PR_CHECKLIST.md documents /outpatient station"
Check-True ($prChecklist -match 'outpatient-visits') "PR_CHECKLIST.md documents authoritative M-01/M-02 route"
Check-True ($prChecklist -match '## 五、Flyway `V1`～`V5`') "PR_CHECKLIST.md documents Flyway V1-V5 section"
Check-True ($prChecklist -match 'V5__three_group_outpatient_and_allergy') "PR_CHECKLIST.md records Flyway V5 migration path"
Check-True (-not ($prChecklist -match '## 二、39 张表覆盖摘要')) "PR_CHECKLIST.md has no stale 39 tables section heading"
Check-True (-not ($prChecklist -match 'COUNT\(\*\)\s*=\s*39')) "PR_CHECKLIST.md has no stale COUNT(*) = 39 expectation"
Check-True (-not ($prChecklist -match '## 五、Flyway `V1`～`V4`')) "PR_CHECKLIST.md has no stale Flyway V1-V4 section heading"
$staleEndpointPattern = '121\s*个?业务端点|已实现\s*121\b|实际注册[^。\r\n]*121|分波次(落地|实现|推进)|后续.*Wave\s*7|Wave\s*7.*(后续|待|分波)'
Check-True (-not ($prChecklist -match $staleEndpointPattern)) "PR_CHECKLIST.md has no stale 121-only or pending-Wave-7 wording"
Check-True ($handoffDoc -match '48\s*张') "handoff doc records 48 tables"
Check-True ($handoffDoc -match '150\s*个') "handoff doc records 150 three-group contract interfaces"
Check-True ($handoffDoc -match '151\s*个?业务端点') "handoff doc records 151 implemented business endpoints"
Check-True ($handoffDoc -match 'H-02b') "handoff doc explains H-02b accounting"
Check-True ($handoffDoc -match '/outpatient') "handoff doc references /outpatient station"
Check-True (-not ($handoffDoc -match $staleEndpointPattern)) "handoff doc has no stale 121-only or pending-Wave-7 wording"
Check-True ($v2AlignDoc -match '151\s*个?业务端点') "v2.0 alignment doc records 151 implemented business endpoints"
Check-True (-not ($v2AlignDoc -match $staleEndpointPattern)) "v2.0 alignment doc has no stale 121-only or pending-Wave-7 wording"
Check-True ($designReadme -match '151\s*个?业务端点') "design README records 151 implemented business endpoints"
Check-True (-not ($designReadme -match $staleEndpointPattern)) "design README has no stale 121-only or pending-Wave-7 wording"
Check-True ($designIndexHtml -match '151\s*个?业务端点') "design index HTML records 151 implemented business endpoints"
Check-True (-not ($designIndexHtml -match $staleEndpointPattern)) "design index HTML has no stale 121-only or pending-Wave-7 wording"

Write-Host ""
Write-Host ("[validate-deploy] checks=" + $checks + " failures=" + $failures.Count)
if ($failures.Count -gt 0) {
    exit 1
}
Write-Host "[validate-deploy] PASS"
exit 0
