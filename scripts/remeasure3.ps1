# 리뷰 피드백 반영 재측정: 매진 플래그(db-fastreject) 포함 매진 3k/30k + 커넥션 풀 스윕.
# ASCII 주석, docker stderr 는 무해하므로 Continue 로 둔다(각 스크립트가 LASTEXITCODE 를 직접 본다).
param(
    [int]$Repeat = 3
)
$ErrorActionPreference = 'Continue'
$root = Split-Path -Parent $PSScriptRoot
$compose = Join-Path $root 'docker-compose.yml'
$runAll = Join-Path $PSScriptRoot 'run-all.ps1'
$capture = Join-Path $PSScriptRoot 'capture.ps1'
$resultsDir = Join-Path $root 'results'

function Wait-App {
    for ($i = 0; $i -lt 60; $i++) {
        try { Invoke-RestMethod http://localhost:8080/api/strategies -TimeoutSec 2 | Out-Null; return } catch { Start-Sleep 2 }
    }
    throw 'app did not come up'
}
function Latest-Session {
    (Get-ChildItem (Join-Path $resultsDir 'comparison-*.md') |
        Sort-Object LastWriteTime | Select-Object -Last 1).BaseName -replace '^comparison-', ''
}
function Get-Median([double[]]$values) {
    $s = $values | Sort-Object; $n = $s.Count
    if ($n % 2) { return $s[[int][math]::Floor($n / 2)] }
    return [math]::Round(($s[$n / 2 - 1] + $s[$n / 2]) / 2, 1)
}

# 깨끗한 기본값(풀 20)에서 빌드 후 기동
$env:DB_POOL_SIZE = '20'
docker compose -f $compose up -d --build 2>&1 | Select-Object -Last 2
Wait-App

Write-Host '### 1/3  burst 3k (9개 전략, naive 포함)'
& $runAll -Scenario burst -Repeat $Repeat -NoBuild -NoCapture
$burst = Latest-Session
Write-Host "burst session = $burst"

Write-Host '### 2/3  burst 30k (naive 제외)'
& $runAll -Scenario burst -Requests 30000 -Vus 1000 -Repeat $Repeat -NoBuild -NoCapture `
    -Strategies @('synchronized', 'pessimistic', 'optimistic', 'atomic-update', 'db-fastreject', 'redisson-lock', 'redis-lua', 'stock-shard')
$big = Latest-Session
Write-Host "big session = $big"

Write-Host '### 3/3  pool sweep (DB_POOL_SIZE 20/50/100, burst 30k)'
$pools = @(20, 50, 100)
$poolStrats = @('pessimistic', 'atomic-update', 'redis-lua')
$psession = Get-Date -Format 'yyyyMMdd-HHmmss'
foreach ($pool in $pools) {
    $env:DB_POOL_SIZE = "$pool"
    docker compose -f $compose up -d --force-recreate app 2>$null | Out-Null
    Wait-App
    docker compose -f $compose run --rm -e SCENARIO=burst -e STRATEGY=atomic-update -e QUANTITY=100 -e REQUESTS=5000 -e VUS=200 -e WARMUP=1 k6 run --quiet /scripts/issue.js 2>$null | Out-Null
    foreach ($s in $poolStrats) {
        for ($r = 1; $r -le $Repeat; $r++) {
            $runId = "$psession-p$pool-r$r"
            Write-Host "== pool $pool / $s / round $r"
            docker compose -f $compose run --rm -e SCENARIO=burst -e STRATEGY=$s -e QUANTITY=100 -e REQUESTS=30000 -e VUS=1000 -e RUN_ID=$runId k6 run --quiet /scripts/issue.js 2>$null | Out-Null
        }
    }
}
Remove-Item Env:DB_POOL_SIZE
docker compose -f $compose up -d --force-recreate app 2>$null | Out-Null
Wait-App

# 풀 스윕 집계표
$labels = @{ 'pessimistic' = '비관적 락'; 'atomic-update' = '조건부 UPDATE'; 'redis-lua' = 'Redis Lua' }
$lines = @("# Pool sweep $psession", '', 'burst 30k (쿠폰 100 / 요청 30,000 / 동시 1,000) · 3회 중앙값 RPS', '',
    '| 방법 | 풀 20 | 풀 50 | 풀 100 |', '|---|---|---|---|')
foreach ($s in $poolStrats) {
    $cells = foreach ($pool in $pools) {
        $runs = Get-ChildItem (Join-Path $resultsDir "$psession-p$pool-r*_burst_$s.json") -ErrorAction SilentlyContinue |
            ForEach-Object { Get-Content $_.FullName -Raw -Encoding UTF8 | ConvertFrom-Json }
        if ($runs) { Get-Median @($runs | ForEach-Object { [double]$_.performance.rps }) } else { '-' }
    }
    $lines += "| $($labels[$s]) | $($cells[0]) | $($cells[1]) | $($cells[2]) |"
}
$poolOut = Join-Path $resultsDir "pool-sweep-$psession.md"
$lines | Out-File $poolOut -Encoding utf8
$lines | ForEach-Object { Write-Host $_ }

# 비교 차트(chart-soldout) 재생성. 방법별 Grafana 캡처는 노션에 둔 기존 것을 그대로 쓴다.
python (Join-Path $PSScriptRoot 'charts.py') --small $burst --big $big

$manifest = [ordered]@{ burst = $burst; big = $big; poolSweep = $psession }
$manifest | ConvertTo-Json | Out-File (Join-Path $resultsDir 'remeasure3-manifest.json') -Encoding utf8
Write-Host '### DONE'; $manifest | ConvertTo-Json
