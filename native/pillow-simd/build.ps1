param(
    [string]$Zig = "$PSScriptRoot\..\..\.tools\zig\zig.exe",
    [string]$OutDir = "$PSScriptRoot\..\..\common\src\main\resources\META-INF\pillow-native"
)
$ErrorActionPreference = 'Stop'
if (-not (Test-Path $Zig)) {
    throw "Zig compiler not found at $Zig"
}

$srcDir = $PSScriptRoot
$tmp = Join-Path $env:TEMP ("pillow-simd-build-" + [guid]::NewGuid().ToString('N').Substring(0,8))
New-Item -ItemType Directory -Path $tmp -Force | Out-Null

function Build-X64($target, $outSubdir, $outName, $extraLink) {
    $destDir = Join-Path $OutDir $outSubdir
    New-Item -ItemType Directory -Path $destDir -Force | Out-Null
    $dest = Join-Path $destDir $outName
    $oDisp = Join-Path $tmp "$outSubdir-disp.o"
    $oAvx2 = Join-Path $tmp "$outSubdir-avx2.o"
    $oSse2 = Join-Path $tmp "$outSubdir-sse2.o"
    $common = @('-O3', '-ffp-contract=off', '-fno-math-errno', '-std=c11', '-Wall', '-Wextra', '-Wno-unused-function', '-fPIC')
    & $Zig cc -target $target @common -msse2 -c "$srcDir\pillow_simd.c" -o $oDisp
    if ($LASTEXITCODE -ne 0) { throw "Compile disp failed for $target" }
    & $Zig cc -target $target @common -mavx2 -c "$srcDir\pillow_x86_avx2.c" -o $oAvx2
    if ($LASTEXITCODE -ne 0) { throw "Compile avx2 failed for $target" }
    & $Zig cc -target $target @common -msse2 -c "$srcDir\pillow_x86_sse2.c" -o $oSse2
    if ($LASTEXITCODE -ne 0) { throw "Compile sse2 failed for $target" }
    & $Zig cc -target $target -shared -s $oDisp $oAvx2 $oSse2 @extraLink -o $dest
    if ($LASTEXITCODE -ne 0) { throw "Link failed for $target" }
    Remove-Item "$destDir\*.lib", "$destDir\*.pdb" -Force -ErrorAction SilentlyContinue
    $sz = (Get-Item $dest).Length
    Write-Output "Built $outSubdir/$outName ($sz bytes)"
}

function Build-Arm64($target, $outSubdir, $outName, $extraLink) {
    $destDir = Join-Path $OutDir $outSubdir
    New-Item -ItemType Directory -Path $destDir -Force | Out-Null
    $dest = Join-Path $destDir $outName
    $common = @('-O3', '-ffp-contract=off', '-fno-math-errno', '-std=c11', '-Wall', '-Wextra', '-Wno-unused-function', '-fPIC')
    & $Zig cc -target $target @common -shared -s "$srcDir\pillow_simd.c" @extraLink -o $dest
    if ($LASTEXITCODE -ne 0) { throw "Build failed for $target" }
    $sz = (Get-Item $dest).Length
    Write-Output "Built $outSubdir/$outName ($sz bytes)"
}

try {
    Build-X64   'x86_64-windows-gnu'     'windows-x86_64' 'pillow_simd.dll'     @()
    Build-X64   'x86_64-linux-gnu.2.28'  'linux-x86_64'   'libpillow_simd.so'   @('-lm')
    Build-Arm64 'aarch64-linux-gnu.2.28' 'linux-aarch64'  'libpillow_simd.so'   @('-lm')
    Build-Arm64 'aarch64-macos'          'macos-aarch64'  'libpillow_simd.dylib' @()
} finally {
    Remove-Item $tmp -Recurse -Force -ErrorAction SilentlyContinue
}
