param(
    [string]$StockJar = ".\buildtools\spigot-26.3.jar",
    [string]$PillowJar = ".\buildtools\Spigot\Spigot-Server\target\spigot-26.3-R0.1-SNAPSHOT-bootstrap.jar",
    [string]$TestSelector = "lithium-gametest:*",
    [ValidateRange(1, 100)][int]$RepeatCount = 1,
    [string]$PluginJar,
    [string]$Workspace = (Join-Path $PSScriptRoot '..\benchmarks'),
    [int]$HeapGB = 4
)

$ErrorActionPreference = "Stop"
$root = (Resolve-Path "$PSScriptRoot\..").Path
$jdkHome = (Get-ChildItem "$root\.tools\jdk25" -Directory | Select-Object -First 1).FullName
if (-not $jdkHome) { throw "JDK 25 not found in $root\.tools\jdk25" }
$javaExe = "$jdkHome\bin\java.exe"
$benchPluginJar = if ($PluginJar) { (Resolve-Path -LiteralPath $PluginJar).Path } else { "$root\benchmarks\plugin\target\chunk-bench-plugin-1.0.0.jar" }
if (-not (Test-Path $benchPluginJar)) { throw "ChunkBench plugin not built: $benchPluginJar" }

$stockPath = (Resolve-Path $StockJar).Path
$pillowPath = (Resolve-Path $PillowJar).Path
$Workspace = (Resolve-Path -LiteralPath $Workspace).Path
$resultsDir = "$Workspace\results"
$packCacheDir = "$Workspace\run_lithium_gametest_packs"
$packRoot = "$packCacheDir\lithium-gametest"
New-Item -ItemType Directory -Force -Path $resultsDir | Out-Null

# 1. Fetch official CaffeineMC/lithium gametest datapack (structures + test_instance + test_environment)
if (-not (Test-Path "$packRoot\pack.mcmeta")) {
    $revision = 'f39020c03c35f919b0b35b142538466c02619a49'
    Write-Host "=== Fetching CaffeineMC/lithium gametest datapack ($revision) ==="
    if (Test-Path $packCacheDir) { throw 'Incomplete Lithium cache. Use a fresh -Workspace.' }
    New-Item -ItemType Directory -Path $packCacheDir | Out-Null
    $checkout = "$packCacheDir\upstream"
    git init -q $checkout
    if ($LASTEXITCODE) { throw 'Could not initialize Lithium checkout' }
    git -C $checkout fetch -q --depth=1 https://github.com/CaffeineMC/lithium.git $revision
    if ($LASTEXITCODE) { throw 'Lithium download failed' }
    $source = 'common/src/gametest/resources/data/lithium-gametest'
    git -C $checkout checkout -q $revision -- "$source/gametest" "$source/test_instance" "$source/test_environment"
    if ($LASTEXITCODE) { throw 'Lithium checkout failed' }
    New-Item -ItemType Directory -Path "$packRoot\data" -Force | Out-Null
    Copy-Item "$checkout/$source" "$packRoot\data" -Recurse
    # Mirror the upstream structure symlink on Windows.
    Copy-Item "$packRoot\data\lithium-gametest\gametest\structure" "$packRoot\data\lithium-gametest\structure" -Recurse
    $packMeta = @'
{
  "pack": {
    "description": "CaffeineMC Lithium GameTest parity suite",
    "pack_format": 121,
    "min_format": [121, 0],
    "max_format": [121, 0]
  }
}
'@
    Set-Content -Path "$packRoot\pack.mcmeta" -Value $packMeta -Encoding UTF8
}
$instances = @(Get-ChildItem "$packRoot\data\lithium-gametest\test_instance" -Filter '*.json')
if ($instances.Count -ne 41) { throw "Expected all 41 Lithium tests in $packRoot" }

