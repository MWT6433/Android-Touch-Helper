# Reproduce the untouched Java baseline build without changing global environment variables.
param(
    [Parameter(Mandatory=$true)][string]$JavaHome,
    [Parameter(Mandatory=$true)][string]$SdkRoot,
    [Parameter(Mandatory=$true)][string]$GradleCache,
    [string]$AndroidUserHome,
    [switch]$Rerun,
    [ValidateRange(1,16)][int]$MaxWorkers = 4
)
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
$repo = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$java = Join-Path $JavaHome 'bin\java.exe'
$androidJar = Join-Path $SdkRoot 'platforms\android-36\android.jar'
$buildTools = Join-Path $SdkRoot 'build-tools\35.0.0\aapt2.exe'
foreach ($required in @($java,$androidJar,$buildTools)) {
    if (-not (Test-Path -LiteralPath $required -PathType Leaf)) { throw "Missing required tool: $required" }
}
$vars = @('JAVA_HOME','ANDROID_HOME','ANDROID_SDK_ROOT','ANDROID_USER_HOME','GRADLE_USER_HOME','Path')
$saved = @{}
foreach ($name in $vars) { $saved[$name] = [Environment]::GetEnvironmentVariable($name,'Process') }
Push-Location $repo
try {
    $env:JAVA_HOME = (Resolve-Path $JavaHome).Path
    $env:ANDROID_HOME = (Resolve-Path $SdkRoot).Path
    $env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
    $env:GRADLE_USER_HOME = $GradleCache
    $env:ANDROID_USER_HOME = if ($AndroidUserHome) { $AndroidUserHome } else { Join-Path $GradleCache 'android-user' }
    $env:Path = "$env:JAVA_HOME\bin;$env:ANDROID_HOME\platform-tools;" + $env:Path
    $out = Join-Path $repo 'scripts\output'
    New-Item -ItemType Directory -Path $out -Force | Out-Null
    $stamp = Get-Date -Format 'yyyyMMdd-HHmmss-fff'
    $log = Join-Path $out "m0-gradle-$stamp.log"
    $extra = if ($Rerun) { @('--rerun-tasks') } else { @() }
    & .\gradlew.bat --no-daemon --console=plain "--max-workers=$MaxWorkers" --stacktrace @extra testDebugUnitTest assembleDebug assembleRelease 2>&1 | Tee-Object -FilePath $log
    $code = $LASTEXITCODE
    if ($code -ne 0) { throw "Gradle exited $code; see $log" }
    $tests = Get-ChildItem -LiteralPath (Join-Path $repo 'app\build\test-results\testDebugUnitTest') -Filter 'TEST-*.xml'
    if ($tests.Count -eq 0) { throw 'JUnit XML results not found' }
    $summary = [ordered]@{tests=0;failures=0;errors=0;skipped=0}
    foreach ($file in $tests) {
        $xml = [xml](Get-Content -LiteralPath $file.FullName -Raw -Encoding utf8)
        foreach ($key in @('tests','failures','errors','skipped')) { $summary[$key] += [int]$xml.testsuite.GetAttribute($key) }
    }
    $apks = @(Get-ChildItem -LiteralPath (Join-Path $repo 'app\build\outputs\apk') -Recurse -Filter '*.apk' | ForEach-Object {
        [ordered]@{file=$_.Name;variant=$_.Directory.Name;bytes=$_.Length;sha256=(Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash.ToLowerInvariant()}
    })
    if ($apks.Count -lt 2) { throw 'Expected debug and release APKs' }
    $report = [ordered]@{commit=(& git rev-parse HEAD);tests=$summary;apks=$apks;scope='host build and JUnit only; not a device test'}
    $json = $report | ConvertTo-Json -Depth 5
    $json | Set-Content -LiteralPath (Join-Path $out "m0-build-$stamp.json") -Encoding utf8
    $json
} finally {
    Pop-Location
    foreach ($name in $vars) { [Environment]::SetEnvironmentVariable($name,$saved[$name],'Process') }
}
