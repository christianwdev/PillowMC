param(
    [Parameter(Mandatory=$true)][string]$Label,
    [Parameter(Mandatory=$true)][string]$ServerJar,
    [ValidateSet("runtime-bench", "runtime-parity")][string]$Mode = "runtime-bench",
    [ValidateSet("all", "mob_ai", "entity_collision", "netcode_packets", "block_ticks", "live_server")][string]$Suite = "all",
    [int]$Runs = 2,
    [string]$Seed = "114862964781274189",
    [switch]$Jfr,
    [int]$HeapGB = 4,
    [switch]$CompactHeaders
)

$ErrorActionPreference = "Stop"
$root = (Resolve-Path "$PSScriptRoot\..").Path
$jdkHome = (Get-ChildItem "$root\.tools\jdk25" -Directory | Select-Object -First 1).FullName
if (-not $jdkHome) { throw "JDK 25 not found in $root\.tools\jdk25" }
$javaExe = "$jdkHome\bin\java.exe"
$jarPath = (Resolve-Path $ServerJar).Path
$pluginJar = "$root\benchmarks\plugin\target\chunk-bench-plugin-1.0.0.jar"
if (-not (Test-Path $pluginJar)) { throw "ChunkBench plugin not built: $pluginJar" }

$runDir = "$root\benchmarks\run_rt_$Label"
$resultsDir = "$root\benchmarks\results"
New-Item -ItemType Directory -Force -Path $runDir, "$runDir\plugins", $resultsDir | Out-Null

Set-Content -Path "$runDir\eula.txt" -Value "eula=true" -Encoding ASCII
$serverProps = @"
enable-jmx-monitoring=false
level-seed=$Seed
gamemode=survival
enable-command-block=false
enable-query=false
generator-settings={}
enforce-secure-profile=false
level-name=world
motd=PillowMC Runtime Benchmark
pvp=true
generate-structures=true
max-chained-neighbor-updates=1000000
difficulty=normal
network-compression-threshold=256
max-tick-time=-1
require-resource-pack=false
use-native-transport=true
max-players=20
online-mode=false
enable-status=true
allow-flight=false
broadcast-rcon-to-ops=true
view-distance=8
server-ip=127.0.0.1
allow-nether=false
server-port=0
enable-rcon=false
sync-chunk-writes=false
op-permission-level=4
hide-online-players=false
entity-broadcast-range-percentage=100
simulation-distance=8
debug=false
force-gamemode=false
rate-limit=0
hardcore=false
white-list=false
broadcast-console-to-ops=true
spawn-npcs=true
spawn-animals=true
initial-enabled-packs=vanilla
level-type=minecraft\:normal
spawn-monsters=true
enforce-whitelist=false
spawn-protection=0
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
world-settings:
  default:
    entity-activation-range:
      animals: 128
      monsters: 128
      raiders: 128
      misc: 128
      villagers: 128
"@
Set-Content -Path "$runDir\spigot.yml" -Value $spigotYml -Encoding ASCII

Copy-Item $pluginJar "$runDir\plugins\ChunkBench.jar" -Force

function Clean-RuntimeWorlds($dir) {
    foreach ($w in @("world", "world_nether", "world_the_end", "rt_mob_ai", "rt_collision", "rt_block_ticks", "rt_parity")) {
        $p = Join-Path $dir $w
        if (Test-Path $p) { Remove-Item -Recurse -Force $p }
    }
}

$baseJvm = @("-Xms${HeapGB}G", "-Xmx${HeapGB}G")
if ($CompactHeaders) {
    $baseJvm += "-XX:+UseCompactObjectHeaders"
}

if ($Mode -eq "runtime-bench") {
    for ($i = 1; $i -le $Runs; $i++) {
        Write-Host "=== [$Label] Runtime Bench Run $i/$Runs (suite=$Suite, seed=$Seed) ==="
        Clean-RuntimeWorlds $runDir
        $outJson = "$resultsDir\rt_${Label}_${Suite}_run${i}.json"
        $argsList = @() + $baseJvm
        if ($Jfr -and $i -eq 1) {
            $jfrFile = "$resultsDir\rt_${Label}_${Suite}.jfr"
            $argsList += "-XX:StartFlightRecording=filename=$jfrFile,settings=profile,dumponexit=true"
        }
        $argsList += @(
            "-Dbench.mode=runtime-bench",
            "-Dbench.runtimeSuite=$Suite",
            "-Dbench.label=${Label}_run${i}",
            "-Dbench.seed=$Seed",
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
    }
} else {
    Write-Host "=== [$Label] Runtime Parity (seed=$Seed) ==="
    Clean-RuntimeWorlds $runDir
    $outFile = "$resultsDir\runtime-parity_${Label}.txt"
    $argsList = @() + $baseJvm + @(
        "-Dbench.mode=runtime-parity",
        "-Dbench.label=$Label",
        "-Dbench.seed=$Seed",
        "-Dbench.parityOut=$outFile",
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
}
