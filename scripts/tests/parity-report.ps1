function Assert-Report([string]$Mode, [string]$Path, [int]$Radius = 4, [Nullable[int]]$Center = $null) {
    $lines = @(Get-Content -LiteralPath $Path)
    $expected = (2 * $Radius + 1) * (2 * $Radius + 1)
    $required = @()
    switch ($Mode) {
        'terrain-parity' {
            $required = @("CHUNKS=$expected")
            $fields = 'BLOCKS','BIOMES','HEIGHTMAPS'
        }
        'wg-parity-exact' {
            $fields = 'BLOCKS','BIOMES','HEIGHTMAPS','LIGHT','BLOCKENTITIES','STRUCTURES','PACKETS','MASTER'
            $chunks = @($lines -cmatch '^-?\d+,-?\d+=[a-f0-9]{64} blk=[a-f0-9]{12} lgt=[a-f0-9]{12}$')
            $coords = @($chunks | ForEach-Object { $_.Split('=')[0] } | Sort-Object -Unique)
            if ($chunks.Count -ne $expected -or $coords.Count -ne $expected) {
                throw "Expected $expected distinct chunk digests in $Path, got $($coords.Count)"
            }
            if ($null -ne $Center) {
                foreach ($pair in $coords) {
                    $x, $z = $pair.Split(',')
                    if ([Math]::Abs([long]$x - $Center) -gt $Radius -or [Math]::Abs([long]$z - $Center) -gt $Radius) {
                        throw "Chunk $pair outside expected square in $Path"
                    }
                }
            }
        }
        'light-parity' {
            $fields = foreach ($scene in 'COMPLEX','VANILLA','DYNAMIC') {
                foreach ($kind in 'BLOCKS','LIGHT','PACKETS') { $scene + '_' + $kind }
            }
        }
        'plugin-compat' {
            $fields = 'HYBRID_BLOCKS','HYBRID_LIGHT','HYBRID_MASTER','HYBRID_GOLD','CUSTOM_BLOCKS','CUSTOM_BIOMES','CUSTOM_LIGHT','CUSTOM_MASTER'
            $required = "HYBRID_MARKERS=$expected/$expected","CUSTOM_MARKERS=$expected/$expected",
                'EVENTS_LOAD=164 NEW=164 POPULATE=164','POPULATOR_CALLS_HYBRID=130 CUSTOM=130'
        }
        default { throw "Unknown parity mode $Mode" }
    }
    foreach ($field in $fields) {
        $matchesForKey = @($lines -cmatch "^$field=")
        if ($matchesForKey.Count -ne 1 -or $matchesForKey[0] -cnotmatch "^$field=[a-f0-9]{64}$") {
            throw "Expected a single $field hash in $Path"
        }
    }
    foreach ($value in $required) {
        $prefix = $value.Split('=')[0] + '='
        $entries = @($lines | Where-Object { $_.StartsWith($prefix) })
        if ($entries.Count -ne 1 -or $entries[0] -cne $value) { throw "Expected $value in $Path" }
    }
}
