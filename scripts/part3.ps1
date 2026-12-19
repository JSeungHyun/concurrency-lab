# 3편 측정: 쓰기를 비동기로 밀어냈을 때 재고 충분 조건의 처리량과 일관성 비용.
#   .\scripts\part3.ps1              # 재고충분 + 매진, 3회 반복
#   .\scripts\part3.ps1 -Repeat 1 -NoBuild
#
# 전략: redis-decr(동기 대조군), redis-stream, rabbitmq, 그리고 참조로 redis-lua, stock-shard.
# 비동기 전략은 부하가 끝난 뒤 DB 가 따라잡을 때까지 기다려(DRAIN=1) 드레인 시간을 재고,
# 그 다음에 정합성을 판정한다. 동기/참조 전략은 lag 0 이라 드레인이 즉시 끝난다.
param(
    [int]$Repeat = 3,
    [string[]]$Strategies = @('redis-decr', 'redis-stream', 'rabbitmq', 'redis-lua', 'stock-shard'),
    [switch]$NoBuild,
    # Not named -Conditions: PowerShell variables are case-insensitive and $conditions is used below.
    [string[]]$Labels = @('ample', 'soldout'),
    # after-write / on-receive. Empty = docker-compose default (after-write).
    [ValidateSet('', 'after-write', 'on-receive')][string]$Ack = ''
)

function Get-Median([double[]]$values) {
    $sorted = $values | Sort-Object
    $n = $sorted.Count
    if ($n -eq 0) { return 0 }
    if ($n % 2) { return $sorted[[int][math]::Floor($n / 2)] }
    return [math]::Round(($sorted[$n / 2 - 1] + $sorted[$n / 2]) / 2, 1)
}

# 조건: 재고 충분(ample)이 주측정, 매진(soldout)이 대조. 둘 다 burst(닫힌 모델).
# Outer @() keeps it an array: a single filtered hashtable would otherwise be enumerated entry by entry.
$conditions = @(@(
    @{ Label = 'ample';   Quantity = 3000; Requests = 3000; Vus = 200 },
    @{ Label = 'soldout'; Quantity = 100;  Requests = 3000; Vus = 200 }
) | Where-Object { $Labels -contains $_.Label })
if ($conditions.Count -eq 0) { throw "no matching condition: $Labels" }

$root = Split-Path -Parent $PSScriptRoot
Push-Location $root
try {
    if ($Ack) { $env:ASYNC_ACK = $Ack }
    if ($NoBuild) { docker compose up -d } else { docker compose up -d --build }
    if ($LASTEXITCODE -ne 0) { throw 'docker compose up failed' }

    Write-Host '== warmup (not recorded)'
    docker compose run --rm -e SCENARIO=burst -e STRATEGY=redis-decr -e QUANTITY=500 -e REQUESTS=1000 -e VUS=50 -e WARMUP=1 k6 run --quiet /scripts/issue.js
    # Warm up every strategy under test so the first recorded round is not a cold JVM path.
    foreach ($s in $Strategies) {
        docker compose run --rm -e SCENARIO=burst -e STRATEGY=$s -e QUANTITY=3000 -e REQUESTS=3000 -e VUS=200 -e WARMUP=1 k6 run --quiet /scripts/issue.js
    }

    $session = Get-Date -Format 'yyyyMMdd-HHmmss'
    if ($Ack) { $session = "$session-$Ack" }
    foreach ($cond in $conditions) {
        $label = $cond.Label
        for ($r = 1; $r -le $Repeat; $r++) {
            foreach ($s in $Strategies) {
                $runId = "$session-$label-r$r"
                Write-Host "== $label / $s (round $r/$Repeat)"
                docker compose run --rm `
                    -e SCENARIO=burst -e QUANTITY=$($cond.Quantity) -e REQUESTS=$($cond.Requests) -e VUS=$($cond.Vus) `
                    -e DRAIN=1 -e STRATEGY=$s -e RUN_ID=$runId k6 run --quiet /scripts/issue.js
                if ($LASTEXITCODE -ne 0) { Write-Warning "k6 exited with $LASTEXITCODE for $s" }
            }
        }
    }

    # 조건별 상세 비교표(기존 compare.ps1 재사용). runId 접두사가 세션을 가른다.
    foreach ($cond in $conditions) {
        & (Join-Path $PSScriptRoot 'compare.ps1') -Session "$session-$($cond.Label)"
    }

    # 3편 요약: 조건별 RPS 중앙값 + 비동기 일관성 비용(드레인).
    $resultsDir = Join-Path $root 'results'
    $order = @('redis-lua', 'stock-shard', 'redis-decr', 'redis-stream', 'rabbitmq')
    $summary = @("# Part 3 요약 $session", '')
    foreach ($cond in $conditions) {
        $label = $cond.Label
        $reports = Get-ChildItem -Path $resultsDir -Filter "$session-$label-*.json" -File |
            Where-Object { $_.Name -notlike 'comparison*' } |
            ForEach-Object { Get-Content $_.FullName -Raw -Encoding UTF8 | ConvertFrom-Json }
        if (-not $reports) { continue }
        $summary += @(
            "## $label (수량 $($cond.Quantity) / 요청 $($cond.Requests))",
            '',
            '| 전략 | RPS (중앙값) | p50 ms | p99 ms | 정합성 | peak lag | 드레인(ms, 중앙값) |',
            '|---|---|---|---|---|---|---|'
        )
        foreach ($s in ($reports | Group-Object strategy | Sort-Object { [array]::IndexOf($order, $_.Name) })) {
            $rps = Get-Median @($s.Group | ForEach-Object { [double]$_.performance.rps })
            $p50 = Get-Median @($s.Group | ForEach-Object { [double]$_.performance.latencyMs.p50 })
            $p99 = Get-Median @($s.Group | ForEach-Object { [double]$_.performance.latencyMs.p99 })
            $passed = @($s.Group | Where-Object { $_.integrity.passed }).Count
            $peak = Get-Median @($s.Group | ForEach-Object { if ($_.consistency) { [double]$_.consistency.peakLag } else { 0 } })
            $drainValues = @($s.Group | ForEach-Object { if ($_.consistency) { [double]$_.consistency.drainMs } else { 0 } })
            $drain = Get-Median $drainValues
            $drainText = if ($drainValues -contains -1) { '초과' } else { $drain }
            $summary += "| $($s.Name) | $rps | $p50 | $p99 | $passed/$($s.Count) | $peak | $drainText |"
        }
        $summary += ''
    }
    $summaryPath = Join-Path $resultsDir "part3-$session.md"
    $summary | Out-File -FilePath $summaryPath -Encoding utf8
    $summary | ForEach-Object { Write-Host $_ }

    $manifest = [ordered]@{
        session = $session
        ample   = "$session-ample"
        soldout = "$session-soldout"
        summary = "part3-$session.md"
    }
    if (-not $Ack) {
        $manifest | ConvertTo-Json | Out-File -FilePath (Join-Path $resultsDir 'part3-manifest.json') -Encoding utf8
    }
    Write-Host "saved: $summaryPath"
}
finally {
    Pop-Location
}
