# CareLink Inpatient EMR runtime smoke check (Windows PowerShell 5.1 & PowerShell 7+ compatible).
# Uses local demo profile login (RESIDENT) by default; pass -Token <jwt> for joint / non-demo environments.
param(
    [string]$BaseUrl = "http://localhost:8082",
    [string]$FrontendUrl = "http://localhost:8080",
    [string]$Token = "",
    [switch]$IncludeFrontend
)

$ErrorActionPreference = "Stop"

function Write-Step {
    param([string]$Message)
    Write-Host "[smoke] $Message"
}

function Assert-ApiOk {
    param($Response, [string]$Label)
    if ($null -eq $Response -or $null -eq $Response.code -or [int]$Response.code -ne 200) {
        throw "$Label returned non-200 envelope"
    }
}

try {
    $base = $BaseUrl.TrimEnd('/')
    Write-Step "GET $base/actuator/health"
    $actuator = Invoke-RestMethod -Uri "$base/actuator/health" -Method Get -TimeoutSec 15
    if ($actuator.status -ne "UP") {
        throw "actuator health status is not UP"
    }
    Write-Step "actuator health: $($actuator.status)"

    Write-Step "GET $base/api/inpatient/v1/health"
    $health = Invoke-RestMethod -Uri "$base/api/inpatient/v1/health" -Method Get -TimeoutSec 15
    Assert-ApiOk -Response $health -Label "service health"

    $token = $Token.Trim()
    if ([string]::IsNullOrWhiteSpace($token)) {
        Write-Step "no -Token provided; using local demo profile login (POST /demo-auth/token, RESIDENT)"
        $loginBody = '{"role":"RESIDENT"}'
        try {
            $login = Invoke-RestMethod -Uri "$base/api/inpatient/v1/demo-auth/token" -Method Post -ContentType "application/json" -Body $loginBody -TimeoutSec 15
            Assert-ApiOk -Response $login -Label "demo login"
            $token = [string]$login.data.token
        } catch {
            throw "demo login failed; local demo profile may be disabled (joint mode): pass -Token <jwt> instead. $($_.Exception.Message)"
        }
        if ([string]::IsNullOrWhiteSpace($token)) {
            throw "demo login did not return token"
        }
    } else {
        Write-Step "using provided -Token (demo login skipped)"
    }
    $headers = @{ Authorization = "Bearer $token" }

    Write-Step "GET $base/api/inpatient/v1/wards"
    $wards = Invoke-RestMethod -Uri "$base/api/inpatient/v1/wards" -Method Get -Headers $headers -TimeoutSec 15
    Assert-ApiOk -Response $wards -Label "wards"

    $readPaths = @(
        "/api/inpatient/v1/config/room-types",
        "/api/inpatient/v1/config/rag-docs?status=ACTIVE",
        "/api/inpatient/v1/config/rag-skills"
    )
    foreach ($path in $readPaths) {
        Write-Step "GET $base$path"
        $response = Invoke-RestMethod -Uri "$base$path" -Method Get -Headers $headers -TimeoutSec 15
        Assert-ApiOk -Response $response -Label $path
    }

    $wardRows = @($wards.data)
    if ($wardRows.Count -gt 0) {
        $wardId = [string]$wardRows[0].wardId
        if (-not [string]::IsNullOrWhiteSpace($wardId)) {
            $encodedWard = [System.Uri]::EscapeDataString($wardId)
            $wardPaths = @(
                "/api/inpatient/v1/wards/$encodedWard/critical-values",
                "/api/inpatient/v1/wards/$encodedWard/handover-report?shiftCode=DAY"
            )
            foreach ($path in $wardPaths) {
                Write-Step "GET $base$path"
                $response = Invoke-RestMethod -Uri "$base$path" -Method Get -Headers $headers -TimeoutSec 15
                Assert-ApiOk -Response $response -Label $path
            }
        }
    }

    if ($IncludeFrontend) {
        $front = $FrontendUrl.TrimEnd('/')
        Write-Step "GET $front/"
        $page = Invoke-WebRequest -Uri "$front/" -UseBasicParsing -TimeoutSec 15
        if ([int]$page.StatusCode -ne 200) {
            throw "frontend root returned HTTP $($page.StatusCode)"
        }
    }

    Write-Host "[smoke] all checks passed"
    exit 0
} catch {
    Write-Host "[smoke] FAILED: $($_.Exception.Message)"
    exit 1
}
