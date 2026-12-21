<#
.SYNOPSIS
    PillowMC Java 25 Ahead-of-Time (AOT) Cache Helper for Windows (PowerShell 5.1+ / 7+).

.DESCRIPTION
    Records a clean training run on a disposable loopback-only world, assembles a
    JDK 25 AOT cache (.aot), verifies that HotSpot loads AOT-linked classes in
    strict mode, cleans up all temporary files, and prints the launch command.

    Note: JDK 25 AOT is mutually exclusive with --add-modules=jdk.incubator.vector
    because HotSpot excludes incubator modules from boot-layer archiving.

.EXAMPLE
    .\scripts\pillow-aot.ps1 -Jar .\pillowmc-26.4.1.jar -AcceptEula
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [string]$Jar,

    [switch]$AcceptEula,

    [string]$Out = "",
    [string]$Heap = "3G",
    [string]$JavaBin = "java",
    [string]$Libdeflate = "",
    [switch]$NoPregen,
    [switch]$Force,
    [switch]$KeepTemp
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

if (-not $AcceptEula) {
    throw "Pass -AcceptEula to confirm acceptance of the Minecraft EULA (https://www.minecraft.net/eula)."
}

$JarPath = (Resolve-Path -LiteralPath $Jar).Path
if (-not (Test-Path -LiteralPath $JarPath -PathType Leaf)) {
    throw "JAR not found: $Jar"
}

if ([string]::IsNullOrWhiteSpace($Out)) {
    $OutPath = Join-Path (Split-Path -Parent $JarPath) "pillow.aot"
} else {
    $OutPath = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($Out)
    $OutDir = Split-Path -Parent $OutPath
    if (-not [string]::IsNullOrWhiteSpace($OutDir) -and -not (Test-Path -LiteralPath $OutDir)) {
        New-Item -ItemType Directory -Path $OutDir -Force | Out-Null
    }
}

if ((Test-Path -LiteralPath $OutPath) -and -not $Force) {
    throw "Output file already exists: $OutPath (pass -Force to replace)"
}

# Verify Java 25+
$javaCmd = Get-Command $JavaBin -ErrorAction Stop
$javaExe = $javaCmd.Source
$verPsi = New-Object System.Diagnostics.ProcessStartInfo
$verPsi.FileName = $javaExe
$verPsi.Arguments = "-version"
$verPsi.RedirectStandardError = $true
$verPsi.RedirectStandardOutput = $true
$verPsi.UseShellExecute = $false
$verProc = [System.Diagnostics.Process]::Start($verPsi)
$verText = $verProc.StandardError.ReadToEnd() + $verProc.StandardOutput.ReadToEnd()
$verProc.WaitForExit()
if ($verText -notmatch 'version "(\d+)') {
    throw "Unable to detect Java version from: $verText"
}
$javaMajor = [int]$Matches[1]
if ($javaMajor -lt 25) {
    throw "JDK 25 or newer is required for -XX:AOTCache (detected Java $javaMajor)."
}

$commonJvm = New-Object System.Collections.Generic.List[string]
$commonJvm.Add("-XX:+UseCompactObjectHeaders")
$libPath = ""
if (-not [string]::IsNullOrWhiteSpace($Libdeflate)) {
    $libPath = (Resolve-Path -LiteralPath $Libdeflate).Path
    if (-not (Test-Path -LiteralPath $libPath -PathType Leaf)) {
        throw "libdeflate library not found: $Libdeflate"
    }
    $commonJvm.Add("--enable-native-access=ALL-UNNAMED")
    $commonJvm.Add("-Dpillowmc.libdeflate=$libPath")
}

function Format-Arg([string]$s) {
    if ($s -match '[\s"]') {
        return '"' + ($s -replace '"', '\"') + '"'
    }
    return $s
}

$outParent = Split-Path -Parent $OutPath
$tmpDir = Join-Path $outParent (".pillow-aot-" + [Guid]::NewGuid().ToString("N").Substring(0, 8))
$trainDir = Join-Path $tmpDir "train"
New-Item -ItemType Directory -Path $trainDir -Force | Out-Null

