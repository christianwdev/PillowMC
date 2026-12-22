param(
    [string]$Zig = "$PSScriptRoot\..\..\.tools\zig\zig.exe",
    [string]$OutDir = "$PSScriptRoot\..\..\common\src\main\resources\META-INF\pillow-native",
    [string]$CacheDir = "$PSScriptRoot\..\..\.tools\native-third-party"
)
$ErrorActionPreference = 'Stop'
if (-not (Test-Path $Zig)) {
    throw "Zig compiler not found at $Zig"
}

$srcDir = $PSScriptRoot
New-Item -ItemType Directory -Path $CacheDir -Force | Out-Null

function Ensure-UpstreamTarball($name, $url, $expectedSha256, $archiveName, $extractedSubdir, $tarFlag) {
    $dest = Join-Path $CacheDir $extractedSubdir
    if (Test-Path $dest) {
        return $dest
    }
    $archive = Join-Path $CacheDir $archiveName
    if (-not (Test-Path $archive)) {
        Write-Host "Downloading $name from $url ..."
        Invoke-WebRequest -Uri $url -OutFile $archive -UseBasicParsing
    }
    $actualSha = (Get-FileHash -Path $archive -Algorithm SHA256).Hash.ToUpperInvariant()
    if ($actualSha -ne $expectedSha256.ToUpperInvariant()) {
        Remove-Item $archive -Force -ErrorAction SilentlyContinue
        throw "SHA-256 mismatch for ${name}: expected $expectedSha256, got $actualSha"
    }
    Write-Host "Verified $name SHA-256: $actualSha"
    & tar $tarFlag $archive -C $CacheDir
    if ($LASTEXITCODE -ne 0 -or -not (Test-Path $dest)) {
        throw "Failed to extract $archive into $CacheDir"
    }
    return $dest
}

$ldDir = Ensure-UpstreamTarball `
    'libdeflate v1.27' `
    'https://github.com/ebiggers/libdeflate/archive/refs/tags/v1.27.tar.gz' `
    'BA2050017BE82BAC2B18B0BB0E27F1991FC2365CBE5AD5582E05371C617AB1CB' `
    'libdeflate-1.27.tar.gz' `
    'libdeflate-1.27' `
    '-xzf'

$mtDir = Ensure-UpstreamTarball `
    'Mbed TLS 3.6.8 LTS' `
    'https://github.com/Mbed-TLS/mbedtls/releases/download/mbedtls-3.6.8/mbedtls-3.6.8.tar.bz2' `
    'BC54B818E87F49C0B3281DD85D24ADAEDE0E63B4E822E3FBD49C005A38B9595B' `
    'mbedtls-3.6.8.tar.bz2' `
    'mbedtls-3.6.8' `
    '-xjf'

# Keep bundled redistribution notices synced with verified upstream tarballs
$licDir = Join-Path $OutDir 'licenses'
New-Item -ItemType Directory -Path $licDir -Force | Out-Null
Copy-Item (Join-Path $ldDir 'COPYING') (Join-Path $licDir 'libdeflate-MIT.txt') -Force
Copy-Item (Join-Path $mtDir 'LICENSE') (Join-Path $licDir 'mbedtls-Apache-2.0.txt') -Force

$tmp = Join-Path $env:TEMP ("pillow-simd-build-" + [guid]::NewGuid().ToString('N').Substring(0,8))
New-Item -ItemType Directory -Path $tmp -Force | Out-Null

$ldCommonSrcs = @(
    'lib\utils.c',
    'lib\adler32.c',
    'lib\deflate_compress.c',
    'lib\deflate_decompress.c',
    'lib\zlib_compress.c',
    'lib\zlib_decompress.c'
)

function Compile-Obj($target, $flags, $src, $obj) {
    & $Zig cc -target $target @flags -c $src -o $obj
    if ($LASTEXITCODE -ne 0) { throw "Compile failed: $src ($target)" }
}

