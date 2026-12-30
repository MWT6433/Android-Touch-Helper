# Build formal Java guard candidate and a separately signed fixture-only equivalent.
# Never installs or replaces a production APK.
param([Parameter(Mandatory=$true)][string]$JavaHome,
      [Parameter(Mandatory=$true)][string]$SdkRoot,
      [Parameter(Mandatory=$true)][string]$GradleCache,
      [Parameter(Mandatory=$true)][string]$AndroidUserHome,
      [ValidatePattern("^m63(?:-[a-z0-9-]+)?$")][string]$OutputName="m63")
$ErrorActionPreference='Stop'
$repo=(Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$out=Join-Path $repo ('scripts/output/'+$OutputName)
$key=Join-Path $repo 'scripts/output/m5/disposable-m5.jks'
if(Test-Path -LiteralPath $out){throw 'Refusing to overwrite M6.3 outputs'}
if(!(Test-Path -LiteralPath $key)){throw 'Disposable M5 key absent'}
New-Item -ItemType Directory -Path $out|Out-Null
$env:JAVA_HOME=$JavaHome;$env:ANDROID_HOME=$SdkRoot;$env:ANDROID_SDK_ROOT=$SdkRoot
$env:GRADLE_USER_HOME=$GradleCache;$env:ANDROID_USER_HOME=$AndroidUserHome;$env:Path="$JavaHome\bin;"+$env:Path
$signer=Join-Path $SdkRoot 'build-tools/35.0.0/apksigner.bat'
$aapt=Join-Path $SdkRoot 'build-tools/35.0.0/aapt2.exe'
function Verify-Package($path,$pkg) {
    $badging=(& $aapt dump badging $path) -join [Environment]::NewLine
    if($LASTEXITCODE -ne 0 -or $badging -notmatch [regex]::Escape("package: name='$pkg'") -or $badging -match 'application-debuggable'){throw 'Unexpected package/debug build'}
    $zip=[IO.Compression.ZipFile]::OpenRead($path)
    try {if(@($zip.Entries|Where-Object FullName -like '*libtouchhelper_jni.so').Count){throw 'Rust library unexpectedly included'}}finally{$zip.Dispose()}
    Get-FileHash -LiteralPath $path -Algorithm SHA256
}
function Sign-Lab($apk,$name,$pkg) {
    $dest=Join-Path $out $name
    & $signer sign --ks $key --ks-key-alias m5 --ks-pass pass:android --key-pass pass:android --out $dest $apk
    if($LASTEXITCODE -ne 0){throw 'Disposable signing failed'}
    & $signer verify $dest
    if($LASTEXITCODE -ne 0){throw 'Invalid signature'}
    Verify-Package $dest $pkg
}
function App-Apk {
    $apk=Get-ChildItem app/build/outputs/apk/release -Filter '*.apk'|Sort-Object LastWriteTime -Descending|Select-Object -First 1
    if(!$apk){throw 'Missing build APK'}
    return $apk.FullName
}
Push-Location $repo
try {
    & .\gradlew.bat --offline --no-daemon --console=plain --max-workers=4 '-Pm63ProductionGuard=true' testDebugUnitTest --tests '*M63PolicyTest' --tests '*TouchHelperServiceImplTest.m63*'
    if($LASTEXITCODE -ne 0){throw 'Formal mode JVM tests failed'}
    & .\gradlew.bat --offline --no-daemon --console=plain --max-workers=4 '-Pm63ProductionGuard=true' assembleRelease
    if($LASTEXITCODE -ne 0){throw 'Formal candidate build failed'}
    $formal=Join-Path $out 'J-m63-formal-candidate.apk'
    Copy-Item -LiteralPath (App-Apk) -Destination $formal
    Verify-Package $formal 'com.zfdang.touchhelper'
    # Do not sign the normal-package candidate with the disposable fixture key.
    & .\gradlew.bat --offline --no-daemon --console=plain --max-workers=4 '-Pm63ProductionGuard=true' '-Pm63Lab=true' assembleRelease
    if($LASTEXITCODE -ne 0){throw 'Fixture-only guard build failed'}
    Sign-Lab (App-Apk) 'J-m63-guard-lab.apk' 'com.zfdang.touchhelper.m0'
    & .\gradlew.bat --offline --no-daemon --console=plain --max-workers=4 -p scripts/device-benchmark assembleRelease
    if($LASTEXITCODE -ne 0){throw 'Fixture build failed'}
    $fixture=Get-ChildItem scripts/device-benchmark/build/outputs/apk/release -Filter '*.apk'|Sort-Object LastWriteTime -Descending|Select-Object -First 1
    if(!$fixture){throw 'Missing fixture APK'}
    Sign-Lab $fixture.FullName 'fixture-m63.apk' 'com.zfdang.touchhelper.m0fixture'
}finally{Pop-Location}
