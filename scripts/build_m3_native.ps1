# Build JNI libraries for minSdk 26. No APK or phone changes.
param(
    [Parameter(Mandatory=$true)][string]$Ndk,
    [string]$OutDir
)
$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
if (-not $OutDir) { $OutDir = Join-Path $repo 'scripts\output\m3-jniLibs' }
$ndk = (Resolve-Path -LiteralPath $Ndk).Path
$bin = Join-Path $ndk 'toolchains\llvm\prebuilt\windows-x86_64\bin'
$clang = Join-Path $bin 'clang.exe'
$readelf = Join-Path $bin 'llvm-readelf.exe'
foreach ($required in @($clang,$readelf)) {
    if (-not (Test-Path -LiteralPath $required -PathType Leaf)) { throw "Missing $required" }
}
$abis = @(
    @{target='aarch64-linux-android'; abi='arm64-v8a'; clangTarget='aarch64-linux-android26'; machine='AArch64'},
    @{target='x86_64-linux-android'; abi='x86_64'; clangTarget='x86_64-linux-android26'; machine='Advanced Micro Devices X86-64'}
)
Push-Location (Join-Path $repo 'rust')
try {
    foreach ($a in $abis) {
        $prefix = 'CARGO_TARGET_' + $a.target.ToUpperInvariant().Replace('-','_')
        $names = @("${prefix}_LINKER","${prefix}_RUSTFLAGS")
        $saved = @{}
        foreach ($name in $names) { $saved[$name] = [Environment]::GetEnvironmentVariable($name,'Process') }
        try {
            [Environment]::SetEnvironmentVariable($names[0],$clang,'Process')
            [Environment]::SetEnvironmentVariable($names[1],"-C link-arg=--target=$($a.clangTarget) -C link-arg=-Wl,-z,max-page-size=16384",'Process')
            cargo build -p touchhelper-jni --release --locked --offline --target $a.target
            if ($LASTEXITCODE -ne 0) { throw "cargo failed for $($a.target)" }
            # cargo target-dir may be overridden by caller, use cargo metadata as source.
            $meta = cargo metadata --locked --offline --no-deps --format-version 1 | ConvertFrom-Json
            if ($LASTEXITCODE -ne 0) { throw 'cargo metadata failed' }
            $source = Join-Path $meta.target_directory "$($a.target)\release\libtouchhelper_jni.so"
            if (-not (Test-Path -LiteralPath $source -PathType Leaf)) { throw "Missing compiled library: $source" }
            $header = (& $readelf -h $source | Out-String)
            if ($LASTEXITCODE -ne 0 -or $header -notmatch [regex]::Escape($a.machine)) { throw "ABI mismatch $($a.abi)" }
            $symbols = (& $readelf --dyn-syms --wide $source | Out-String)
            foreach ($native in @('nativeAbi','nativeCreate','nativeEvaluate','nativeClose')) {
                if ($symbols -notmatch "Java_com_zfdang_touchhelper_RustNativeBridge_$native") { throw "Missing symbol $native" }
            }
            $segments = @(& $readelf -lW $source | Select-String '^\s*LOAD\s')
            if ($segments.Count -lt 1) { throw 'No LOAD segments' }
            foreach ($segment in $segments) {
                $alignment = ($segment.Line.Trim() -split '\s+')[-1]
                if ([Convert]::ToInt64($alignment.Replace('0x',''),16) -lt 16384) { throw "Bad page alignment: $alignment" }
            }
            $dest = Join-Path $OutDir $a.abi
            New-Item -ItemType Directory -Force -Path $dest | Out-Null
            $output = Join-Path $dest 'libtouchhelper_jni.so'
            Copy-Item -LiteralPath $source -Destination $output -Force
            [PSCustomObject]@{ABI=$a.abi;Bytes=(Get-Item -LiteralPath $output).Length;SHA256=(Get-FileHash -LiteralPath $output -Algorithm SHA256).Hash;Alignment='>=16 KiB';Output=$output}
        } finally {
            foreach ($name in $names) { [Environment]::SetEnvironmentVariable($name,$saved[$name],'Process') }
        }
    }
} finally { Pop-Location }
