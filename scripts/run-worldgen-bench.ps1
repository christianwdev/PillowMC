param(
    [Parameter(Mandatory=$true)][ValidatePattern('^[A-Za-z0-9_.-]+$')][string]$Label,
    [Parameter(Mandatory=$true)][string]$ServerJar,
    [ValidateSet("worldgen", "wg-parity", "wg-parity-exact", "terrain-parity", "plugin-compat", "light-parity")][string]$Mode = "worldgen",
    [ValidateRange(1, 2147483647)][int]$Runs = 3,
    [ValidateRange(0, 23169)][int]$Radius = 16,
    [ValidateRange(0, 23169)][int]$WarmupRadius = 0,
    [int]$Threads = 0,
    [string]$Seed = "114862964781274189",
    [switch]$Jfr,
    [int]$HeapGB = 4,
    [switch]$CompactHeaders,
    [string[]]$ExtraJvmArgs = @(),
    [string]$Workspace,
    [string]$PluginJar
)

$ErrorActionPreference = "Stop"
$root = (Resolve-Path "$PSScriptRoot\..").Path
$jdkHome = if ($env:PILLOW_TEST_JDK) { $env:PILLOW_TEST_JDK } else { (Get-ChildItem "$root\.tools\jdk25" -Directory | Select-Object -First 1).FullName }
if (-not $jdkHome) { throw "JDK 25 not found in $root\.tools\jdk25" }
$javaExe = Join-Path $jdkHome 'bin/java'
if ($env:OS -eq 'Windows_NT') { $javaExe += '.exe' }
$jarPath = (Resolve-Path $ServerJar).Path
if (!$PluginJar) { $PluginJar = "$root\benchmarks\plugin\target\chunk-bench-plugin-1.0.0.jar" }
if (-not (Test-Path $pluginJar)) { throw "ChunkBench plugin not built: $pluginJar" }

if (!$Workspace) { $Workspace = Join-Path $root 'benchmarks' }
$Workspace = (Resolve-Path -LiteralPath $Workspace).Path
$runDir = Join-Path $Workspace "run_wg_$Label"
$resultsDir = Join-Path $Workspace 'results'
New-Item -ItemType Directory -Force -Path $runDir, "$runDir\plugins", $resultsDir | Out-Null

# Write deterministic minimal server config
Set-Content -Path "$runDir\eula.txt" -Value "eula=true" -Encoding ASCII
$serverProps = @"
enable-jmx-monitoring=false
rcon.port=25575
level-seed=$Seed
gamemode=survival
enable-command-block=false
enable-query=false
generator-settings={}
enforce-secure-profile=false
level-name=world
motd=PillowMC Worldgen Benchmark
query.port=25565
pvp=true
generate-structures=true
max-chained-neighbor-updates=1000000
difficulty=easy
network-compression-threshold=256
max-tick-time=-1
require-resource-pack=false
use-native-transport=true
max-players=20
online-mode=false
enable-status=true
allow-flight=false
initial-disabled-packs=
broadcast-rcon-to-ops=true
view-distance=6
server-ip=127.0.0.1
resource-pack-prompt=
allow-nether=false
server-port=0
enable-rcon=false
sync-chunk-writes=false
op-permission-level=4
prevent-proxy-connections=false
hide-online-players=false
resource-pack=
entity-broadcast-range-percentage=100
simulation-distance=6
rcon.password=
player-idle-timeout=0
debug=false
force-gamemode=false
rate-limit=0
hardcore=false
white-list=false
broadcast-console-to-ops=true
spawn-npcs=true
spawn-animals=true
function-permission-level=2
initial-enabled-packs=vanilla
level-type=minecraft\:normal
text-filtering-config=
spawn-monsters=true
enforce-whitelist=false
spawn-protection=0
resource-pack-sha1=
max-world-size=29999984
"@
Set-Content -Path "$runDir\server.properties" -Value $serverProps -Encoding ASCII

$bukkitYml = @"
settings:
  allow-end: false
  warn-on-overload: false
  permissions-file: permissions.yml
  update-folder: update
  plugin-profiling: false
  connection-throttle: -1
  query-plugins: false
  deprecated-verbose: default
  shutdown-message: Server closed
"@
Set-Content -Path "$runDir\bukkit.yml" -Value $bukkitYml -Encoding ASCII

$spigotYml = @"
settings:
  timeout-time: 300
  restart-on-crash: false
"@
Set-Content -Path "$runDir\spigot.yml" -Value $spigotYml -Encoding ASCII

Copy-Item $pluginJar "$runDir\plugins\ChunkBench.jar" -Force

