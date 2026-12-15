param(
    [Parameter(Mandatory=$true)][string]$BuildToolsDir,
    [string]$Version = "",
    [switch]$SkipBuild
)

$ErrorActionPreference = "Stop"
$repoRoot = (Resolve-Path "$PSScriptRoot\..").Path
$registryPath = Join-Path $repoRoot "versions.json"
if (-not (Test-Path $registryPath)) {
    throw "Missing versions.json registry at $registryPath"
}
$registry = Get-Content $registryPath -Raw | ConvertFrom-Json
if ([string]::IsNullOrWhiteSpace($Version)) {
    $Version = if ($env:PILLOW_MC_VERSION) { $env:PILLOW_MC_VERSION } else { $registry.defaultVersion }
}
$verEntry = $registry.versions.PSObject.Properties[$Version]
if (-not $verEntry) {
    $avail = ($registry.versions.PSObject.Properties.Name -join ", ")
    throw "Unknown PillowMC version '$Version'. Available versions: $avail"
}

$versionDir = Join-Path $repoRoot ($verEntry.Value.dir -replace '/', '\')
$descriptorPath = Join-Path $versionDir "version.json"
if (-not (Test-Path $descriptorPath)) {
    throw "Missing version descriptor: $descriptorPath"
}
$descriptor = Get-Content $descriptorPath -Raw | ConvertFrom-Json

$bt = (Resolve-Path $BuildToolsDir).Path
$spigotSrv = "$bt\Spigot\Spigot-Server"
$spigotApi = "$bt\Spigot\Spigot-API"
$decompile = (Get-ChildItem "$bt\work" -Directory -Filter "decompile-*" | Select-Object -First 1).FullName

if (-not (Test-Path $spigotSrv)) {
    throw "Spigot-Server not found at $spigotSrv. Run BuildTools --rev $($descriptor.buildToolsRev) --compile SPIGOT first."
}
if (-not (Test-Path $spigotApi)) {
    throw "Spigot-API not found at $spigotApi. Run BuildTools --rev $($descriptor.buildToolsRev) --compile SPIGOT first."
}
if (-not $decompile) {
    throw "Decompiled vanilla sources not found under $bt\work\decompile-*"
}

$patchesRel = if ($descriptor.paths.patches) { $descriptor.paths.patches } else { "patches" }
$srcRel = if ($descriptor.paths.src) { $descriptor.paths.src } else { "src/main/java" }
$patchesRoot = Join-Path $versionDir ($patchesRel -replace '/', '\')
$commonSrcRoot = Join-Path $repoRoot (($registry.commonSourceDir) -replace '/', '\')
$versionSrcRoot = Join-Path $versionDir ($srcRel -replace '/', '\')

Write-Host "PillowMC target version: $Version (BuildTools rev $($descriptor.buildToolsRev), Java $($descriptor.java)+)"
Write-Host "Using Spigot-Server: $spigotSrv"
Write-Host "Using Decompile dir: $decompile"

# 1. Copy untouched vanilla files listed in versions/<ver>/patches/vanilla/manifest.txt into Spigot-Server
$manifestPath = Join-Path $patchesRoot "vanilla\manifest.txt"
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
$spigotPatches = @(Get-ChildItem (Join-Path $patchesRoot "spigot\*.patch") -ErrorAction SilentlyContinue | Sort-Object Name)
$vanillaPatches = @(Get-ChildItem (Join-Path $patchesRoot "vanilla\*.patch") -ErrorAction SilentlyContinue | Sort-Object Name)
$allPatches = $spigotPatches + $vanillaPatches
foreach ($p in $allPatches) {
    Write-Host "Applying $($p.Name)..."
    git -C $spigotSrv apply --ignore-whitespace --whitespace=nowarn $p.FullName
    if ($LASTEXITCODE -ne 0) {
        throw "Failed to apply patch: $($p.FullName)"
    }
}

# 2b. Apply Spigot-API unified patches (required by Spigot-Server)
$apiPatchDir = Join-Path $patchesRoot "api"
if (-not (Test-Path $apiPatchDir)) {
    throw "Required API patch directory not found: $apiPatchDir"
}
$apiPatches = @(Get-ChildItem "$apiPatchDir\*.patch" -ErrorAction SilentlyContinue | Sort-Object Name)
foreach ($p in $apiPatches) {
    Write-Host "Applying API $($p.Name)..."
    git -C $spigotApi apply --ignore-whitespace --whitespace=nowarn $p.FullName
    if ($LASTEXITCODE -ne 0) {
        throw "Failed to apply API patch: $($p.FullName)"
    }
}

# 2c. Copy opt-in shared API classes declared in version.json sharedApiGroups (e.g. common-api/src/main/java/)
$sharedApiCount = 0
if ($descriptor.sharedApiGroups -and $registry.sharedApiSourceDirs) {
    foreach ($grp in $descriptor.sharedApiGroups) {
        $grpProp = $registry.sharedApiSourceDirs.PSObject.Properties[$grp]
        if (-not $grpProp) { throw "Unknown sharedApiGroup '$grp' in $descriptorPath" }
        $grpRoot = Join-Path $repoRoot ($grpProp.Value -replace '/', '\')
        if (Test-Path $grpRoot) {
            $grpFiles = Get-ChildItem -Recurse -File $grpRoot -Filter "*.java"
            foreach ($f in $grpFiles) {
                $rel = $f.FullName.Substring($grpRoot.Length).TrimStart('\', '/')
                $relGit = "src/main/java/" + ($rel -replace '\\', '/')
                $trackedMatch = @(git -C $spigotApi ls-files -- $relGit)
                if ($trackedMatch.Count -gt 0) {
                    throw "Shared API class [$grp] $rel collides with tracked upstream Spigot-API file $relGit"
                }
                $dst = Join-Path "$spigotApi\src\main\java" $rel
                New-Item -ItemType Directory -Force -Path (Split-Path $dst -Parent) | Out-Null
                Copy-Item $f.FullName $dst -Force
                $sharedApiCount++
                Write-Host "Copied shared PillowMC API class [$grp]: $rel"
            }
        }
    }
}

# 3a. Copy version-independent shared PillowMC classes from common/src/main/java/
if (Test-Path $commonSrcRoot) {
    $commonFiles = Get-ChildItem -Recurse -File $commonSrcRoot -Filter "*.java"
    foreach ($f in $commonFiles) {
        $rel = $f.FullName.Substring($commonSrcRoot.Length).TrimStart('\', '/')
        $dst = Join-Path "$spigotSrv\src\main\java" $rel
        New-Item -ItemType Directory -Force -Path (Split-Path $dst -Parent) | Out-Null
        Copy-Item $f.FullName $dst -Force
        Write-Host "Copied shared PillowMC class [common]: $rel"
    }
}

# 3a-res. Copy version-independent shared PillowMC resources (e.g. bundled native SIMD libs) from common/src/main/resources/
$commonResRoot = Join-Path (Split-Path $commonSrcRoot -Parent) "resources"
if (Test-Path $commonResRoot) {
    $commonResFiles = Get-ChildItem -Recurse -File $commonResRoot
    foreach ($f in $commonResFiles) {
        $rel = $f.FullName.Substring($commonResRoot.Length).TrimStart('\', '/')
        $dst = Join-Path "$spigotSrv\src\main\resources" $rel
        New-Item -ItemType Directory -Force -Path (Split-Path $dst -Parent) | Out-Null
        Copy-Item $f.FullName $dst -Force
        Write-Host "Copied shared PillowMC resource [common]: $rel"
    }
}

# 3b. Copy shared group classes declared in version.json sharedGroups (e.g. common-mojang/src/main/java/)
if ($descriptor.sharedGroups -and $registry.sharedSourceDirs) {
    foreach ($grp in $descriptor.sharedGroups) {
        $grpProp = $registry.sharedSourceDirs.PSObject.Properties[$grp]
        if (-not $grpProp) { throw "Unknown sharedGroup '$grp' in $descriptorPath" }
        $grpRoot = Join-Path $repoRoot ($grpProp.Value -replace '/', '\')
        if (Test-Path $grpRoot) {
            $grpFiles = Get-ChildItem -Recurse -File $grpRoot -Filter "*.java"
            foreach ($f in $grpFiles) {
                $rel = $f.FullName.Substring($grpRoot.Length).TrimStart('\', '/')
                $dst = Join-Path "$spigotSrv\src\main\java" $rel
                New-Item -ItemType Directory -Force -Path (Split-Path $dst -Parent) | Out-Null
                Copy-Item $f.FullName $dst -Force
                Write-Host "Copied shared PillowMC class [$grp]: $rel"
            }
        }
    }
}

# 3c. Copy version-specific PillowMC classes from versions/<ver>/src/main/java/ (overlays shared dirs if overriding)
if (Test-Path $versionSrcRoot) {
    $origFiles = Get-ChildItem -Recurse -File $versionSrcRoot -Filter "*.java"
    foreach ($f in $origFiles) {
        $rel = $f.FullName.Substring($versionSrcRoot.Length).TrimStart('\', '/')
        $dst = Join-Path "$spigotSrv\src\main\java" $rel
        New-Item -ItemType Directory -Force -Path (Split-Path $dst -Parent) | Out-Null
        Copy-Item $f.FullName $dst -Force
        Write-Host "Copied $Version PillowMC class: $rel"
    }
}

Write-Host "All PillowMC $Version patches applied cleanly! ($($allPatches.Count) server patches, $($apiPatches.Count) api patches, $sharedApiCount shared api classes)"

if (-not $SkipBuild) {
    $jdkFolder = ".tools\jdk$($descriptor.java)"
    $localJdk = Get-ChildItem (Join-Path $repoRoot $jdkFolder) -Directory -ErrorAction SilentlyContinue | Select-Object -First 1
    if (-not $localJdk) {
        $localJdk = Get-ChildItem (Join-Path $repoRoot ".tools\jdk25") -Directory -ErrorAction SilentlyContinue | Select-Object -First 1
    }
    if ($localJdk) {
        $env:JAVA_HOME = $localJdk.FullName
        $env:PATH = "$($localJdk.FullName)\bin;$env:PATH"
    }
    $mvn = (Get-ChildItem "$bt\apache-maven-*\bin\mvn.cmd" -ErrorAction SilentlyContinue | Select-Object -First 1).FullName
    if (-not $mvn) {
        $mvn = (Get-ChildItem (Join-Path $repoRoot ".tools\buildtools-*\apache-maven-*\bin\mvn.cmd") -ErrorAction SilentlyContinue | Select-Object -First 1).FullName
    }
    if (-not $mvn) { $mvn = "mvn" }
    if ($apiPatches.Count -gt 0 -or $sharedApiCount -gt 0) {
        Write-Host "Installing patched Spigot-API..."
        & $mvn -f "$spigotApi\pom.xml" install -DskipTests -T 1C
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    }
    Write-Host "Building PillowMC $Version server jar..."
    & $mvn -f "$spigotSrv\pom.xml" package -DskipTests -T 1C
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    Write-Host "Built: $spigotSrv\target\$($descriptor.bootstrapJar)"
}
