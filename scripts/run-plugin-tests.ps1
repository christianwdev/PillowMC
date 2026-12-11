param(
    [string]$StockJar = ".\benchmarks\spigot-stock-26.3.jar",
    [string]$PillowJar = ".\benchmarks\spigot-pillow-26.3.jar",
    [string]$PluginDir = ".\benchmarks\third_party_plugins",
    [int]$GenRadius = 4,
    [int]$ChunkyRadius = 256,
    [string]$Seed = "114862964781274189",
    [int]$HeapGB = 4
)

$ErrorActionPreference = "Stop"
$root = (Resolve-Path "$PSScriptRoot\..").Path
$jdkHome = (Get-ChildItem "$root\.tools\jdk25" -Directory | Select-Object -First 1).FullName
if (-not $jdkHome) { throw "JDK 25 not found in $root\.tools\jdk25" }
$javaExe = "$jdkHome\bin\java.exe"
$benchPluginJar = "$root\benchmarks\plugin\target\chunk-bench-plugin-1.0.0.jar"
if (-not (Test-Path $benchPluginJar)) { throw "ChunkBench plugin not built: $benchPluginJar" }

$stockPath = (Resolve-Path $StockJar).Path
$pillowPath = (Resolve-Path $PillowJar).Path
$thirdPartyDir = (Resolve-Path $PluginDir).Path
$resultsDir = "$root\benchmarks\results"
New-Item -ItemType Directory -Force -Path $resultsDir | Out-Null

function Invoke-PluginRun {
    param(
        [string]$RunLabel,
        [string]$ServerJar,
        [string]$ExtraPluginJar,
        [string]$Mode,
        [string[]]$ExtraProps,
        [string]$OutFile
    )
    $runDir = "$root\benchmarks\run_tp_$RunLabel"
    if (Test-Path $runDir) { Remove-Item -Recurse -Force $runDir }
    New-Item -ItemType Directory -Force -Path "$runDir\plugins" | Out-Null

    Set-Content -Path "$runDir\eula.txt" -Value "eula=true" -Encoding ASCII
    $serverProps = @"
level-seed=$Seed
gamemode=survival
level-name=world
generate-structures=true
difficulty=easy
max-tick-time=-1
online-mode=false
view-distance=6
simulation-distance=6
server-ip=127.0.0.1
allow-nether=false
server-port=0
enable-rcon=false
sync-chunk-writes=false
spawn-protection=0
"@
    Set-Content -Path "$runDir\server.properties" -Value $serverProps -Encoding ASCII
    Set-Content -Path "$runDir\bukkit.yml" -Value "settings:`n  allow-end: false`n  warn-on-overload: false`n  connection-throttle: -1" -Encoding ASCII
    Set-Content -Path "$runDir\spigot.yml" -Value "settings:`n  timeout-time: 300`n  restart-on-crash: false" -Encoding ASCII

    Copy-Item $benchPluginJar "$runDir\plugins\ChunkBench.jar" -Force
    Copy-Item $ExtraPluginJar "$runDir\plugins\" -Force

    $argsList = @(
        "-Xms${HeapGB}G", "-Xmx${HeapGB}G",
        "-Dbench.mode=$Mode",
        "-Dbench.seed=$Seed",
        "-Dbench.parityOut=$OutFile"
    ) + $ExtraProps + @("-jar", $ServerJar, "--nogui")

    Write-Host "=== [$RunLabel] Running $Mode with $(Split-Path $ExtraPluginJar -Leaf) ==="
    Push-Location $runDir
    try {
        $prevErr = $ErrorActionPreference
        $ErrorActionPreference = "Continue"
        $logOut = & $javaExe @argsList 2>&1 | ForEach-Object { $_.ToString() }
        $exitCode = $LASTEXITCODE
        $ErrorActionPreference = $prevErr
        $logOut | Select-String -Pattern "\[ChunkBench\]|\[VoidGen\]|\[TerraformGenerator\]|\[Chunky\]|Done \(|ERROR|SEVERE|Exception|Caused by" | ForEach-Object { Write-Host $_ }
        if ($exitCode -ne 0) { throw "[$RunLabel] Java exited with code $exitCode" }
        $errors = $logOut | Select-String -Pattern "Exception|Caused by|SEVERE|\[ERROR\]" | Where-Object { $_ -notmatch "System\.Management\.Automation|error_prone|WARN|slf4j" }
        if ($errors) {
            Write-Warning "[$RunLabel] Detected error lines in log:"
            $errors | Select-Object -First 10 | ForEach-Object { Write-Warning $_ }
        }
    } finally {
        Pop-Location
    }
    if (-not (Test-Path $OutFile)) {
        throw "[$RunLabel] Missing expected output file: $OutFile"
    }
}

