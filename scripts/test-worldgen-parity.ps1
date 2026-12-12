param(
    [Parameter(Mandatory=$true)][string]$StockJar,
    [Parameter(Mandatory=$true)][string]$ServerJar,
    [string]$Seed = '114862964781274189',
    [ValidateSet('all','terrain','lighting','plugins')][string]$Suite = 'all',
    [ValidatePattern('^[A-Za-z0-9_.-]+$')][string]$Label = 'parity',
    [string]$Workspace = (Join-Path $PSScriptRoot '..\benchmarks'),
    [string]$PluginJar,
    [int]$HeapGB = 4,
    [switch]$TestAot
)

$ErrorActionPreference = 'Stop'
$results = Join-Path $Workspace 'results'
$settings = @{ Workspace = $Workspace; PluginJar = $PluginJar; HeapGB = $HeapGB }
$runner = Join-Path $PSScriptRoot 'run-worldgen-bench.ps1'

. (Join-Path $PSScriptRoot 'tests/parity-report.ps1')

if ($TestAot) {
    # Use a fresh cache. HotSpot can exit successfully even when the assembly JVM fails.
    $archive = Join-Path (Resolve-Path -LiteralPath $Workspace).Path "$Label-$(New-Guid).aot"
    & $runner @settings -Label "${Label}_train" -ServerJar $ServerJar -Mode terrain-parity -Radius 2 `
        -Seed 42 -Threads 1 -Runs 1 -ExtraJvmArgs @("-XX:AOTCacheOutput=$archive") | Out-Host
    if (!(Test-Path -LiteralPath $archive -PathType Leaf) -or !(Get-Item -LiteralPath $archive).Length) {
        throw "Training failed to produce an AOT cache in $Workspace"
    }
}

function Get-BulkResult([string]$Path) {
    Assert-Report 'plugin-compat' $Path
    $lines = @(Get-Content -LiteralPath $Path)
    $trace = @(Get-Content -LiteralPath "$Path.decoration_order.txt")
    if ($trace.Count -ne 121 -or ($trace | Sort-Object -Unique).Count -ne 121) {
        throw "Expected 121 distinct radius-5 decoration coordinates in $Path"
    }
    $hybridHashes = '^HYBRID_(BLOCKS|LIGHT|MASTER)='
    return @{
        Fixed = @($lines -cnotmatch $hybridHashes)
        Hashes = @($lines -cmatch $hybridHashes)
        Trace = $trace
    }
}

function Get-ChangedHashes($Before, $After) {
    foreach ($line in $Before.Hashes) {
        if ($After.Hashes -cnotcontains $line) { $line.Split('=')[0] }
    }
}

function Assert-EqualResults([string]$Case, [string[]]$Reference, [string[]]$Candidate) {
    if (!$Reference.Count -or !$Candidate.Count) { throw "Empty parity data in $Case" }
    $diff = Compare-Object $Reference $Candidate -SyncWindow 0 -CaseSensitive
    if ($diff) {
        $diff | Select-Object -First 12 | Format-Table -Wrap | Out-Host
        throw "Parity failure in $Case"
    }
}

function Invoke-ParityPair([string]$Mode, [string]$Case, [string[]]$Options, [int]$Radius = 4, [string]$WorldSeed = $Seed) {
    $prefix = $Mode.Replace('plugin-compat', 'plugin_compat')
    $paths = @{}
    foreach ($side in 'stock','pillow') {
        $tag = "${Label}_${Case}_$side"
        $jar = if ($side -eq 'stock') { $StockJar } else { $ServerJar }
        $workers = if ($side -eq 'stock' -or $Case -in 'fresh','sequential','scalar','aot_alt') { 1 } else { 0 }
        $flags = $Options
        if ($TestAot -and $side -eq 'pillow') {
            $flags = $Options + @('-XX:AOTMode=on', "-XX:AOTCache=$archive", '-Xlog:aot=info:file=aot.log')
        }
        & $runner @settings -Label $tag -ServerJar $jar -Mode $Mode -Radius $Radius -Seed $WorldSeed -Threads $workers -Runs 1 -ExtraJvmArgs $flags | Out-Host
        if ($TestAot -and $side -eq 'pillow') {
            $log = Join-Path $Workspace "run_wg_$tag/aot.log"
            if (!(Select-String -LiteralPath $log -SimpleMatch 'Using AOT-linked classes: true' -Quiet)) {
                throw "HotSpot did not use linked classes for $tag"
            }
        }
        $paths[$side] = Join-Path $results "${prefix}_$tag.txt"
        Assert-Report $Mode $paths[$side] $Radius
    }

    if ($Case -eq 'bulk') { return $paths }
    $stock = @(Get-Content -LiteralPath $paths.stock)
    $pillow = @(Get-Content -LiteralPath $paths.pillow)
    if ($Mode -eq 'light-parity') {
        foreach ($scene in 'complex','vanilla','dynamic') {
            $detail = ".light_$($scene)_detail.txt"
            Assert-Report 'wg-parity-exact' ($paths.stock + $detail) $Radius
            Assert-Report 'wg-parity-exact' ($paths.pillow + $detail) $Radius
            Assert-EqualResults "$Case $scene" @(Get-Content -LiteralPath ($paths.stock + $detail)) @(Get-Content -LiteralPath ($paths.pillow + $detail))
        }
        foreach ($kind in 'BLOCKS','LIGHT','PACKETS') {
            if (($stock -cmatch "^DYNAMIC_$kind=")[0].Split('=')[1] -eq ($stock -cmatch "^VANILLA_$kind=")[0].Split('=')[1]) {
                throw "Dynamic lighting scene did not change $kind"
            }
        }
    }
    Assert-EqualResults $Case $stock $pillow
    if ($Mode -eq 'plugin-compat') {
        foreach ($world in 'hybrid','custom') {
            $detail = ".compat_${world}_parity.txt"
            $reference = @(Get-Content -LiteralPath ($paths.stock + $detail))
            $candidate = @(Get-Content -LiteralPath ($paths.pillow + $detail))
            Assert-Report 'wg-parity-exact' ($paths.stock + $detail)
            Assert-Report 'wg-parity-exact' ($paths.pillow + $detail)
            Assert-EqualResults "$Case $world" $reference $candidate
        }
    }
    Write-Host "Passed $Case"
    return $paths
}

if ($Suite -in 'all','terrain') {
    if ($TestAot) {
        $null = Invoke-ParityPair 'terrain-parity' 'aot' @() 10
        $null = Invoke-ParityPair 'terrain-parity' 'aot_alt' @() 10 '-4242424242424242'
    } else {
        $null = Invoke-ParityPair 'terrain-parity' 'vector' @('--add-modules=jdk.incubator.vector') 10
        $null = Invoke-ParityPair 'terrain-parity' 'scalar' @() 10 '-4242424242424242'
    }
}
if ($Suite -in 'all','lighting') {
    # A single worker can still decorate the nine neighbors of a FULL request in
    # different orders. Request FEATURES explicitly on both servers before FULL.
    $null = Invoke-ParityPair 'wg-parity-exact' 'fresh' @('-Dbench.orderedFeatures=true', '-Dpillowmc.serialFeatures=true')
    $null = Invoke-ParityPair 'light-parity' 'lighting' @()
}
if ($Suite -notin 'all','plugins') { return }
$null = Invoke-ParityPair 'plugin-compat' 'sequential' @('-Dbench.sequentialCompat=true')
$bulk = Invoke-ParityPair 'plugin-compat' 'bulk' @()
$stockBulk = Get-BulkResult $bulk.stock
$pillowBulk = Get-BulkResult $bulk.pillow
Assert-EqualResults 'bulk plugin checks' $stockBulk.Fixed $pillowBulk.Fixed
Write-Host 'Passed bulk plugin markers, callback counts and custom generator checks'
$differences = @(Get-ChangedHashes $stockBulk $pillowBulk)
if ($differences.Count) {
    # Repeat exactly the stock workload before attributing a difference to scheduling.
    $tag = "${Label}_repeat_stock"
    & $runner @settings -Label $tag -ServerJar $StockJar -Mode plugin-compat -Radius 4 -Seed $Seed -Threads 1 -Runs 1 | Out-Host
    $control = Get-BulkResult (Join-Path $results "plugin_compat_$tag.txt")
    Assert-EqualResults 'stock repeat' $stockBulk.Fixed $control.Fixed
    $variable = @(Get-ChangedHashes $stockBulk $control)
    Write-Host "Unrestricted bulk differences in $($differences -join ', ')."
    if ($variable.Count) { Write-Host "Repeating stock alone changed $($variable -join ', ')." }
    $unexplained = @($differences | Where-Object { $_ -notin $variable })
    if ($unexplained.Count) {
        Write-Warning "The stock repeat did not reproduce variation in $($unexplained -join ', '). Investigate the saved traces."
    }
}

# FEATURES order does not constrain when LIGHT and FULL complete. Compare like
# replays on both engines, including a candidate trace that stock did not choose.
foreach ($side in 'stock','pillow') {
    if ($side -eq 'pillow' -and !(Compare-Object $stockBulk.Trace $pillowBulk.Trace -SyncWindow 0)) { continue }
    $case = if ($side -eq 'stock') { 'replay' } else { 'reverse' }
    $order = (Resolve-Path -LiteralPath ($bulk[$side] + '.decoration_order.txt')).Path
    $pair = Invoke-ParityPair 'plugin-compat' $case @("-Dbench.decorationOrder=$order")
    $before = if ($side -eq 'stock') { $stockBulk } else { $pillowBulk }
    $changed = Get-ChangedHashes $before (Get-BulkResult $pair[$side])
    if ($changed) {
        Write-Host "Both servers matched on $side order. Bulk vs replay on $side changed $($changed -join ', ')."
    }
}
