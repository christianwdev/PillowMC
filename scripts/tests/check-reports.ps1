param([Parameter(Mandatory=$true)][string]$Directory)
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'parity-report.ps1')

$path = Join-Path $Directory 'fixture.txt'
function Test-InvalidReport([string[]]$Lines, [string]$Reason) {
    Set-Content -LiteralPath $path -Value $Lines
    try { Assert-Report 'wg-parity-exact' $path 1 -Center 0 }
    catch {
        if ($_.Exception.Message -notmatch $Reason) { throw }
        Write-Host "Rejected malformed report ($Reason)"
        return
    }
    throw "Invalid report accepted ($Reason)"
}

$digest = 'a' * 64
$rows = @(foreach ($x in -1..1) {
    foreach ($z in -1..1) { "$x,$z=$digest blk=abcdef123456 lgt=012345abcdef" }
})
$fields = @(foreach ($name in 'BLOCKS','BIOMES','HEIGHTMAPS','LIGHT','BLOCKENTITIES','STRUCTURES','PACKETS','MASTER') {
    "$name=$digest"
})
$valid = $rows + $fields
Set-Content -LiteralPath $path -Value $valid
Assert-Report 'wg-parity-exact' $path 1 -Center 0
Test-InvalidReport ($valid -notmatch '^PACKETS=') 'single PACKETS'
Test-InvalidReport ($valid + "LIGHT=$digest") 'single LIGHT'
Test-InvalidReport ($valid -replace '^MASTER=.*','MASTER=invalid') 'single MASTER'
Test-InvalidReport ($rows[1..8] + $fields) '9 distinct chunk'
Test-InvalidReport ($rows[1..8] + $rows[1] + $fields) '9 distinct chunk'
Test-InvalidReport ($valid -replace '^-1,-1=', '2,2=') 'outside expected square'
Write-Host 'Verified complete input and rejected six corrupt reports'