function Clean-RunWorlds($dir) {
    if ((Get-Item -LiteralPath $dir).Attributes -band [IO.FileAttributes]::ReparsePoint) {
        throw "Refusing to clean a redirected benchmark directory: $dir"
    }
    foreach ($w in @("world", "world_nether", "world_the_end", "compat_hybrid", "compat_custom", "light_complex", "light_vanilla")) {
        $p = Join-Path $dir $w
        if (Test-Path -LiteralPath $p) {
            $target = (Resolve-Path -LiteralPath $p).Path
            if ($target -ne (Join-Path $dir $w) -or ((Get-Item -LiteralPath $target).Attributes -band [IO.FileAttributes]::ReparsePoint)) {
                throw "Unexpected benchmark world path: $target"
            }
            Remove-Item -Recurse -Force -LiteralPath $target
        }
    }
}

$baseJvm = @("-Xms${HeapGB}G", "-Xmx${HeapGB}G")
if ($CompactHeaders) {
    $baseJvm += "-XX:+UseCompactObjectHeaders"
}
if ($Threads -gt 0) {
    $baseJvm += "-Dmax.bg.threads=$Threads"
}
if ($ExtraJvmArgs.Count -gt 0) {
    $baseJvm += $ExtraJvmArgs
}

if ($Mode -eq "worldgen") {
    $cpsList = @()
    for ($i = 1; $i -le $Runs; $i++) {
        Write-Host "=== [$Label] Worldgen Run $i/$Runs (radius=$Radius, threads=$Threads, seed=$Seed) ==="
        Clean-RunWorlds $runDir
        $outJson = Join-Path $resultsDir "wg_${Label}_run${i}.json"
        if (Test-Path -LiteralPath $outJson) { Remove-Item -LiteralPath $outJson }
        $argsList = @() + $baseJvm
        if ($Jfr -and $i -eq 1) {
            $jfrFile = Join-Path $resultsDir "wg_${Label}.jfr"
            $argsList += "-XX:StartFlightRecording=filename=$jfrFile,settings=profile,dumponexit=true"
        }
        $argsList += @(
            "-Dbench.mode=worldgen",
            "-Dbench.label=${Label}_run${i}",
            "-Dbench.wgRadius=$Radius",
            "-Dbench.wgWarmupRadius=$WarmupRadius",
            "-Dbench.out=$outJson",
            "-jar", $jarPath, "--nogui"
        )
        Push-Location $runDir
        try {
            $prevErr = $ErrorActionPreference
            $ErrorActionPreference = "Continue"
            & $javaExe @argsList 2>&1 | ForEach-Object { $_.ToString() } | Select-String -Pattern "\[ChunkBench\]|\[PillowMC\]|Done \(|ERROR|Exception|Caused by"
            $exitCode = $LASTEXITCODE
            $ErrorActionPreference = $prevErr
            if ($exitCode -ne 0) { throw "Java exited with code $exitCode" }
        } finally {
            Pop-Location
        }
        if (-not (Test-Path $outJson)) { throw "Benchmark output missing: $outJson" }
        $data = Get-Content $outJson -Raw | ConvertFrom-Json
        $expectedChunks = (2 * $Radius + 1) * (2 * $Radius + 1)
        if ($data.chunks -ne $expectedChunks -or $data.preloaded -ne 0) {
            throw "Incomplete or preloaded worldgen run: $outJson"
        }
        $cpsList += [double]$data.chunks_per_sec
    }
    $sorted = @($cpsList | Sort-Object)
    $median = ($sorted[[math]::Floor(($Runs - 1) / 2)] + $sorted[[math]::Floor($Runs / 2)]) / 2
    Write-Host ("=== [{0}] MEDIAN: {1:N2} chunks/s (runs: {2}) ===" -f $Label, $median, (($cpsList | ForEach-Object { "{0:N1}" -f $_ }) -join ", "))
} else {
    Write-Host "=== [$Label] $Mode (radius=$Radius, threads=$Threads, seed=$Seed) ==="
    Clean-RunWorlds $runDir
    $prefix = if ($Mode -eq "plugin-compat") { "plugin_compat" } else { $Mode }
    $parityOut = Join-Path $resultsDir "${prefix}_${Label}.txt"
    if (Test-Path -LiteralPath $parityOut) { Remove-Item -LiteralPath $parityOut }
    $argsList = @() + $baseJvm + @(
        "-Dbench.mode=$Mode",
        "-Dbench.wgRadius=$Radius",
        "-Dbench.seed=$Seed",
        "-Dbench.parityOut=$parityOut",
        "-jar", $jarPath, "--nogui"
    )
    Push-Location $runDir
    try {
        $prevErr = $ErrorActionPreference
        $ErrorActionPreference = "Continue"
        & $javaExe @argsList 2>&1 | ForEach-Object { $_.ToString() } | Select-String -Pattern "\[ChunkBench\]|Done \(|ERROR|Exception|Caused by"
        $exitCode = $LASTEXITCODE
        $ErrorActionPreference = $prevErr
        if ($exitCode -ne 0) { throw "Java exited with code $exitCode" }
    } finally {
        Pop-Location
    }
    if (-not (Test-Path $parityOut)) { throw "Parity output missing: $parityOut" }
}
