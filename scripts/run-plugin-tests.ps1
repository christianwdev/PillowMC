param(
    [string]$StockJar = ".\buildtools\spigot-26.3.jar",
    [string]$PillowJar = ".\buildtools\Spigot\Spigot-Server\target\spigot-26.3-R0.1-SNAPSHOT-bootstrap.jar",
    [string]$PluginDir = ".\benchmarks\third_party_plugins",
    [string]$PluginJar,
    [string]$Workspace = (Join-Path $PSScriptRoot '..\benchmarks'),
    [ValidateSet('all','voidgen','terraform','chunky')][string]$Suite = 'all',
    [switch]$OrderedFeatures,
    [switch]$Jfr,
    [ValidateRange(0, 128)][int]$GenRadius = 4,
    [ValidateScript({ $_ -ge 64 -and $_ % 16 -eq 0 })][int]$ChunkyRadius = 256,
    [string]$Seed = "114862964781274189",
    [int]$HeapGB = 4,
    [string]$PluginLock = (Join-Path $PSScriptRoot '../benchmarks/plugins/plugins.lock.json')
)

$ErrorActionPreference = "Stop"
$root = (Resolve-Path "$PSScriptRoot\..").Path
$jdkHome = if ($env:PILLOW_TEST_JDK) { $env:PILLOW_TEST_JDK } else { (Get-ChildItem "$root\.tools\jdk25" -Directory | Select-Object -First 1).FullName }
if (-not $jdkHome) { throw "JDK 25 not found in $root\.tools\jdk25" }
$javaExe = Join-Path $jdkHome 'bin/java'
if ($env:OS -eq 'Windows_NT') { $javaExe += '.exe' }
if ($OrderedFeatures -and $Suite -notin 'voidgen','terraform') { throw 'Use ordered generation with -Suite voidgen or terraform' }
$benchPluginJar = if ($PluginJar) { (Resolve-Path -LiteralPath $PluginJar).Path } else { "$root\benchmarks\plugin\target\chunk-bench-plugin-1.0.0.jar" }
if (-not (Test-Path $benchPluginJar)) { throw "ChunkBench plugin not built: $benchPluginJar" }

$stockPath = (Resolve-Path $StockJar).Path
$pillowPath = (Resolve-Path $PillowJar).Path
$benchHash = (Get-FileHash -Algorithm SHA256 -LiteralPath $benchPluginJar).Hash
$pins = Get-Content -Raw -LiteralPath $PluginLock | ConvertFrom-Json
if ((Get-FileHash -Algorithm SHA256 -LiteralPath $stockPath).Hash -eq (Get-FileHash -Algorithm SHA256 -LiteralPath $pillowPath).Hash) {
    throw 'Stock and candidate server binaries must be distinct'
}
$thirdPartyDir = (Resolve-Path $PluginDir).Path
$Workspace = (Resolve-Path -LiteralPath $Workspace).Path
$resultsDir = Join-Path $Workspace 'results'
. (Join-Path $PSScriptRoot 'tests/parity-report.ps1')
New-Item -ItemType Directory -Force -Path $resultsDir | Out-Null

function Invoke-PluginRun {
    param(
        [string]$RunLabel,
        [string]$ServerJar,
        [string]$ExtraPluginJar,
        [string]$PluginSha512,
        [string]$Mode,
        [string[]]$ExtraProps,
        [string]$OutFile
    )
    $runDir = Join-Path $Workspace "run_tp_$RunLabel"
    if (Test-Path $runDir) { throw "Use a fresh -Workspace. Existing test directory $runDir" }
    if (!(Test-Path -LiteralPath $ExtraPluginJar -PathType Leaf)) { throw "Missing plugin for $RunLabel" }
    if (Test-Path -LiteralPath $OutFile) { throw "Existing output $OutFile" }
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
    if ((Get-FileHash -Algorithm SHA256 -LiteralPath "$runDir\plugins\ChunkBench.jar").Hash -ne $benchHash) {
        throw "[$RunLabel] ChunkBench changed during the comparison"
    }
    $installed = Join-Path "$runDir/plugins" (Split-Path $ExtraPluginJar -Leaf)
    Copy-Item -LiteralPath $ExtraPluginJar -Destination $installed -Force
    if ($PluginSha512 -notmatch '^[0-9a-f]{128}$' -or (Get-FileHash -Algorithm SHA512 -LiteralPath $installed).Hash -ne $PluginSha512) {
        throw "[$RunLabel] Plugin digest mismatch. Check the pinned release in $PluginLock"
    }

    if ($Jfr) { $ExtraProps += "-XX:StartFlightRecording=filename=plugin.jfr,settings=profile,dumponexit=true" }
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
        $errors = $logOut | Select-String -Pattern "/(ERROR|SEVERE|FATAL)\]|Exception in thread|generated an exception"
        if ($errors) {
            throw "[$RunLabel] Server errors in log. $($errors[0])"
        }
    } finally {
        Pop-Location
    }
    if (-not (Test-Path $OutFile)) {
        throw "[$RunLabel] Missing expected output file: $OutFile"
    }
    $radius = if ($Mode -eq 'chunky-bench') { 4 } else { $GenRadius }
    $center = if ($OrderedFeatures) { 512 } else { 0 }
    Assert-Report 'wg-parity-exact' "$OutFile.detail.txt" $radius -Center $center
    if ($Mode -eq 'third-party-gen') {
        $report = Get-Content -LiteralPath $OutFile
        $expected = (2 * $GenRadius + 1) * (2 * $GenRadius + 1)
        foreach ($line in "CENTER=$center","ORDERED=$($OrderedFeatures.IsPresent.ToString().ToLowerInvariant())","CHUNKS=$expected","BLOCKS_COUNT=$($expected * 98304)") {
            if ($report -cnotcontains $line) { throw "[$RunLabel] Missing $line" }
        }
    }
    if ($Mode -eq 'chunky-bench') {
        $r = $ChunkyRadius -shr 4
        $expected = (2 * $r + 1) * (2 * $r + 1)
        if (@($logOut -match "\[Chunky\] Task finished for world\. Processed: $expected chunks \(100\.00%\)").Count -ne 1) {
            throw "Missing Chunky completion for $expected chunks"
        }
        $bundle = Join-Path $Workspace 'run_tp_chunky_stock/bundler'
        $cp = "$bundle/versions/*$([IO.Path]::PathSeparator)$bundle/libraries/*"
        & $javaExe -Xmx768M -cp $cp "$PSScriptRoot/tools/VerifyPregen.java" "$runDir/world/dimensions/minecraft/overworld/region" (-$r) (-$r) $r $r --heights
        if ($LASTEXITCODE) { throw "Incomplete Chunky save for $RunLabel" }
    }
}

