# Rebuild only M6.1 fixture with the existing disposable lab key; never installs.
param([Parameter(Mandatory=$true)][string]$JavaHome,
      [Parameter(Mandatory=$true)][string]$SdkRoot,
      [Parameter(Mandatory=$true)][string]$GradleCache,
      [Parameter(Mandatory=$true)][string]$AndroidUserHome)
$ErrorActionPreference='Stop'
$repo=(Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$out=(Resolve-Path (Join-Path $repo 'scripts/output/m5')).Path
$key=Join-Path $out 'disposable-m5.jks'
$dest=Join-Path $out 'fixture-m61.apk'
if(Test-Path -LiteralPath $dest){throw "Refusing to overwrite fixture-m61.apk"}
if(!(Test-Path -LiteralPath $key)){throw "Disposable M5 key absent"}
$env:JAVA_HOME=$JavaHome;$env:ANDROID_HOME=$SdkRoot;$env:ANDROID_SDK_ROOT=$SdkRoot
$env:GRADLE_USER_HOME=$GradleCache;$env:ANDROID_USER_HOME=$AndroidUserHome;$env:Path="$JavaHome\bin;"+$env:Path
Push-Location $repo
try {
    & .\gradlew.bat --offline --no-daemon --console=plain --max-workers=4 -p scripts/device-benchmark assembleRelease
    if($LASTEXITCODE -ne 0){throw 'Fixture build failed'}
    $apk=Get-ChildItem scripts/device-benchmark/build/outputs/apk/release -Filter '*.apk'|Sort-Object LastWriteTime -Descending|Select-Object -First 1
    if(!$apk){throw 'Fixture APK missing'}
    $signer=Join-Path $SdkRoot 'build-tools/35.0.0/apksigner.bat'
    & $signer sign --ks $key --ks-key-alias m5 --ks-pass pass:android --key-pass pass:android --out $dest $apk.FullName
    if($LASTEXITCODE -ne 0){throw 'Disposable signing failed'}
    & $signer verify $dest
    if($LASTEXITCODE -ne 0){throw 'Signature invalid'}
    $badging=(& (Join-Path $SdkRoot 'build-tools/35.0.0/aapt2.exe') dump badging $dest) -join [Environment]::NewLine
    if($LASTEXITCODE -ne 0 -or $badging -notmatch "package: name='com.zfdang.touchhelper.m0fixture'" -or $badging -match 'application-debuggable'){throw 'Unexpected package/debug build'}
    Get-FileHash -LiteralPath $dest -Algorithm SHA256
}finally{Pop-Location}