function Invoke-GameTest {
    param([string]$Label, [string]$ServerJar, [string]$ReportXml)
    $workDir = "$Workspace\run_gametest_$Label"
    if (Test-Path $workDir) { throw "Use a fresh -Workspace. Existing test directory $workDir" }
    New-Item -ItemType Directory -Force -Path "$workDir\plugins", "$workDir\world\datapacks" | Out-Null
    if (Test-Path $ReportXml) { throw "Existing report $ReportXml" }

    Copy-Item $benchPluginJar "$workDir\plugins\ChunkBench.jar" -Force
    Copy-Item $packRoot "$workDir\world\datapacks\lithium-gametest" -Recurse -Force
    # Work around upstream Spigot GameRules.setAll(GameRuleMap, ServerLevel) signature mismatch in TestEnvironmentDefinition$SetGameRules;
    # ChunkBenchPlugin applies spawn_mobs=false and random_tick_speed=3 directly via Bukkit GameRule API before starting tests.
    $envJson = @'
{
  "type": "minecraft:all_of",
  "definitions": [
    {
      "type": "minecraft:clock_time",
      "clock": "minecraft:overworld",
      "time": 12000
    },
    {
      "type": "minecraft:weather",
      "weather": "clear"
    }
  ]
}
'@
    Set-Content -Path "$workDir\world\datapacks\lithium-gametest\data\lithium-gametest\test_environment\lithium_default_environment.json" -Value $envJson -Encoding UTF8

    Set-Content -Path "$workDir\eula.txt" -Value "eula=true" -Encoding ASCII
    $serverProps = @"
level-seed=0
gamemode=survival
level-name=world
level-type=minecraft\:flat
generator-settings={"layers":[{"block":"minecraft:air","height":1}],"biome":"minecraft:plains"}
generate-structures=false
difficulty=normal
max-tick-time=-1
online-mode=false
view-distance=32
simulation-distance=32
server-ip=127.0.0.1
allow-nether=false
server-port=0
enable-rcon=false
sync-chunk-writes=false
spawn-protection=0
initial-enabled-packs=vanilla,file/lithium-gametest
"@
    Set-Content -Path "$workDir\server.properties" -Value $serverProps -Encoding ASCII
    Set-Content -Path "$workDir\bukkit.yml" -Value "settings:`n  allow-end: false`n  warn-on-overload: false`n  connection-throttle: -1" -Encoding ASCII
    $spigotYml = @"
settings:
  timeout-time: 300
  restart-on-crash: false
world-settings:
  default:
    entity-activation-range:
      animals: 0
      monsters: 0
      raiders: 0
      misc: 0
      water: 0
      villagers: 0
      flying-monsters: 0
      tick-inactive-villagers: true
      ignore-spectators: false
    entity-tracking-range:
      players: 512
      animals: 512
      monsters: 512
      misc: 512
      display: 512
      other: 512
"@
    Set-Content -Path "$workDir\spigot.yml" -Value $spigotYml -Encoding ASCII

    $argsList = @(
        "-Xms${HeapGB}G", "-Xmx${HeapGB}G",
        "-Dbench.mode=gametest",
        "-Dbench.testSelection=$TestSelector",
        "-Dbench.repeatCount=$RepeatCount",
        "-Dbench.reportOut=$ReportXml",
        "-Dbench.sprint=true",
        "-jar", $ServerJar, "--nogui"
    )

    Write-Host "=== [$Label] Running Lithium GameTest Suite (repeatCount=$RepeatCount) ==="
    Push-Location $workDir
    try {
        $prevErr = $ErrorActionPreference
        $ErrorActionPreference = "Continue"
        $out = & $javaExe @argsList 2>&1 | ForEach-Object { $_.ToString() }
        $exitCode = $LASTEXITCODE
        $ErrorActionPreference = $prevErr
        $out | Select-String -Pattern "\[ChunkBench\]|Done \(|ERROR|Exception|Caused by|lithium-gametest" | ForEach-Object { Write-Host $_ }
        if ($exitCode -ne 0) { throw "[$Label] Java exited with code $exitCode" }
        # Preserve diagnostics on both sides. The upstream llama fixture summons
        # a leash knot without block_pos, which also logs errors on stock 26.3.
        $errors = @($out -match '/(ERROR|SEVERE|FATAL)\]|Exception in thread')
        $known = @($errors -match '/ERROR\]: Block-attached entity at invalid position: null$')
        if ($errors.Count -ne $known.Count) { throw "[$Label] Unexpected server error during GameTest" }
        $doneLine = ($out | Select-String -Pattern "\[GameTest\] DONE: .* in ([0-9.]+)s \(CPU ([0-9.]+)s\)").Matches | Select-Object -Last 1
        if (!$doneLine) { throw "[$Label] GameTest did not finish" }
        $wallSec = if ($doneLine) { [double]$doneLine.Groups[1].Value } else { 0.0 }
        $cpuSec = if ($doneLine) { [double]$doneLine.Groups[2].Value } else { 0.0 }
    } finally {
        Pop-Location
    }
    if (-not (Test-Path $ReportXml)) {
        throw "[$Label] JUnit XML report not generated: $ReportXml"
    }
    return [PSCustomObject]@{ WallSec = $wallSec; CpuSec = $cpuSec; InvalidAttachments = $known.Count }
}

$stockXml = "$resultsDir\lithium_gametest_stock.xml"
$pillowXml = "$resultsDir\lithium_gametest_pillow.xml"

$stockTiming = Invoke-GameTest -Label "stock" -ServerJar $stockPath -ReportXml $stockXml
$pillowTiming = Invoke-GameTest -Label "pillow" -ServerJar $pillowPath -ReportXml $pillowXml
if ($stockTiming.InvalidAttachments -ne $pillowTiming.InvalidAttachments) {
    throw "Invalid attachment count differs from stock"
}
if ($stockTiming.InvalidAttachments) {
    Write-Warning "Both servers logged $($stockTiming.InvalidAttachments) invalid block-attached entity positions. Check the Lithium fixtures."
}