function Compare-HashKeys {
    param([string]$Name, [string]$StockFile, [string]$PillowFile, [string[]]$Keys)
    $sMap = @{}
    foreach ($line in Get-Content $StockFile) {
        if ($line -match '^([^=]+)=(.*)$') { $sMap.Add($matches[1], $matches[2]) }
    }
    $pMap = @{}
    foreach ($line in Get-Content $PillowFile) {
        if ($line -match '^([^=]+)=(.*)$') { $pMap.Add($matches[1], $matches[2]) }
    }
    Write-Host "=== [$Name] Head-to-Head Comparison (Stock vs PillowMC) ==="
    if ($sMap.ContainsKey("GEN_CPS")) {
        Write-Host ("  Stock  GEN_CPS={0} (GEN_MS={1}, CPU={2}s)" -f $sMap["GEN_CPS"], $sMap["GEN_MS"], $sMap["CPU_SEC"])
        Write-Host ("  Pillow GEN_CPS={0} (GEN_MS={1}, CPU={2}s)" -f $pMap["GEN_CPS"], $pMap["GEN_MS"], $pMap["CPU_SEC"])
    }
    $mismatches = 0
    foreach ($k in $Keys) {
        $sv = $sMap[$k]
        $pv = $pMap[$k]
        if (!$sv -or !$pv) { throw "Missing $k in $Name" }
        if ($sv -ceq $pv) {
            Write-Host ("  [MATCH] {0} = {1}" -f $k, $sv)
        } else {
            Write-Host ("  [DIFF ] {0}: stock={1} vs pillow={2}" -f $k, $sv, $pv)
            $mismatches++
        }
    }
    return $mismatches
}

$differences = 0
foreach ($name in 'VoidGen','TerraformGenerator','Chunky') {
    $label = if ($name -eq 'TerraformGenerator') { 'terraform' } else { $name.ToLowerInvariant() }
    if ($Suite -notin 'all',$label) { continue }
    $pattern = if ($name -eq 'Chunky') { 'Chunky-Bukkit*.jar' } else { "$name*.jar" }
    $jars = @(Get-ChildItem $thirdPartyDir -File -Filter $pattern)
    if ($jars.Count -ne 1) { throw "Expected exactly one $pattern in $thirdPartyDir" }
    $options = @{ ExtraPluginJar = $jars[0].FullName; PluginSha512 = $pins.$name.sha512 }
    if ($name -eq 'Chunky') {
        $options.Mode = 'chunky-bench'
        $options.ExtraProps = @("-Dbench.chunkyRadius=$ChunkyRadius")
        $keys = 'PLUGIN','CHUNKY_RADIUS_BLOCKS','CHUNKY_CHUNKS'
    } else {
        $options.Mode = 'third-party-gen'
        $options.ExtraProps = @("-Dbench.genPlugin=$name", "-Dbench.genRadius=$GenRadius")
        if ($OrderedFeatures) { $options.ExtraProps += @('-Dbench.orderedFeatures=true','-Dpillowmc.serialFeatures=true') }
        $keys = 'PLUGIN','GENERATOR','CHUNKS','BLOCKS_COUNT','CENTER','ORDERED'
    }
    $stockFile = Join-Path $resultsDir "tp_$($label)_stock.txt"
    $pillowFile = Join-Path $resultsDir "tp_$($label)_pillow.txt"
    Invoke-PluginRun @options -RunLabel "$($label)_stock" -ServerJar $stockPath -OutFile $stockFile
    Invoke-PluginRun @options -RunLabel "$($label)_pillow" -ServerJar $pillowPath -OutFile $pillowFile
    $differences += Compare-HashKeys $name $stockFile $pillowFile $keys
    $hashes = 'BLOCKS','BIOMES','HEIGHTMAPS','LIGHT','BLOCKENTITIES','STRUCTURES','PACKETS','MASTER'
    $differences += Compare-HashKeys "$name region" "$stockFile.detail.txt" "$pillowFile.detail.txt" $hashes
}
Write-Host "Third-party plugin suite $Suite recorded $differences differences"
if ($differences) { throw 'Third-party plugin parity mismatch' }
