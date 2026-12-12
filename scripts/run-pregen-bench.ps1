param(
    [Parameter(Mandatory=$true)][string]$ServerJar,
    [ValidateRange(0, 100000)][int]$WarmupBlocks = 512,
    [ValidateRange(0, 100000)][int]$RadiusBlocks = 1024,
    [int]$CenterX = 1000000,
    [int]$CenterZ = 1000000,
    [long]$Seed = 114862964781274189,
    [ValidateRange(1, 1024)][int]$HeapGB = 6,
    [ValidateRange(-1, 9)][int]$DeflateLevel = -1,
    [switch]$Scalar
)

$ErrorActionPreference = 'Stop'
$root = (Resolve-Path "$PSScriptRoot\..").Path
$jdk = (Get-ChildItem "$root\.tools\jdk25" -Directory | Select-Object -First 1).FullName
if (-not $jdk) { throw "JDK 25 not found in $root/.tools/jdk25" }
$java = Join-Path $jdk 'bin/java'
if ($env:OS -eq 'Windows_NT') { $java += '.exe' }
$jar = (Resolve-Path -LiteralPath $ServerJar).Path
$work = Join-Path $root "benchmarks/run_pregen_$([guid]::NewGuid().ToString('N'))"
$minX = ($CenterX - [long]$RadiusBlocks) -shr 4
$minZ = ($CenterZ - [long]$RadiusBlocks) -shr 4
$maxX = ($CenterX + [long]$RadiusBlocks) -shr 4
$maxZ = ($CenterZ + [long]$RadiusBlocks) -shr 4
$expected = ($maxX - $minX + 1) * ($maxZ - $minZ + 1)
$distance = [math]::Max([math]::Abs([long]$CenterX), [math]::Abs([long]$CenterZ))
if ($distance -le $WarmupBlocks + $RadiusBlocks + 512 -or $distance + $RadiusBlocks -ge 30000000) {
    throw 'Choose a measured center away from warmup and inside world bounds.'
}

# One fresh server per pass. Keep the world for independent reload checks.
New-Item -ItemType Directory -Path $work | Out-Null
Write-Host "Benchmark directory: $work"
Set-Content "$work\eula.txt" 'eula=true' -Encoding ASCII
@"
level-seed=$Seed
server-ip=127.0.0.1
server-port=0
online-mode=false
allow-nether=false
view-distance=6
simulation-distance=6
max-tick-time=-1
sync-chunk-writes=false
region-file-compression=deflate
"@ | Set-Content "$work\server.properties" -Encoding ASCII
Set-Content "$work\bukkit.yml" "settings:`n  allow-end: false`n  warn-on-overload: false" -Encoding ASCII
Set-Content "$work\spigot.yml" "settings:`n  timeout-time: 300`n  restart-on-crash: false" -Encoding ASCII

$process = New-Object System.Diagnostics.Process
$info = $process.StartInfo
$info.FileName = $java
$info.WorkingDirectory = $work
$info.UseShellExecute = $false
$info.CreateNoWindow = $true
$info.RedirectStandardInput = $true
$info.RedirectStandardOutput = $true
$vector = if ($Scalar) { '' } else { '--add-modules=jdk.incubator.vector' }
$info.Arguments = "-Xms$($HeapGB)G -Xmx$($HeapGB)G -XX:+UseCompactObjectHeaders $vector -Dpillowmc.deflateLevel=$DeflateLevel -jar `"$jar`" --nogui"
if (!$process.Start()) { throw 'Failed to launch server' }

$remaining = $null
try {
    $state = 'starting'
    while ($true) {
        $read = $process.StandardOutput.ReadLineAsync()
        if (!$read.Wait(300000)) { throw "Server timed out while $state" }
        $line = $read.Result
        if ($null -eq $line) { throw "Server exited while $state" }
        if ($line -match '\[PillowMC\]') { Write-Host $line }
        if ($line -match '/ERROR\]|/SEVERE\]|Pregen .* failed|Pregen tile .* error|Unknown command') { throw $line }
        if ($state -eq 'starting' -and $line -match 'Done \(') {
            if ($WarmupBlocks -gt 0) {
                $state = 'warming up'
                $process.StandardInput.WriteLine("pillow pregen 0 0 $WarmupBlocks")
                continue
            }
        } elseif ($line -match '\[PillowMC\] Pregen world done: (\d+) chunks') {
            if ($state -eq 'measuring') {
                $timer.Stop()
                $cpu = ($process.TotalProcessorTime - $before).TotalSeconds
                if ([long]$Matches[1] -ne $expected) { throw "Expected $expected chunks" }
                break
            }
        } else {
            continue
        }
        $state = 'measuring'
        $before = $process.TotalProcessorTime
        $timer = [Diagnostics.Stopwatch]::StartNew()
        $process.StandardInput.WriteLine("pillow pregen $CenterX $CenterZ $RadiusBlocks")
    }

    # Check files before stop, so shutdown cannot hide an incomplete flush.
    $region = Join-Path $work 'world/dimensions/minecraft/overworld/region'
    $cp = "$work/bundler/versions/*", "$work/bundler/libraries/*" -join [IO.Path]::PathSeparator
    $verifier = Join-Path $PSScriptRoot 'tools/VerifyPregen.java'
    & $java -Xmx512M -cp $cp $verifier $region $minX $minZ $maxX $maxZ
    if ($LASTEXITCODE) { throw 'Saved chunk verification failed' }
    $process.StandardInput.WriteLine('stop')
    $remaining = $process.StandardOutput.ReadToEndAsync()
    if (!$process.WaitForExit(120000) -or $process.ExitCode -ne 0 -or $remaining.Result -match '/ERROR\]|/SEVERE\]') {
        throw "Server shutdown failed. See $work\logs\latest.log"
    }
    $seconds = $timer.Elapsed.TotalSeconds
    [pscustomobject]@{
        chunks = $expected
        wall_s = [math]::Round($seconds, 3)
        cps = [math]::Round($expected / $seconds, 2)
        process_cpu_s = [math]::Round($cpu, 2)
        cpu_ms_per_chunk = [math]::Round(1000 * $cpu / $expected, 2)
        server = $jar
        workdir = $work
    }
} finally {
    if (!$process.HasExited) {
        if (!$remaining) {
            $process.StandardInput.WriteLine('stop')
            $remaining = $process.StandardOutput.ReadToEndAsync()
        }
        if (!$process.WaitForExit(30000)) { $process.Kill() }
    }
    $process.Dispose()
}
