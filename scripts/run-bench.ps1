param(
    [Parameter(Mandatory=$true)][string]$Label,
    [Parameter(Mandatory=$true)][string]$ServerJar,
    [int]$Runs = 3,
    [switch]$RunParity,
    [string[]]$ExtraJvmArgs = @()
)

$ErrorActionPreference = "Stop"
$root = (Get-Location).Path
$jdkHome = (Get-ChildItem "$root\.tools\jdk25" -Directory | Select-Object -First 1).FullName
$javaExe = "$jdkHome\bin\java.exe"
$jarPath = (Resolve-Path $ServerJar).Path
$runDir = "$root\benchmarks\run_$Label"
$resultsDir = "$root\benchmarks\results"
New-Item -ItemType Directory -Force -Path $runDir, "$runDir\plugins", $resultsDir | Out-Null

# Static server configs
Copy-Item "$root\benchmarks\world_gen\eula.txt" "$runDir\eula.txt" -Force
Copy-Item "$root\benchmarks\world_gen\server.properties" "$runDir\server.properties" -Force
Copy-Item "$root\benchmarks\world_gen\bukkit.yml" "$runDir\bukkit.yml" -Force
Copy-Item "$root\benchmarks\plugin\target\chunk-bench-plugin-1.0.0.jar" "$runDir\plugins\ChunkBench.jar" -Force

for ($i = 1; $i -le $Runs; $i++) {
    Write-Host "=== [$Label] Run $i/$Runs ==="
    if (Test-Path "$runDir\world") { Remove-Item -Recurse -Force "$runDir\world" }
    Copy-Item -Recurse "$root\benchmarks\world_template\world" "$runDir\world"

    $outJson = "$resultsDir\${Label}_run${i}.json"
    $argsList = @("-Xms4G", "-Xmx4G") + $ExtraJvmArgs + @(
        "-Dbench.mode=bench",
        "-Dbench.label=${Label}_run${i}",
        "-Dbench.out=$outJson",
        "-jar", $jarPath, "--nogui"
    )
    Push-Location $runDir
    try {
        $prevErr = $ErrorActionPreference
        $ErrorActionPreference = "Continue"
        & $javaExe @argsList 2>&1 | ForEach-Object { $_.ToString() } | Select-String -Pattern "\[ChunkBench\]|Done \(|ERROR|Exception"
        $exitCode = $LASTEXITCODE
        $ErrorActionPreference = $prevErr
        if ($exitCode -ne 0) { throw "Java exited with code $exitCode" }
    } finally {
        Pop-Location
    }
    if (-not (Test-Path $outJson)) {
        throw "Benchmark output missing: $outJson"
    }
}

if ($RunParity) {
    Write-Host "=== [$Label] Parity Verification ==="
    if (Test-Path "$runDir\world") { Remove-Item -Recurse -Force "$runDir\world" }
    Copy-Item -Recurse "$root\benchmarks\world_template\world" "$runDir\world"

    $parityOut = "$resultsDir\${Label}_parity.txt"
    $argsList = @("-Xms4G", "-Xmx4G") + $ExtraJvmArgs + @(
        "-Dbench.mode=parity",
        "-Dbench.parityOut=$parityOut",
        "-jar", $jarPath, "--nogui"
    )
    Push-Location $runDir
    try {
        $prevErr = $ErrorActionPreference
        $ErrorActionPreference = "Continue"
        & $javaExe @argsList 2>&1 | ForEach-Object { $_.ToString() } | Select-String -Pattern "\[ChunkBench\]|Done \(|ERROR|Exception"
        $exitCode = $LASTEXITCODE
        $ErrorActionPreference = $prevErr
        if ($exitCode -ne 0) { throw "Java exited with code $exitCode" }
    } finally {
        Pop-Location
    }
    if (-not (Test-Path $parityOut)) {
        throw "Parity output missing: $parityOut"
    }
}
