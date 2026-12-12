param(
    [string]$StockJar = ".\buildtools\spigot-26.3.jar",
    [string]$PillowJar = ".\buildtools\Spigot\Spigot-Server\target\spigot-26.3-R0.1-SNAPSHOT-bootstrap.jar",
    [string]$PluginDir = ".\benchmarks\third_party_plugins",
    [string]$PluginJar,
    [string]$Workspace = (Join-Path $PSScriptRoot '..\benchmarks'),
    [ValidateSet('all','voidgen','terraform','chunky')][string]$Suite = 'all',
    [ValidateRange(0, 128)][int]$GenRadius = 4,
    [ValidateScript({ $_ -ge 64 -and $_ % 16 -eq 0 })][int]$ChunkyRadius = 256,
    [string]$Seed = "114862964781274189",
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
$thirdPartyDir = (Resolve-Path $PluginDir).Path
$Workspace = (Resolve-Path -LiteralPath $Workspace).Path
$resultsDir = "$Workspace\results"
. (Join-Path $PSScriptRoot 'tests/parity-report.ps1')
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
    $runDir = "$Workspace\run_tp_$RunLabel"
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
    Assert-Report 'wg-parity-exact' "$OutFile.detail.txt" $radius
    if ($Mode -eq 'chunky-bench') {
        $r = $ChunkyRadius -shr 4
        $expected = (2 * $r + 1) * (2 * $r + 1)
        if (@($logOut -match "\[Chunky\] Task finished for world\. Processed: $expected chunks \(100\.00%\)").Count -ne 1) {
            throw "Missing Chunky completion for $expected chunks"
        }
        $bundle = "$Workspace\run_tp_chunky_stock\bundler"
        & $javaExe -Xmx768M -cp "$bundle\versions\*;$bundle\libraries\*" "$PSScriptRoot\tools\VerifyPregen.java" "$runDir\world\dimensions\minecraft\overworld\region" (-$r) (-$r) $r $r --heights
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
    $options = @{ ExtraPluginJar = $jars[0].FullName }
    if ($name -eq 'Chunky') {
        $options.Mode = 'chunky-bench'
        $options.ExtraProps = @("-Dbench.chunkyRadius=$ChunkyRadius")
        $keys = 'PLUGIN','CHUNKY_RADIUS_BLOCKS','CHUNKY_CHUNKS'
    } else {
        $options.Mode = 'third-party-gen'
        $options.ExtraProps = @("-Dbench.genPlugin=$name", "-Dbench.genRadius=$GenRadius")
        $keys = 'PLUGIN','GENERATOR','CHUNKS','BLOCKS_COUNT'
    }
    $stockFile = "$resultsDir\tp_$($label)_stock.txt"
    $pillowFile = "$resultsDir\tp_$($label)_pillow.txt"
    Invoke-PluginRun @options -RunLabel "$($label)_stock" -ServerJar $stockPath -OutFile $stockFile
    Invoke-PluginRun @options -RunLabel "$($label)_pillow" -ServerJar $pillowPath -OutFile $pillowFile
    $differences += Compare-HashKeys $name $stockFile $pillowFile $keys
    $hashes = 'BLOCKS','BIOMES','HEIGHTMAPS','LIGHT','BLOCKENTITIES','STRUCTURES','PACKETS','MASTER'
    $differences += Compare-HashKeys "$name region" "$stockFile.detail.txt" "$pillowFile.detail.txt" $hashes
}
Write-Host "Third-party plugin suite $Suite recorded $differences differences"
if ($differences) { throw 'Third-party plugin parity mismatch' }
