param(
    [string]$BuildToolsDir = "$PSScriptRoot\..\buildtools",
    [string]$Version = ""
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

if (-not (Test-Path $spigotSrv)) { throw "Spigot-Server not found at $spigotSrv" }
if (-not (Test-Path $spigotApi)) { throw "Spigot-API not found at $spigotApi" }
if (-not $decompile) { throw "Decompile directory not found under $bt\work\decompile-*" }

# Validate stock-base tags before deleting any existing patches
git -C $spigotSrv rev-parse --verify --quiet "refs/tags/stock-base^{commit}" | Out-Null
if ($LASTEXITCODE -ne 0) { throw "Spigot-Server is missing required 'refs/tags/stock-base' git tag" }
git -C $spigotApi rev-parse --verify --quiet "refs/tags/stock-base^{commit}" | Out-Null
if ($LASTEXITCODE -ne 0) { throw "Spigot-API is missing required 'refs/tags/stock-base' git tag" }

$patchesRel = if ($descriptor.paths.patches) { $descriptor.paths.patches } else { "patches" }
$srcRel = if ($descriptor.paths.src) { $descriptor.paths.src } else { "src/main/java" }
$patchesRoot = Join-Path $versionDir ($patchesRel -replace '/', '\')
$commonSrcRoot = Join-Path $repoRoot (($registry.commonSourceDir) -replace '/', '\')
$versionSrcRoot = Join-Path $versionDir ($srcRel -replace '/', '\')

$spigotPatchDir = Join-Path $patchesRoot "spigot"
$vanillaPatchDir = Join-Path $patchesRoot "vanilla"
$apiPatchDir = Join-Path $patchesRoot "api"
New-Item -ItemType Directory -Force -Path $spigotPatchDir, $vanillaPatchDir, $apiPatchDir | Out-Null

# Clean previous patches
Get-ChildItem $spigotPatchDir -Filter "*.patch" | Remove-Item -Force
Get-ChildItem $vanillaPatchDir -Filter "*.patch" | Remove-Item -Force
Get-ChildItem $apiPatchDir -Filter "*.patch" | Remove-Item -Force

# 1. Export Spigot-tracked modified files (diff vs stock-base, including pom.xml)
$modifiedSpigotRaw = @(git -C $spigotSrv diff --name-only refs/tags/stock-base)
if ($LASTEXITCODE -ne 0) { throw "git diff --name-only failed for Spigot-Server" }
$modifiedSpigot = @($modifiedSpigotRaw | Where-Object { $_ -like "src/main/java/*" -or $_ -eq "pom.xml" } | Sort-Object)
$idx = 1
foreach ($rel in $modifiedSpigot) {
    $cls = [IO.Path]::GetFileNameWithoutExtension($rel)
    $patchName = "{0:D4}-{1}.patch" -f $idx, $cls
    $patchPath = Join-Path $spigotPatchDir $patchName
    $diffLines = git -C $spigotSrv diff --binary refs/tags/stock-base -- $rel
    if ($LASTEXITCODE -ne 0) { throw "git diff failed for Spigot-Server file $rel" }
    [IO.File]::WriteAllText($patchPath, (($diffLines -join "`n") + "`n"), [Text.UTF8Encoding]::new($false))
    Write-Host "Exported spigot patch: $patchName ($rel)"
    $idx++
}

# 2. Export untracked vanilla-derived files (diff vs decompile-*) and original PillowMC files
$untracked = @(git -C $spigotSrv ls-files --others --exclude-standard src/main/java | Where-Object { $_ -like "*.java" } | Sort-Object)
$vanillaManifest = New-Object System.Collections.Generic.List[string]
$vIdx = 1
foreach ($rel in $untracked) {
    $subRel = $rel.Substring("src/main/java/".Length)
    $decompilePath = Join-Path $decompile ($subRel -replace '/', '\')
    $livePath = Join-Path $spigotSrv ($rel -replace '/', '\')

    if (Test-Path $decompilePath) {
        $cls = [IO.Path]::GetFileNameWithoutExtension($rel)
        $patchName = "{0:D4}-{1}.patch" -f $vIdx, $cls
        $patchPath = Join-Path $vanillaPatchDir $patchName

        $prevErr = $ErrorActionPreference
        $ErrorActionPreference = "Continue"
        $rawDiff = @(git diff --no-index -- $decompilePath $livePath)
        $rc = $LASTEXITCODE
        $ErrorActionPreference = $prevErr
        if ($rc -ne 0 -and $rc -ne 1) {
            throw "git diff --no-index failed ($rc) for $rel"
        }
        if ($rawDiff.Count -eq 0) {
            Write-Host "Skipping unmodified vanilla file: $subRel"
            continue
        }

        # Rewrite diff header paths to clean Spigot-Server-relative paths (a/src/main/java/... -> b/src/main/java/...)
        $normLines = New-Object System.Collections.Generic.List[string]
        foreach ($line in $rawDiff) {
            if ($line.StartsWith("diff --git ")) {
                $normLines.Add("diff --git a/$rel b/$rel")
            } elseif ($line.StartsWith("--- ")) {
                $normLines.Add("--- a/$rel")
            } elseif ($line.StartsWith("+++ ")) {
                $normLines.Add("+++ b/$rel")
            } else {
                $normLines.Add($line)
            }
        }
        [IO.File]::WriteAllText($patchPath, (($normLines -join "`n") + "`n"), [Text.UTF8Encoding]::new($false))
        $vanillaManifest.Add($subRel)
        Write-Host "Exported vanilla patch: $patchName ($subRel)"
        $vIdx++
    } else {
        # Original PillowMC class: sync back to version-specific dir if present, else sharedGroup dir, else common/, else version-specific (new)
        $relWin = $subRel -replace '/', '\'
        $verDst = Join-Path $versionSrcRoot $relWin
        $commonDst = Join-Path $commonSrcRoot $relWin
        $sharedMatch = $null
        $sharedGroupName = $null
        if ($descriptor.sharedGroups -and $registry.sharedSourceDirs) {
            foreach ($grp in $descriptor.sharedGroups) {
                $grpProp = $registry.sharedSourceDirs.PSObject.Properties[$grp]
                if ($grpProp) {
                    $cand = Join-Path (Join-Path $repoRoot ($grpProp.Value -replace '/', '\')) $relWin
                    if (Test-Path $cand) {
                        $sharedMatch = $cand
                        $sharedGroupName = $grp
                        break
                    }
                }
            }
        }
        if (Test-Path $verDst) {
            $dst = $verDst
            $scope = "version $Version"
        } elseif ($sharedMatch) {
            $dst = $sharedMatch
            $scope = "shared:$sharedGroupName"
        } elseif (Test-Path $commonDst) {
            $dst = $commonDst
            $scope = "common"
        } else {
            $dst = $verDst
            $scope = "version $Version (new)"
        }
        New-Item -ItemType Directory -Force -Path (Split-Path $dst -Parent) | Out-Null
        Copy-Item $livePath $dst -Force
        Write-Host "Synced original PillowMC class [$scope]: $subRel"
    }
}

# 3. Export Spigot-API tracked modified files (diff vs stock-base)
$modifiedApiRaw = @(git -C $spigotApi diff --name-only refs/tags/stock-base)
if ($LASTEXITCODE -ne 0) { throw "git diff --name-only failed for Spigot-API" }
$modifiedApi = @($modifiedApiRaw | Where-Object { $_ -like "src/main/java/*" -or $_ -eq "pom.xml" } | Sort-Object)
$aIdx = 1
foreach ($rel in $modifiedApi) {
    $cls = [IO.Path]::GetFileNameWithoutExtension($rel)
    $patchName = "{0:D4}-{1}.patch" -f $aIdx, $cls
    $patchPath = Join-Path $apiPatchDir $patchName
    $diffLines = git -C $spigotApi diff --binary refs/tags/stock-base -- $rel
    if ($LASTEXITCODE -ne 0) { throw "git diff failed for Spigot-API file $rel" }
    [IO.File]::WriteAllText($patchPath, (($diffLines -join "`n") + "`n"), [Text.UTF8Encoding]::new($false))
    Write-Host "Exported api patch: $patchName ($rel)"
    $aIdx++
}

$manifestPath = Join-Path $vanillaPatchDir "manifest.txt"
[IO.File]::WriteAllText($manifestPath, (($vanillaManifest -join "`n") + "`n"), [Text.UTF8Encoding]::new($false))
Write-Host ""
Write-Host "Export complete [$Version]: $($idx - 1) spigot patches, $($vIdx - 1) vanilla patches, $($aIdx - 1) api patches, manifest written to versions/$Version/patches/vanilla/manifest.txt."
