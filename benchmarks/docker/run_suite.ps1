param(
    [Parameter(Mandatory=$true)][string]$PillowJar,
    [Parameter(Mandatory=$true)][string]$StockJar,
    [string]$PluginJar = "$PSScriptRoot\..\plugin\target\chunk-bench-plugin-1.0.0.jar",
    [int]$Passes = 3,
    [int]$AllThreads = 0,
    [switch]$SkipBuild,
    [ValidateRange(1, 2147483647)][int]$PinnedWindows = 1
)

$ErrorActionPreference = "Stop"
$assetsDir = "$PSScriptRoot\assets"
$resultsDir = "$PSScriptRoot\results"
New-Item -ItemType Directory -Force -Path $assetsDir, $resultsDir | Out-Null

if ($AllThreads -le 0) {
    $AllThreads = [int](& docker info --format '{{.NCPU}}')
}
$allCpuSet = "0-$($AllThreads - 1)"

if (-not $SkipBuild) {
    Copy-Item (Resolve-Path $PillowJar) "$assetsDir\spigot-pillow.jar" -Force
    Copy-Item (Resolve-Path $StockJar)  "$assetsDir\spigot-stock.jar"  -Force
    Copy-Item (Resolve-Path $PluginJar) "$assetsDir\chunk-bench-plugin.jar" -Force

    $calciteTar = "$assetsDir\calcite-linux-x64.tar.gz"
    if (-not (Test-Path $calciteTar)) {
        Write-Host "Downloading Calcite nightly-26.3 Linux x64..."
        gh release download nightly-26.3 --repo ellipog/calcite --pattern "calcite-linux-x64.tar.gz" --dir $assetsDir --clobber
    }

    $chunkyJar = "$assetsDir\Chunky-Bukkit-1.5.3.jar"
    if (-not (Test-Path $chunkyJar)) {
        Write-Host "Downloading Chunky-Bukkit 1.5.3..."
        Invoke-WebRequest -Uri "https://cdn.modrinth.com/data/fALzjamp/versions/MdY6JATr/Chunky-Bukkit-1.5.3.jar" -OutFile $chunkyJar
    }

    docker build -t pillowmc-bench:26.3 $PSScriptRoot
    if ($LASTEXITCODE -ne 0) { throw "docker build failed" }
}

$outFile = "$resultsDir\linux_tmpfs_suite.json"
$allResults = @()

function Invoke-Bench {
    param(
        [string]$Group,
        [int]$Pass,
        [string]$CpuSet,
        [string]$MemLimit,
        [string]$TmpfsSize,
        [string[]]$ArgsList
    )
    Write-Host "`n>>> [$Group] pass=$Pass cpuset=$CpuSet tmpfs=$TmpfsSize args=$($ArgsList -join ' ')"
    $dockerArgs = @(
        "run", "--rm",
        "--cpuset-cpus=$CpuSet",
        "--memory=$MemLimit",
        "--memory-swap=$MemLimit",
        "--tmpfs", "/work:rw,size=$TmpfsSize",
        "pillowmc-bench:26.3"
    ) + $ArgsList

    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    $output = & docker @dockerArgs 2>&1
    $dockerExit = $LASTEXITCODE
    $ErrorActionPreference = $prevEap
    if ($dockerExit -ne 0) {
        $output | ForEach-Object { Write-Host $_ }
        throw "Benchmark failed for $Group pass $Pass (exit $dockerExit)"
    }
    $jsonLine = ($output | ForEach-Object { $_.ToString() } | Where-Object { $_ -like "BENCH_JSON:*" } | Select-Object -Last 1)
    if (-not $jsonLine) {
        $output | ForEach-Object { Write-Host $_ }
        throw "No BENCH_JSON line found for $Group pass $Pass"
    }
    $obj = ($jsonLine.Substring(11)) | ConvertFrom-Json
    $obj | Add-Member -NotePropertyName "group" -NotePropertyValue $Group
    $obj | Add-Member -NotePropertyName "pass" -NotePropertyValue $Pass
    $obj | Add-Member -NotePropertyName "cpuset" -NotePropertyValue $CpuSet
    Write-Host ("    -> {0} c/s | wall={1}s | cpu={2}s ({3}x, {4} ms/ch) | rss={5} MB" -f $obj.cps, $obj.wall_s, $obj.bench_cpu_s, $obj.parallelism, $obj.cpu_ms_per_chunk, $obj.peak_rss_mb)
    if ($obj.sustained) {
        Write-Host ("    -> sustained {0} c/s | {1} ms/ch across {2} further areas" -f $obj.sustained.cps, $obj.sustained.cpu_ms_per_chunk, ($obj.windows.Count - 1))
    }
    $script:allResults += $obj
    $script:allResults | ConvertTo-Json -Depth 6 | Set-Content -Path $outFile -Encoding UTF8
    Start-Sleep -Seconds 5
}

