param(
    [Parameter(Mandatory=$true)][string]$BuildToolsDir,
    [switch]$SkipBuild
)

$ErrorActionPreference = "Stop"
$repoRoot = (Resolve-Path "$PSScriptRoot\..").Path
$bt = (Resolve-Path $BuildToolsDir).Path
$spigotSrv = "$bt\Spigot\Spigot-Server"
$decompile = (Get-ChildItem "$bt\work" -Directory -Filter "decompile-*" | Select-Object -First 1).FullName

if (-not (Test-Path $spigotSrv)) {
    throw "Spigot-Server not found at $spigotSrv. Run BuildTools --rev latest --compile SPIGOT first."
}
if (-not $decompile) {
    throw "Decompiled vanilla sources not found under $bt\work\decompile-*"
}

Write-Host "Using Spigot-Server: $spigotSrv"
Write-Host "Using Decompile dir: $decompile"

# 1. Copy untouched vanilla files targeted by patches/vanilla/*.patch into Spigot-Server
$vanillaFiles = @(
    "net/minecraft/network/protocol/game/ClientboundLevelChunkPacketData.java",
    "net/minecraft/server/level/ChunkGenerationTask.java",
    "net/minecraft/server/level/ChunkTaskDispatcher.java",
    "net/minecraft/server/level/ThreadedLevelLightEngine.java",
    "net/minecraft/util/SimpleBitStorage.java",
    "net/minecraft/util/thread/AbstractConsecutiveExecutor.java",
    "net/minecraft/world/level/chunk/PalettedContainer.java",
    "net/minecraft/world/level/chunk/storage/IOWorker.java",
    "net/minecraft/world/level/chunk/storage/RegionFileStorage.java",
    "net/minecraft/world/level/chunk/storage/SectionStorage.java",
    "net/minecraft/world/level/lighting/ChunkSkyLightSources.java",
    "net/minecraft/world/level/lighting/DataLayerStorageMap.java",
    "net/minecraft/world/level/lighting/LayerLightSectionStorage.java",
    "net/minecraft/world/level/lighting/SkyLightSectionStorage.java"
)

foreach ($rel in $vanillaFiles) {
    $src = "$decompile\$($rel -replace '/', '\')"
    $dst = "$spigotSrv\src\main\java\$($rel -replace '/', '\')"
    $dstDir = Split-Path $dst -Parent
    New-Item -ItemType Directory -Force -Path $dstDir | Out-Null
    Copy-Item $src $dst -Force
}

# 2. Apply all unified patches (Spigot + Vanilla)
$allPatches = @(Get-ChildItem "$repoRoot\patches\spigot\*.patch") + @(Get-ChildItem "$repoRoot\patches\vanilla\*.patch")
foreach ($p in $allPatches) {
    Write-Host "Applying $($p.Name)..."
    git -C $spigotSrv apply --ignore-whitespace --whitespace=nowarn $p.FullName
    if ($LASTEXITCODE -ne 0) {
        throw "Failed to apply patch: $($p.FullName)"
    }
}

# 3. Copy original PillowMC sources
Copy-Item "$repoRoot\src\main\java\net\minecraft\world\level\chunk\storage\FastChunkDeserializer.java" `
          "$spigotSrv\src\main\java\net\minecraft\world\level\chunk\storage\FastChunkDeserializer.java" -Force

Write-Host "All PillowMC patches applied cleanly!"

if (-not $SkipBuild) {
    $mvn = (Get-ChildItem "$bt\apache-maven-*\bin\mvn.cmd" | Select-Object -First 1).FullName
    if (-not $mvn) { $mvn = "mvn" }
    Write-Host "Building PillowMC server jar..."
    & $mvn -f "$spigotSrv\pom.xml" package -DskipTests
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    Write-Host "Built: $spigotSrv\target\spigot-26.3-R0.1-SNAPSHOT-bootstrap.jar"
}