function Build-X64($target, $outSubdir, $outName, $extraLink) {
    $destDir = Join-Path $OutDir $outSubdir
    New-Item -ItemType Directory -Path $destDir -Force | Out-Null
    $dest = Join-Path $destDir $outName
    $objs = [System.Collections.Generic.List[string]]::new()

    $noiseFlags = @('-O3', '-ffp-contract=off', '-fno-math-errno', '-std=c11', '-Wall', '-Wextra', '-Wno-unused-function', '-fPIC', '-fvisibility=hidden')
    $oDisp = Join-Path $tmp "$outSubdir-disp.o"
    $oAvx512 = Join-Path $tmp "$outSubdir-avx512.o"
    $oAvx2 = Join-Path $tmp "$outSubdir-avx2.o"
    $oSse2 = Join-Path $tmp "$outSubdir-sse2.o"
    $oWg = Join-Path $tmp "$outSubdir-wg.o"
    Compile-Obj $target ($noiseFlags + '-msse2') "$srcDir\pillow_simd.c" $oDisp; $objs.Add($oDisp)
    Compile-Obj $target ($noiseFlags + @('-mavx2', '-mavx512f', '-mavx512dq', '-mavx512bw', '-mavx512vl', '-mevex512')) "$srcDir\pillow_x86_avx512.c" $oAvx512; $objs.Add($oAvx512)
    Compile-Obj $target ($noiseFlags + '-mavx2') "$srcDir\pillow_x86_avx2.c" $oAvx2; $objs.Add($oAvx2)
    Compile-Obj $target ($noiseFlags + '-msse2') "$srcDir\pillow_x86_sse2.c" $oSse2; $objs.Add($oSse2)
    Compile-Obj $target ($noiseFlags + '-msse2') "$srcDir\pillow_worldgen.c" $oWg; $objs.Add($oWg)

    # Upstream MIT libdeflate v1.27 (runtime CPUID dispatch for AVX2/AVX-VNNI/BMI2/SSE2)
    $ldFlags = @('-O3', '-std=c99', '-fPIC', '-fvisibility=hidden', '-DLIBDEFLATE_DLL',
                 '-DLIBDEFLATE_ASSEMBLER_DOES_NOT_SUPPORT_AVX512VNNI',
                 "-I$ldDir", "-I$ldDir\lib", '-msse2')
    foreach ($rel in ($ldCommonSrcs + 'lib\x86\cpu_features.c')) {
        $o = Join-Path $tmp ("$outSubdir-ld-" + ($rel -replace '[\\/.]', '_') + '.o')
        Compile-Obj $target $ldFlags (Join-Path $ldDir $rel) $o
        $objs.Add($o)
    }

    # Upstream Apache-2.0 Mbed TLS 3.6.8 LTS (AES-128/CFB8 + hardware AES-NI + platform_zeroize)
    $mtFlags = @('-O3', '-std=c99', '-fPIC', '-fvisibility=hidden', '-DMBEDTLS_CONFIG_FILE=<mbedtls_pillow_config.h>',
                 "-I$srcDir", "-I$mtDir\include", "-I$mtDir\library", '-msse2')
    foreach ($rel in @('library\aes.c', 'library\aesni.c', 'library\platform.c', 'library\platform_util.c')) {
        $o = Join-Path $tmp ("$outSubdir-mt-" + ($rel -replace '[\\/.]', '_') + '.o')
        Compile-Obj $target $mtFlags (Join-Path $mtDir $rel) $o
        $objs.Add($o)
    }
    $oCrypto = Join-Path $tmp "$outSubdir-crypto.o"
    Compile-Obj $target ($mtFlags + @('-Wall', '-Wextra')) "$srcDir\pillow_crypto.c" $oCrypto
    $objs.Add($oCrypto)

    & $Zig cc -target $target -shared -s @objs @extraLink -o $dest
    if ($LASTEXITCODE -ne 0) { throw "Link failed for $target" }
    Remove-Item "$destDir\*.lib", "$destDir\*.pdb" -Force -ErrorAction SilentlyContinue
    $sz = (Get-Item $dest).Length
    Write-Output "Built $outSubdir/$outName ($sz bytes)"
}

