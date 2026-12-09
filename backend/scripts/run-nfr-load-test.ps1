# BiTadilat — Live HTTP Performance & Load NFR Benchmark Script (< 500 ms p95 target)
param(
    [string]$BaseUrl = "http://localhost:8090",
    [int]$RequestsPerEndpoint = 50,
    [int]$Concurrency = 10
)

$ErrorActionPreference = "Stop"

Write-Host "======================================================================" -ForegroundColor Cyan
Write-Host "  BiTadilat Performance & Load NFR Benchmark (p95 < 500 ms Target)" -ForegroundColor Cyan
Write-Host "  Target: $BaseUrl | Concurrency: $Concurrency | Requests/Endpoint: $RequestsPerEndpoint" -ForegroundColor Cyan
Write-Host "======================================================================" -ForegroundColor Cyan

# Authenticate demo accounts for protected endpoint benchmarks
$custLogin = Invoke-RestMethod -Uri "$BaseUrl/api/v1/auth/login" -Method Post -ContentType "application/json" -Body '{"identifier":"ali@bitadilat.test","password":"Demo1234!"}'
$adminLogin = Invoke-RestMethod -Uri "$BaseUrl/api/v1/auth/login" -Method Post -ContentType "application/json" -Body '{"identifier":"admin@bitadilat.test","password":"Demo1234!"}'
$custToken = $custLogin.accessToken
$adminToken = $adminLogin.accessToken

$endpoints = @(
    @{ Name = "GET /api/v1/health"; Url = "$BaseUrl/api/v1/health"; Token = $null },
    @{ Name = "GET /api/v1/categories"; Url = "$BaseUrl/api/v1/categories"; Token = $null },
    @{ Name = "GET /api/v1/districts"; Url = "$BaseUrl/api/v1/districts"; Token = $null },
    @{ Name = "GET /api/v1/me (JWT)"; Url = "$BaseUrl/api/v1/me"; Token = $custToken },
    @{ Name = "GET /api/v1/requests (JWT+DB)"; Url = "$BaseUrl/api/v1/requests?scope=active"; Token = $custToken },
    @{ Name = "GET /api/v1/admin/stats (Admin)"; Url = "$BaseUrl/api/v1/admin/stats"; Token = $adminToken }
)

function Get-Percentile($sorted, $p) {
    if ($sorted.Count -eq 0) { return 0 }
    $idx = [int][Math]::Ceiling(($p / 100.0) * $sorted.Count) - 1
    if ($idx -lt 0) { $idx = 0 }
    if ($idx -ge $sorted.Count) { $idx = $sorted.Count - 1 }
    return [math]::Round($sorted[$idx], 1)
}

$summary = @()
$allPassed = $true

foreach ($ep in $endpoints) {
    # Warm-up
    $headers = @{}
    if ($ep.Token) { $headers["Authorization"] = "Bearer $($ep.Token)" }
    Invoke-WebRequest -Uri $ep.Url -Headers $headers -UseBasicParsing | Out-Null

    $pool = [RunspaceFactory]::CreateRunspacePool(1, $Concurrency)
    $pool.Open()
    $jobs = @()
    $swTotal = [System.Diagnostics.Stopwatch]::StartNew()

    for ($i = 0; $i -lt $RequestsPerEndpoint; $i++) {
        $ps = [PowerShell]::Create()
        $ps.RunspacePool = $pool
        $null = $ps.AddScript({
            param($url, $token)
            $sw = [System.Diagnostics.Stopwatch]::StartNew()
            try {
                $req = [System.Net.HttpWebRequest]::Create($url)
                $req.Method = "GET"
                $req.Timeout = 10000
                if ($token) { $req.Headers.Add("Authorization", "Bearer $token") }
                $resp = $req.GetResponse()
                $code = [int]$resp.StatusCode
                $resp.Close()
                $sw.Stop()
                return @{ Ok = ($code -eq 200); Ms = $sw.Elapsed.TotalMilliseconds }
            } catch {
                $sw.Stop()
                return @{ Ok = $false; Ms = $sw.Elapsed.TotalMilliseconds }
            }
        }).AddArgument($ep.Url).AddArgument($ep.Token)
        $jobs += @{ Ps = $ps; Handle = $ps.BeginInvoke() }
    }

    $latencies = New-Object System.Collections.Generic.List[double]
    $errors = 0
    foreach ($j in $jobs) {
        $res = $j.Ps.EndInvoke($j.Handle)[0]
        $j.Ps.Dispose()
        if ($res.Ok) { $latencies.Add([double]$res.Ms) } else { $errors++ }
    }
    $swTotal.Stop()
    $pool.Close()
    $pool.Dispose()

    $sorted = @($latencies | Sort-Object)
    $avg = if ($sorted.Count -gt 0) { [math]::Round(($sorted | Measure-Object -Average).Average, 1) } else { 0 }
    $p50 = Get-Percentile $sorted 50
    $p95 = Get-Percentile $sorted 95
    $p99 = Get-Percentile $sorted 99
    $max = if ($sorted.Count -gt 0) { [math]::Round($sorted[$sorted.Count - 1], 1) } else { 0 }
    $rps = [math]::Round($RequestsPerEndpoint / [Math]::Max(0.001, $swTotal.Elapsed.TotalSeconds), 1)
    $pass = ($errors -eq 0) -and ($p95 -lt 500)
    if (-not $pass) { $allPassed = $false }

    $row = [PSCustomObject]@{
        Endpoint = $ep.Name
        Requests = $RequestsPerEndpoint
        Errors   = $errors
        AvgMs    = $avg
        P50Ms    = $p50
        P95Ms    = $p95
        P99Ms    = $p99
        MaxMs    = $max
        ReqPerSec = $rps
        Status   = if ($pass) { "PASS (<500ms)" } else { "FAIL" }
    }
    $summary += $row
}

$summary | Format-Table -AutoSize
if ($allPassed) {
    Write-Host "ALL PERFORMANCE NFR BENCHMARKS PASSED (0% errors, all p95 < 500 ms)!" -ForegroundColor Green
    exit 0
} else {
    Write-Host "SOME PERFORMANCE NFR BENCHMARKS FAILED!" -ForegroundColor Red
    exit 1
}