function Parse-JUnit([string]$xmlPath) {
    [xml]$doc = Get-Content $xmlPath
    $list = @()
    $idx = 0
    foreach ($tc in $doc.SelectNodes("//testcase")) {
        $idx++
        $name = "$($tc.name)#$idx"
        $failed = ($null -ne $tc.failure) -or ($null -ne $tc.error) -or ($null -ne $tc.skipped)
        $msg = if ($tc.failure) { $tc.failure.message } elseif ($tc.error) { $tc.error.message } elseif ($tc.skipped) { $tc.skipped.message } else { "" }
        $list += [PSCustomObject]@{
            Key = $name
            Name = $tc.name
            Passed = (-not $failed)
            Time = [double]$tc.time
            Message = $msg
        }
    }
    return $list
}

$sList = @(Parse-JUnit $stockXml)
$pList = @(Parse-JUnit $pillowXml)

$sPass = @($sList | Where-Object { $_.Passed }).Count
$pPass = @($pList | Where-Object { $_.Passed }).Count
$total = $sList.Count

# Group by test name
$sByName = $sList | Group-Object Name -AsHashTable
$pByName = $pList | Group-Object Name -AsHashTable
if (!$total -or $pList.Count -ne $total -or $sByName.Count -ne $pByName.Count) {
    throw "Empty or incomplete GameTest reports"
}
if ($TestSelector -eq 'lithium-gametest:*') {
    foreach ($instance in $instances) {
        if (!$sByName.ContainsKey("lithium-gametest:$($instance.BaseName)")) {
            throw "Missing test $($instance.BaseName)"
        }
    }
}
foreach ($name in $sByName.Keys) {
    if (!$name -or @($sByName[$name]).Count -ne $RepeatCount -or !$pByName.ContainsKey($name) -or @($pByName[$name]).Count -ne $RepeatCount) {
        throw "Missing, duplicated or incomplete GameTest case $name"
    }
}

Write-Host ""
Write-Host "=== LITHIUM GAMETEST HEAD-TO-HEAD SUMMARY ==="
Write-Host ("  Stock  Spigot 26.3: {0}/{1} passed | wall={2:F2}s | CPU={3:F2}s" -f $sPass, $total, $stockTiming.WallSec, $stockTiming.CpuSec)
Write-Host ("  PillowMC          : {0}/{1} passed | wall={2:F2}s | CPU={3:F2}s" -f $pPass, $total, $pillowTiming.WallSec, $pillowTiming.CpuSec)

$detTotal = 0
$detPillowPass = 0
$regressions = 0
foreach ($name in ($sByName.Keys | Sort-Object)) {
    $sp = @($sByName[$name] | Where-Object { $_.Passed }).Count
    $pp = @($pByName[$name] | Where-Object { $_.Passed }).Count
    $cnt = @($sByName[$name]).Count
    if ($sp -eq $cnt) {
        $detTotal++
        if ($pp -eq $cnt) {
            $detPillowPass++
        } else {
            $regressions++
            $pMsg = ($pByName[$name] | Where-Object { -not $_.Passed } | Select-Object -First 1).Message
            Write-Host ("  [REGRESSION ] {0} | stock={1}/{2} | pillow={3}/{2} ({4})" -f $name, $sp, $cnt, $pp, $pMsg)
        }
    } else {
        $tag = if ($pp -eq 0 -and $sp -gt 0 -and $cnt -ge 3) { $regressions++; "REGRESSION " }
               elseif ($pp -gt $sp) { "IMPROVED   " }
               elseif ($pp -eq $sp) { "BOTH_MATCH " }
               else { "STOCK_FLAKY" }
        $sMsg = ($sByName[$name] | Where-Object { -not $_.Passed } | Select-Object -First 1).Message
        $pMsg = ($pByName[$name] | Where-Object { -not $_.Passed } | Select-Object -First 1).Message
        Write-Host ("  [{0}] {1} | stock={2}/{3} ({4}) | pillow={5}/{3} ({6})" -f $tag, $name, $sp, $cnt, $sMsg, $pp, $pMsg)
    }
}
Write-Host ("  Deterministic Stock-passing tests: PillowMC {0}/{1} passed (100% parity required)" -f $detPillowPass, $detTotal)
if (!$detTotal) { throw "No test passed consistently on stock. Comparison inconclusive." }
if ($regressions -eq 0) {
    Write-Host "LITHIUM_GAMETEST_STOCK_STABLE (Passed: $detPillowPass/$detTotal | Total: PillowMC $pPass/$total vs Stock $sPass/$total)"
} else {
    Write-Host "LITHIUM_GAMETEST_REGRESSIONS=$regressions"
    exit 4
}