function Build-Arm64($target, $outSubdir, $outName, $extraLink) {
    $destDir = Join-Path $OutDir $outSubdir
    New-Item -ItemType Directory -Path $destDir -Force | Out-Null
    $dest = Join-Path $destDir $outName
    $objs = [System.Collections.Generic.List[string]]::new()

    $noiseFlags = @('-O3', '-ffp-contract=off', '-fno-math-errno', '-std=c11', '-Wall', '-Wextra', '-Wno-unused-function', '-fPIC', '-fvisibility=hidden')
    $oDisp = Join-Path $tmp "$outSubdir-disp.o"
    $oWg = Join-Path $tmp "$outSubdir-wg.o"
    Compile-Obj $target $noiseFlags "$srcDir\pillow_simd.c" $oDisp; $objs.Add($oDisp)
    Compile-Obj $target $noiseFlags "$srcDir\pillow_worldgen.c" $oWg; $objs.Add($oWg)

    # Upstream MIT libdeflate v1.27 (runtime ARM64 HWCAP dispatch for NEON/dot/etc.)
    $ldFlags = @('-O3', '-std=gnu99', '-D_GNU_SOURCE', '-fPIC', '-fvisibility=hidden', '-DLIBDEFLATE_DLL', "-I$ldDir", "-I$ldDir\lib")
    foreach ($rel in ($ldCommonSrcs + 'lib\arm\cpu_features.c')) {
        $o = Join-Path $tmp ("$outSubdir-ld-" + ($rel -replace '[\\/.]', '_') + '.o')
        Compile-Obj $target $ldFlags (Join-Path $ldDir $rel) $o
        $objs.Add($o)
    }

    # Upstream Apache-2.0 Mbed TLS 3.6.8 LTS (AES-128/CFB8 + runtime ARMv8 Crypto CE + platform_zeroize)
    $mtFlags = @('-O3', '-std=c99', '-fPIC', '-fvisibility=hidden', '-DMBEDTLS_CONFIG_FILE=<mbedtls_pillow_config.h>',
                 "-I$srcDir", "-I$mtDir\include", "-I$mtDir\library")
    foreach ($rel in @('library\aes.c', 'library\aesce.c', 'library\platform.c', 'library\platform_util.c')) {
        $o = Join-Path $tmp ("$outSubdir-mt-" + ($rel -replace '[\\/.]', '_') + '.o')
        Compile-Obj $target $mtFlags (Join-Path $mtDir $rel) $o
        $objs.Add($o)
    }
    $oCrypto = Join-Path $tmp "$outSubdir-crypto.o"
    Compile-Obj $target ($mtFlags + @('-Wall', '-Wextra')) "$srcDir\pillow_crypto.c" $oCrypto
    $objs.Add($oCrypto)

    & $Zig cc -target $target -shared -s @objs @extraLink -o $dest
    if ($LASTEXITCODE -ne 0) { throw "Link failed for $target" }
    $sz = (Get-Item $dest).Length
    Write-Output "Built $outSubdir/$outName ($sz bytes)"
}

try {
    Build-X64   'x86_64-windows-gnu'     'windows-x86_64' 'pillow_simd.dll'     @()
    Build-X64   'x86_64-linux-gnu.2.28'  'linux-x86_64'   'libpillow_simd.so'   @('-lm')
    Build-Arm64 'aarch64-linux-gnu.2.28' 'linux-aarch64'  'libpillow_simd.so'   @('-lm')
    Build-Arm64 'aarch64-macos'          'macos-aarch64'  'libpillow_simd.dylib' @('-Wl,-install_name,@rpath/libpillow_simd.dylib') # otherwise the output path is embedded
} finally {
    Remove-Item $tmp -Recurse -Force -ErrorAction SilentlyContinue
}
