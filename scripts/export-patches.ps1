param(
    [string]$BuildToolsDir = "$PSScriptRoot\..\buildtools"
)

$ErrorActionPreference = "Stop"
$repoRoot = (Resolve-Path "$PSScriptRoot\..").Path
$bt = (Resolve-Path $BuildToolsDir).Path
$spigotSrv = "$bt\Spigot\Spigot-Server"
$decompile = (Get-ChildItem "$bt\work" -Directory -Filter "decompile-*" | Select-Object -First 1).FullName

if (-not (Test-Path $spigotSrv)) { throw "Spigot-Server not found at $spigotSrv" }
if (-not $decompile) { throw "Decompile directory not found under $bt\work\decompile-*" }

$spigotPatchDir = "$repoRoot\patches\spigot"
$vanillaPatchDir = "$repoRoot\patches\vanilla"
New-Item -ItemType Directory -Force -Path $spigotPatchDir, $vanillaPatchDir | Out-Null

# Clean previous patches
Get-ChildItem $spigotPatchDir -Filter "*.patch" | Remove-Item -Force
Get-ChildItem $vanillaPatchDir -Filter "*.patch" | Remove-Item -Force

# 1. Export Spigot-tracked modified files (diff vs stock-base, including pom.xml)
$modifiedSpigot = @(git -C $spigotSrv diff --name-only stock-base | Where-Object { $_ -like "src/main/java/*" -or $_ -eq "pom.xml" } | Sort-Object)
$idx = 1
foreach ($rel in $modifiedSpigot) {
    $cls = [IO.Path]::GetFileNameWithoutExtension($rel)
    $patchName = "{0:D4}-{1}.patch" -f $idx, $cls
    $patchPath = Join-Path $spigotPatchDir $patchName
    $diffLines = git -C $spigotSrv diff --binary stock-base -- $rel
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
        # Original PillowMC class (no Mojang source counterpart)
        $dst = Join-Path "$repoRoot\src\main\java" ($subRel -replace '/', '\')
        New-Item -ItemType Directory -Force -Path (Split-Path $dst -Parent) | Out-Null
        Copy-Item $livePath $dst -Force
        Write-Host "Synced original PillowMC class: $subRel"
    }
}

$manifestPath = Join-Path $vanillaPatchDir "manifest.txt"
[IO.File]::WriteAllText($manifestPath, (($vanillaManifest -join "`n") + "`n"), [Text.UTF8Encoding]::new($false))
Write-Host ""
Write-Host "Export complete: $($idx - 1) spigot patches, $($vIdx - 1) vanilla patches, manifest written to patches/vanilla/manifest.txt."
