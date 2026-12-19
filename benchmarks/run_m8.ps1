param(
    [Parameter(Mandatory)][ValidatePattern('^nexusdb-m8-[a-z0-9-]+$')][string]$Project,
    [Parameter(Mandatory)][string]$OutputDirectory,
    [ValidateSet('matrix', 'transfers', 'sustained', 'closure', 'closure-endurance')][string]$Suite = 'matrix',
    [ValidateRange(1, 9)][int]$Trials = 3,
    [ValidatePattern('^[1-9][0-9]*[sm]$')][string]$Duration = '8s',
    [string]$K6Image = 'grafana/k6:2.4.0'
)

$ErrorActionPreference = 'Stop'
$directory = New-Item -ItemType Directory -Force -Path $OutputDirectory
$coordinator = "$Project-nexusdb-1"
$benchmarks = $PSScriptRoot
$testCases = switch ($Suite) {
    'matrix' {
        'metadata:1', 'metadata:10', 'metadata:50', 'metadata:100',
        'fresh:50', 'cold:50', 'unique:10', 'duplicate:10', 'download:10',
        'conflict:50', 'mixed:100'
    }
    'transfers' { 'unique:10', 'duplicate:10', 'download:10' }
    'closure' { 'metadata:50:400', 'unique:10:20', 'duplicate:10:45', 'mixed:100:150', 'conflict:50:15' }
    'closure-endurance' {
        $Duration = '30m'
        $Trials = 1
        'mixed:100:150'
    }
    'sustained' {
        $Duration = '30m'
        $Trials = 1
        'mixed:100'
    }
}

$seed = 5000
foreach ($test in $testCases) {
    $case, $clients, $rate = $test.Split(':')
    $workload = if ($case -in @('cold', 'fresh')) { 'metadata' } else { $case }
    foreach ($trial in 1..$Trials) {
        $seed++
        $result = Join-Path $directory.FullName "$case-$clients-$trial.json"
        if (Test-Path -LiteralPath $result) {
            $prior = Get-Content -LiteralPath $result -Raw
            if ($prior) {
                $parsed = $prior | ConvertFrom-Json
                if ($parsed.test_run_duration_ms -gt 0) { continue }
            }
        }
        docker run --rm --network "container:$coordinator" `
            -e ORIGIN=http://127.0.0.1:8080 -e "DURATION=$Duration" -e "CLIENTS=$clients" `
            -e "WORKLOAD=$workload" -e "TRIAL_SEED=$seed" `
            -e "OFFERED_RATE=$rate" `
            -e "FRESH_CONNECTION=$([int]($case -eq 'fresh'))" -e "COLD_CACHE=$([int]($case -eq 'cold'))" `
            --mount "type=bind,source=$benchmarks,target=/bench,readonly" `
            $K6Image run --quiet --no-color /bench/m8_load.js > $result 2> "$result.stderr"
        $code = $LASTEXITCODE
        Write-Output "$case $clients clients trial $trial exit $code"
        if ($code -ne 0) { throw "k6 failed. See $result and $result.stderr." }
        $containers = docker ps --filter "label=com.docker.compose.project=$Project" --format '{{.Names}}'
        docker stats --no-stream --format '{{json .}}' $containers > "$result.stats"
    }
}