$proc = $null
try {
    Set-Content -LiteralPath (Join-Path $trainDir "eula.txt") -Value "eula=true" -Encoding ASCII
    @"
server-ip=127.0.0.1
server-port=0
online-mode=false
enable-query=false
enable-rcon=false
level-seed=424242
motd=PillowMC AOT Training
view-distance=6
simulation-distance=6
spawn-protection=0
pause-when-empty-seconds=0
"@ | Set-Content -LiteralPath (Join-Path $trainDir "server.properties") -Encoding ASCII

    $aotConf = Join-Path $tmpDir "training.aotconfig"
    $tmpCache = Join-Path $tmpDir "pillow.aot"
    $trainLog = Join-Path $tmpDir "train.log"
    $createLog = Join-Path $tmpDir "create.log"

    Write-Host "[1/3] Recording JDK $javaMajor AOT training run..."
    $trainArgs = New-Object System.Collections.Generic.List[string]
    foreach ($a in $commonJvm) { $trainArgs.Add($a) }
    $trainArgs.Add("-Xms512M")
    $trainArgs.Add("-Xmx$Heap")
    $trainArgs.Add("-XX:AOTMode=record")
    $trainArgs.Add("-XX:AOTConfiguration=$aotConf")
    $trainArgs.Add("-jar")
    $trainArgs.Add($JarPath)
    $trainArgs.Add("--nogui")

    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = $javaExe
    $psi.Arguments = (($trainArgs | ForEach-Object { Format-Arg $_ }) -join " ")
    $psi.WorkingDirectory = $trainDir
    $psi.UseShellExecute = $false
    $psi.RedirectStandardInput = $true
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true

    $proc = [System.Diagnostics.Process]::Start($psi)
    $outTask = $proc.StandardOutput.ReadLineAsync()
    $errTask = $proc.StandardError.ReadLineAsync()

    $logBuf = New-Object System.Text.StringBuilder
    $ready = $false
    $pregenSent = $false
    $pregenDone = [bool]$NoPregen
    $deadline = [DateTime]::UtcNow.AddSeconds(180)
    $pregenDeadline = [DateTime]::UtcNow.AddSeconds(270)

    while (-not $proc.HasExited -or ($null -ne $outTask) -or ($null -ne $errTask)) {
        $progressed = $false
        while ($null -ne $outTask -and $outTask.IsCompleted) {
            $progressed = $true
            $line = $outTask.GetAwaiter().GetResult()
            if ($null -eq $line) {
                $outTask = $null
                break
            }
            $outTask = $proc.StandardOutput.ReadLineAsync()
            [void]$logBuf.AppendLine($line)
            if (-not $ready -and $line -match 'Done \([0-9.]+s\)!') {
                $ready = $true
                if (-not $pregenDone) {
                    $proc.StandardInput.WriteLine("pillow pregen 0 0 96 world")
                    $proc.StandardInput.Flush()
                    $pregenSent = $true
                    $pregenDeadline = [DateTime]::UtcNow.AddSeconds(90)
                } else {
                    $proc.StandardInput.WriteLine("stop")
                    $proc.StandardInput.Flush()
                }
            } elseif ($pregenSent -and -not $pregenDone -and $line -match 'Pregen .* done:|chunks/s\)|Pregen .* failed|must be integers|Unknown world|Usage: /pillow pregen|Unknown command') {
                $pregenDone = $true
                $proc.StandardInput.WriteLine("stop")
                $proc.StandardInput.Flush()
            }
        }
        while ($null -ne $errTask -and $errTask.IsCompleted) {
            $progressed = $true
            $eline = $errTask.GetAwaiter().GetResult()
            if ($null -eq $eline) {
                $errTask = $null
                break
            }
            $errTask = $proc.StandardError.ReadLineAsync()
            [void]$logBuf.AppendLine($eline)
        }
        if (-not $proc.HasExited) {
            if (-not $ready -and [DateTime]::UtcNow -gt $deadline) {
                try { $proc.Kill() } catch {}
                Set-Content -LiteralPath $trainLog -Value $logBuf.ToString() -Encoding UTF8
                throw "Training server timed out waiting for startup. Inspect $trainLog"
            }
            if ($pregenSent -and -not $pregenDone -and [DateTime]::UtcNow -gt $pregenDeadline) {
                $proc.StandardInput.WriteLine("pillow pregen cancel")
                $proc.StandardInput.WriteLine("stop")
                $proc.StandardInput.Flush()
                $pregenDone = $true
            }
        }
        if (-not $progressed) {
            Start-Sleep -Milliseconds 50
        }
    }
    $proc.WaitForExit()
    Set-Content -LiteralPath $trainLog -Value $logBuf.ToString() -Encoding UTF8

    if (-not $ready -or $proc.ExitCode -ne 0 -or -not (Test-Path -LiteralPath $aotConf)) {
        throw "Training run failed (ready=$ready, exit=$($proc.ExitCode)). Tail of log:`n$($logBuf.ToString().Substring([Math]::Max(0, $logBuf.Length - 1500)))"
    }

    Write-Host "[2/3] Assembling AOT cache..."
    $createArgs = New-Object System.Collections.Generic.List[string]
    foreach ($a in $commonJvm) { $createArgs.Add($a) }
    $createArgs.Add("-Xms512M")
    $createArgs.Add("-Xmx$Heap")
    $createArgs.Add("-XX:AOTMode=create")
    $createArgs.Add("-XX:AOTConfiguration=$aotConf")
    $createArgs.Add("-XX:AOTCache=$tmpCache")
    $createArgs.Add("-Xlog:aot=info")
    $createArgs.Add("-jar")
    $createArgs.Add($JarPath)
    $createArgs.Add("--nogui")

    $cPsi = New-Object System.Diagnostics.ProcessStartInfo
    $cPsi.FileName = $javaExe
    $cPsi.Arguments = (($createArgs | ForEach-Object { Format-Arg $_ }) -join " ")
    $cPsi.WorkingDirectory = $trainDir
    $cPsi.UseShellExecute = $false
    $cPsi.RedirectStandardOutput = $true
    $cPsi.RedirectStandardError = $true
    $cProc = [System.Diagnostics.Process]::Start($cPsi)
    $cOutTask = $cProc.StandardOutput.ReadToEndAsync()
    $cErrTask = $cProc.StandardError.ReadToEndAsync()
    $cProc.WaitForExit()
    $cText = $cOutTask.Result + "`n" + $cErrTask.Result
    Set-Content -LiteralPath $createLog -Value $cText -Encoding UTF8

    if ($cProc.ExitCode -ne 0 -or -not (Test-Path -LiteralPath $tmpCache)) {
        throw "AOT assembly failed (exit=$($cProc.ExitCode)). Output:`n$cText"
    }

    $linked = if ($cText -match 'aot-linked =\s*(\d+)') { [int]$Matches[1] } else { 0 }
    $profiles = if ($cText -match 'MethodTrainingData\s*=\s*(\d+)') { [int]$Matches[1] } else { 0 }
    if ($linked -le 0) {
        throw "AOT cache contains zero linked classes. Output:`n$cText"
    }

    Write-Host "[3/3] Verifying strict AOT load..."
    $vArgs = New-Object System.Collections.Generic.List[string]
    foreach ($a in $commonJvm) { $vArgs.Add($a) }
    $vArgs.Add("-Xms512M")
    $vArgs.Add("-Xmx$Heap")
    $vArgs.Add("-DbundlerMainClass=")
    $vArgs.Add("-XX:AOTMode=on")
    $vArgs.Add("-XX:AOTCache=$tmpCache")
    $vArgs.Add("-Xlog:aot=info")
    $vArgs.Add("-jar")
    $vArgs.Add($JarPath)
    $vArgs.Add("--nogui")

    $vPsi = New-Object System.Diagnostics.ProcessStartInfo
    $vPsi.FileName = $javaExe
    $vPsi.Arguments = (($vArgs | ForEach-Object { Format-Arg $_ }) -join " ")
    $vPsi.WorkingDirectory = $trainDir
    $vPsi.UseShellExecute = $false
    $vPsi.RedirectStandardOutput = $true
    $vPsi.RedirectStandardError = $true
    $vProc = [System.Diagnostics.Process]::Start($vPsi)
    $vOutTask = $vProc.StandardOutput.ReadToEndAsync()
    $vErrTask = $vProc.StandardError.ReadToEndAsync()
    $vProc.WaitForExit()
    $vText = $vOutTask.Result + "`n" + $vErrTask.Result

    if ($vProc.ExitCode -ne 0 -or $vText -notmatch 'Using AOT-linked classes: true') {
        throw "Strict AOT verification failed (exit=$($vProc.ExitCode)). Output:`n$vText"
    }

    Move-Item -LiteralPath $tmpCache -Destination $OutPath -Force
    $sizeMiB = [Math]::Round((Get-Item -LiteralPath $OutPath).Length / 1MB, 1)

    Write-Host ""
    Write-Host "PillowMC AOT cache ready!"
    Write-Host "  Cache file:      $OutPath ($sizeMiB MiB)"
    Write-Host "  Linked classes:  $linked"
    Write-Host "  Method profiles: $profiles"
    Write-Host ""
    Write-Host "Launch PillowMC with:"
    $cmdLine = @("java") + $commonJvm + @("-Xms512M", "-Xmx$Heap", "-XX:AOTCache=$OutPath", "-jar", $JarPath, "--nogui")
    Write-Host ("  " + (($cmdLine | ForEach-Object { Format-Arg $_ }) -join " "))
    Write-Host ""
    Write-Host "Note: Do NOT combine -XX:AOTCache with --add-modules=jdk.incubator.vector on JDK 25."
} finally {
    if ($null -ne $proc -and -not $proc.HasExited) {
        try { $proc.Kill() } catch {}
        try { $proc.WaitForExit(5000) | Out-Null } catch {}
    }
    if (-not $KeepTemp -and (Test-Path -LiteralPath $tmpDir)) {
        Remove-Item -LiteralPath $tmpDir -Recurse -Force -ErrorAction SilentlyContinue
    }
}