# 1. All-Threads (r=64 chunks / 1024 blocks)
for ($p = 1; $p -le $Passes; $p++) {
    Invoke-Bench -Group "allT_calcite"       -Pass $p -CpuSet $allCpuSet -MemLimit "12g" -TmpfsSize "3g" -ArgsList @("--target", "calcite",       "--threads", "$AllThreads", "--radius-chunks", "64", "--warmup-chunks", "32")
    Invoke-Bench -Group "allT_pillow_pregen" -Pass $p -CpuSet $allCpuSet -MemLimit "12g" -TmpfsSize "3g" -ArgsList @("--target", "pillow-pregen", "--threads", "0",           "--radius-chunks", "64", "--warmup-chunks", "32", "--heap-gb", "6")
    Invoke-Bench -Group "allT_pillow_cb"     -Pass $p -CpuSet $allCpuSet -MemLimit "12g" -TmpfsSize "1g" -ArgsList @("--target", "pillow-cb",     "--threads", "0",           "--radius-chunks", "64", "--warmup-chunks", "32", "--heap-gb", "8")
}
Invoke-Bench -Group "allT_stock_cb" -Pass 1 -CpuSet $allCpuSet -MemLimit "12g" -TmpfsSize "1g" -ArgsList @("--target", "stock-cb", "--threads", "0", "--radius-chunks", "64", "--warmup-chunks", "32", "--heap-gb", "8")

# 2. Strict 1-Core Pinned (cpuset=0, r=32 chunks / 512 blocks)
for ($p = 1; $p -le $Passes; $p++) {
    $pregen = @("--threads", "1", "--radius-chunks", "32", "--warmup-chunks", "16")
    if ($PinnedWindows -gt 1) {
        $pregen += @("--windows", "$PinnedWindows")
        if ($p % 2 -eq 0) { $pregen += "--reverse-windows" }
    }
    Invoke-Bench -Group "1T_pin_calcite"       -Pass $p -CpuSet "0" -MemLimit "8g" -TmpfsSize "2g" -ArgsList ($pregen + @("--target", "calcite"))
    Invoke-Bench -Group "1T_pin_pillow_pregen" -Pass $p -CpuSet "0" -MemLimit "8g" -TmpfsSize "2g" -ArgsList ($pregen + @("--target", "pillow-pregen", "--heap-gb", "4"))
    Invoke-Bench -Group "1T_pin_pillow_cb"     -Pass $p -CpuSet "0" -MemLimit "8g" -TmpfsSize "1g" -ArgsList @("--target", "pillow-cb",     "--threads", "1", "--radius-chunks", "32", "--warmup-chunks", "16", "--heap-gb", "4")
}
Invoke-Bench -Group "1T_pin_stock_cb" -Pass 1 -CpuSet "0" -MemLimit "8g" -TmpfsSize "1g" -ArgsList @("--target", "stock-cb", "--threads", "1", "--radius-chunks", "32", "--warmup-chunks", "16", "--heap-gb", "4")

# 3. Unpinned 1-Worker (matches Calcite's official 1T setup)
for ($p = 1; $p -le $Passes; $p++) {
    Invoke-Bench -Group "1T_unpin_calcite"       -Pass $p -CpuSet $allCpuSet -MemLimit "8g" -TmpfsSize "2g" -ArgsList @("--target", "calcite",       "--threads", "1", "--radius-chunks", "32", "--warmup-chunks", "16")
    Invoke-Bench -Group "1T_unpin_pillow_pregen" -Pass $p -CpuSet $allCpuSet -MemLimit "8g" -TmpfsSize "2g" -ArgsList @("--target", "pillow-pregen", "--threads", "1", "--radius-chunks", "32", "--warmup-chunks", "16", "--heap-gb", "4")
    Invoke-Bench -Group "1T_unpin_pillow_cb"     -Pass $p -CpuSet $allCpuSet -MemLimit "8g" -TmpfsSize "1g" -ArgsList @("--target", "pillow-cb",     "--threads", "1", "--radius-chunks", "32", "--warmup-chunks", "16", "--heap-gb", "4")
}

Write-Host "`n=== SUITE COMPLETE: $outFile ==="