function Compare-HashKeys {
    param([string]$Name, [string]$StockFile, [string]$PillowFile, [string[]]$Keys)
    $sMap = @{}
    foreach ($line in Get-Content $StockFile) {
        if ($line -match '^([^=]+)=(.*)$') { $sMap[$matches[1]] = $matches[2] }
    }
    $pMap = @{}
    foreach ($line in Get-Content $PillowFile) {
        if ($line -match '^([^=]+)=(.*)$') { $pMap[$matches[1]] = $matches[2] }
    }
    Write-Host "=== [$Name] Head-to-Head Comparison (Stock vs PillowMC) ==="
    Write-Host ("  Stock  GEN_CPS={0} (GEN_MS={1}, CPU={2}s)" -f $sMap["GEN_CPS"], $sMap["GEN_MS"], $sMap["CPU_SEC"])
    Write-Host ("  Pillow GEN_CPS={0} (GEN_MS={1}, CPU={2}s)" -f $pMap["GEN_CPS"], $pMap["GEN_MS"], $pMap["CPU_SEC"])
    $mismatches = 0
    foreach ($k in $Keys) {
        $sv = $sMap[$k]
        $pv = $pMap[$k]
        if ($sv -eq $pv) {
            Write-Host ("  [MATCH] {0} = {1}" -f $k, $sv)
        } else {
            Write-Host ("  [DIFF ] {0}: stock={1} vs pillow={2}" -f $k, $sv, $pv)
            $mismatches++
        }
    }
    return $mismatches
}

# 1. VoidGen 2.4.0
$voidGenJar = (Get-ChildItem $thirdPartyDir -Filter "VoidGen*.jar" | Select-Object -First 1).FullName
$vgStock = "$resultsDir\tp_voidgen_stock.txt"
$vgPillow = "$resultsDir\tp_voidgen_pillow.txt"
Invoke-PluginRun -RunLabel "voidgen_stock" -ServerJar $stockPath -ExtraPluginJar $voidGenJar -Mode "third-party-gen" -ExtraProps @("-Dbench.genPlugin=VoidGen", "-Dbench.genRadius=$GenRadius") -OutFile $vgStock
Invoke-PluginRun -RunLabel "voidgen_pillow" -ServerJar $pillowPath -ExtraPluginJar $voidGenJar -Mode "third-party-gen" -ExtraProps @("-Dbench.genPlugin=VoidGen", "-Dbench.genRadius=$GenRadius") -OutFile $vgPillow
$vgDiffs = Compare-HashKeys -Name "VoidGen 2.4.0" -StockFile $vgStock -PillowFile $vgPillow -Keys @("GENERATOR", "CHUNKS", "BLOCKS_COUNT", "BLOCKS", "BIOMES", "HEIGHTMAPS", "LIGHT", "BLOCK_ENTITIES", "STRUCTURES")

# 2. TerraformGenerator 28.1.2
$tfJar = (Get-ChildItem $thirdPartyDir -Filter "TerraformGenerator*.jar" | Select-Object -First 1).FullName
$tfStock = "$resultsDir\tp_terraform_stock.txt"
$tfPillow = "$resultsDir\tp_terraform_pillow.txt"
Invoke-PluginRun -RunLabel "terraform_stock" -ServerJar $stockPath -ExtraPluginJar $tfJar -Mode "third-party-gen" -ExtraProps @("-Dbench.genPlugin=TerraformGenerator", "-Dbench.genRadius=$GenRadius") -OutFile $tfStock
Invoke-PluginRun -RunLabel "terraform_pillow" -ServerJar $pillowPath -ExtraPluginJar $tfJar -Mode "third-party-gen" -ExtraProps @("-Dbench.genPlugin=TerraformGenerator", "-Dbench.genRadius=$GenRadius") -OutFile $tfPillow
$tfDiffs = Compare-HashKeys -Name "TerraformGenerator 28.1.2" -StockFile $tfStock -PillowFile $tfPillow -Keys @("GENERATOR", "CHUNKS", "BLOCKS_COUNT", "BLOCKS", "BIOMES", "HEIGHTMAPS", "LIGHT", "BLOCK_ENTITIES", "STRUCTURES")

# 3. Chunky 1.5.66 (real Chunky pregen on vanilla Overworld)
$chunkyJar = (Get-ChildItem $thirdPartyDir -Filter "Chunky*.jar" | Select-Object -First 1).FullName
$ckStock = "$resultsDir\tp_chunky_stock.txt"
$ckPillow = "$resultsDir\tp_chunky_pillow.txt"
Invoke-PluginRun -RunLabel "chunky_stock" -ServerJar $stockPath -ExtraPluginJar $chunkyJar -Mode "chunky-bench" -ExtraProps @("-Dbench.chunkyRadius=$ChunkyRadius") -OutFile $ckStock
Invoke-PluginRun -RunLabel "chunky_pillow" -ServerJar $pillowPath -ExtraPluginJar $chunkyJar -Mode "chunky-bench" -ExtraProps @("-Dbench.chunkyRadius=$ChunkyRadius") -OutFile $ckPillow
$ckDiffs = Compare-HashKeys -Name "Chunky 1.5.66" -StockFile $ckStock -PillowFile $ckPillow -Keys @("CHUNKY_CHUNKS", "BLOCKS", "BIOMES", "HEIGHTMAPS", "LIGHT")

Write-Host "=== THIRD-PARTY PLUGIN SUMMARY: VoidGen diffs=$vgDiffs, TerraformGenerator diffs=$tfDiffs, Chunky diffs=$ckDiffs ==="
