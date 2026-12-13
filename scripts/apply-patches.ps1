param(
    [Parameter(Mandatory=$true)][string]$BuildToolsDir,
    [switch]$SkipBuild
)

$ErrorActionPreference = "Stop"
$repoRoot = (Resolve-Path "$PSScriptRoot\..").Path
$bt = (Resolve-Path $BuildToolsDir).Path
$spigotSrv = "$bt\Spigot\Spigot-Server"
$spigotApi = "$bt\Spigot\Spigot-API"
$decompile = (Get-ChildItem "$bt\work" -Directory -Filter "decompile-*" | Select-Object -First 1).FullName

if (-not (Test-Path $spigotSrv)) {
    throw "Spigot-Server not found at $spigotSrv. Run BuildTools --rev latest --compile SPIGOT first."
}
if (-not (Test-Path $spigotApi)) {
    throw "Spigot-API not found at $spigotApi. Run BuildTools --rev latest --compile SPIGOT first."
}
if (-not $decompile) {
    throw "Decompiled vanilla sources not found under $bt\work\decompile-*"
}

Write-Host "Using Spigot-Server: $spigotSrv"
Write-Host "Using Decompile dir: $decompile"

# 1. Copy untouched vanilla files listed in patches/vanilla/manifest.txt into Spigot-Server
$manifestPath = "$repoRoot\patches\vanilla\manifest.txt"
if (-not (Test-Path $manifestPath)) {
    throw "Vanilla patch manifest not found: $manifestPath"
}
$vanillaFiles = @(Get-Content $manifestPath | ForEach-Object { $_.Trim() } | Where-Object { $_ -ne "" })

foreach ($rel in $vanillaFiles) {
    $src = "$decompile\$($rel -replace '/', '\')"
    $dst = "$spigotSrv\src\main\java\$($rel -replace '/', '\')"
    if (-not (Test-Path $src)) {
        throw "Expected vanilla source missing in decompile dir: $src"
    }
    $dstDir = Split-Path $dst -Parent
    New-Item -ItemType Directory -Force -Path $dstDir | Out-Null
    Copy-Item $src $dst -Force
}

# 2. Apply all unified patches (Spigot + Vanilla)
$allPatches = @(Get-ChildItem "$repoRoot\patches\spigot\*.patch" | Sort-Object Name) +
              @(Get-ChildItem "$repoRoot\patches\vanilla\*.patch" | Sort-Object Name)
foreach ($p in $allPatches) {
    Write-Host "Applying $($p.Name)..."
    git -C $spigotSrv apply --ignore-whitespace --whitespace=nowarn $p.FullName
    if ($LASTEXITCODE -ne 0) {
        throw "Failed to apply patch: $($p.FullName)"
    }
}

# 2b. Apply Spigot-API unified patches (required by Spigot-Server)
$apiPatchDir = "$repoRoot\patches\api"
if (-not (Test-Path $apiPatchDir)) {
    throw "Required API patch directory not found: $apiPatchDir"
}
$apiPatches = @(Get-ChildItem "$apiPatchDir\*.patch" | Sort-Object Name)
if ($apiPatches.Count -eq 0) {
    throw "No API patches found in $apiPatchDir"
}
foreach ($p in $apiPatches) {
    Write-Host "Applying API $($p.Name)..."
    git -C $spigotApi apply --ignore-whitespace --whitespace=nowarn $p.FullName
    if ($LASTEXITCODE -ne 0) {
        throw "Failed to apply API patch: $($p.FullName)"
    }
}

# 3. Copy all original PillowMC sources from src/main/java/
$origSrcRoot = "$repoRoot\src\main\java"
if (Test-Path $origSrcRoot) {
    $origFiles = Get-ChildItem -Recurse -File $origSrcRoot -Filter "*.java"
    foreach ($f in $origFiles) {
        $rel = $f.FullName.Substring($origSrcRoot.Length).TrimStart('\', '/')
        $dst = Join-Path "$spigotSrv\src\main\java" $rel
        New-Item -ItemType Directory -Force -Path (Split-Path $dst -Parent) | Out-Null
        Copy-Item $f.FullName $dst -Force
        Write-Host "Copied original PillowMC class: $rel"
    }
}

Write-Host "All PillowMC patches applied cleanly! ($($allPatches.Count) server patches, $($apiPatches.Count) api patches)"

if (-not $SkipBuild) {
    $localJdk = Get-ChildItem "$repoRoot\.tools\jdk25" -Directory -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($localJdk) {
        $env:JAVA_HOME = $localJdk.FullName
        $env:PATH = "$($localJdk.FullName)\bin;$env:PATH"
    }
    $mvn = (Get-ChildItem "$bt\apache-maven-*\bin\mvn.cmd" | Select-Object -First 1).FullName
    if (-not $mvn) { $mvn = "mvn" }
    if ($apiPatches.Count -gt 0) {
        Write-Host "Installing patched Spigot-API..."
        & $mvn -f "$spigotApi\pom.xml" install -DskipTests -T 1C
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    }
    Write-Host "Building PillowMC server jar..."
    & $mvn -f "$spigotSrv\pom.xml" package -DskipTests -T 1C
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    Write-Host "Built: $spigotSrv\target\spigot-26.3-R0.1-SNAPSHOT-bootstrap.jar"
}
