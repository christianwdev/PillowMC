param(
    [Parameter(Mandatory=$true)][string]$StockJar,
    [Parameter(Mandatory=$true)][string]$ServerJar,
    [string]$Seed = '114862964781274189',
    [ValidateSet('all','terrain','lighting','plugins')][string]$Suite = 'all',
    [ValidatePattern('^[A-Za-z0-9_.-]+$')][string]$Label = 'parity'
)

$ErrorActionPreference = 'Stop'
$results = Join-Path $PSScriptRoot '..\benchmarks\results'
$runner = Join-Path $PSScriptRoot 'run-worldgen-bench.ps1'

function Get-BulkResult([string]$Path) {
    $lines = @(Get-Content -LiteralPath $Path)
    foreach ($field in 'HYBRID_BLOCKS','HYBRID_LIGHT','HYBRID_MASTER','HYBRID_GOLD','CUSTOM_BLOCKS','CUSTOM_BIOMES','CUSTOM_LIGHT','CUSTOM_MASTER') {
        if (@($lines -cmatch "^${field}=[a-f0-9]{64}$").Count -ne 1) {
            throw "Expected a single $field hash in $Path. Rebuild ChunkBench before running parity checks."
        }
    }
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
        $workers = if ($side -eq 'stock' -or $Case -in 'fresh','sequential','scalar') { 1 } else { 0 }
        & $runner -Label $tag -ServerJar $jar -Mode $Mode -Radius $Radius -Seed $WorldSeed -Threads $workers -Runs 1 -ExtraJvmArgs $Options | Out-Host
        $paths[$side] = Join-Path $results "${prefix}_$tag.txt"
    }

    if ($Case -eq 'bulk') { return $paths }
    $stock = @(Get-Content -LiteralPath $paths.stock)
    $pillow = @(Get-Content -LiteralPath $paths.pillow)
    if ($Mode -eq 'terrain-parity') {
        $expected = (2 * $Radius + 1) * (2 * $Radius + 1)
        if ($stock -notcontains "CHUNKS=$expected") { throw "Expected $expected terrain chunks" }
        foreach ($field in 'BLOCKS','BIOMES','HEIGHTMAPS') {
            if (!($stock -match "^${field}=[a-f0-9]{64}$")) { throw "Missing terrain hash for $field" }
        }
    }
    Assert-EqualResults $Case $stock $pillow
    if ($Mode -eq 'plugin-compat') {
        foreach ($world in 'hybrid','custom') {
            $detail = ".compat_${world}_parity.txt"
            $reference = @(Get-Content -LiteralPath ($paths.stock + $detail))
            $candidate = @(Get-Content -LiteralPath ($paths.pillow + $detail))
            if (@($reference -match ' blk=').Count -ne 81) { throw "Incomplete $world chunk details in $Case" }
            Assert-EqualResults "$Case $world" $reference $candidate
        }
    }
    Write-Host "Passed $Case"
    return $paths
}

if ($Suite -in 'all','terrain') {
    $null = Invoke-ParityPair 'terrain-parity' 'vector' @('--add-modules=jdk.incubator.vector') 10
    $null = Invoke-ParityPair 'terrain-parity' 'scalar' @() 10 '-4242424242424242'
}
if ($Suite -in 'all','lighting') {
    $null = Invoke-ParityPair 'wg-parity-exact' 'fresh' @('-Dpillowmc.serialFeatures=true')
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
    & $runner -Label $tag -ServerJar $StockJar -Mode plugin-compat -Radius 4 -Seed $Seed -Threads 1 -Runs 1 | Out-Host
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
