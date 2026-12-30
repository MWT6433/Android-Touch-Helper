# Build paired Java-only M6.2 release APKs and synthetic burst fixture. Never installs.
param([Parameter(Mandatory=$true)][string]$JavaHome,
      [Parameter(Mandatory=$true)][string]$SdkRoot,
      [Parameter(Mandatory=$true)][string]$GradleCache,
      [Parameter(Mandatory=$true)][string]$AndroidUserHome)
$ErrorActionPreference='Stop'
$repo=(Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$out=Join-Path $repo 'scripts/output/m62'
$key=Join-Path $repo 'scripts/output/m5/disposable-m5.jks'
if(Test-Path -LiteralPath $out){throw 'Refusing to overwrite M6.2 outputs'}
if(!(Test-Path -LiteralPath $key)){throw 'Disposable M5 key absent'}
New-Item -ItemType Directory -Path $out|Out-Null
$env:JAVA_HOME=$JavaHome;$env:ANDROID_HOME=$SdkRoot;$env:ANDROID_SDK_ROOT=$SdkRoot
$env:GRADLE_USER_HOME=$GradleCache;$env:ANDROID_USER_HOME=$AndroidUserHome;$env:Path="$JavaHome\bin;"+$env:Path
$signer=Join-Path $SdkRoot 'build-tools/35.0.0/apksigner.bat'
$aapt=Join-Path $SdkRoot 'build-tools/35.0.0/aapt2.exe'
function Sign-Lab($apk,$name,$pkg) {
    $dest=Join-Path $out $name
    & $signer sign --ks $key --ks-key-alias m5 --ks-pass pass:android --key-pass pass:android --out $dest $apk
    if($LASTEXITCODE -ne 0){throw 'Disposable signing failed'}
    & $signer verify $dest
    if($LASTEXITCODE -ne 0){throw 'Invalid signature'}
    $badging=(& $aapt dump badging $dest) -join [Environment]::NewLine
    if($LASTEXITCODE -ne 0 -or $badging -notmatch [regex]::Escape("package: name='$pkg'") -or $badging -match 'application-debuggable'){throw 'Unexpected package/debug build'}
    $zip=[IO.Compression.ZipFile]::OpenRead($dest)
    try {if(@($zip.Entries|Where-Object FullName -like '*libtouchhelper_jni.so').Count){throw 'Rust library in Java comparator'}}finally{$zip.Dispose()}
    Get-FileHash -LiteralPath $dest -Algorithm SHA256
}
Push-Location $repo
try {
    foreach($flag in @('false','true')) {
        & .\gradlew.bat --offline --no-daemon --console=plain --max-workers=4 '-Pm5Backend=java' "-Pm62ContentCoalescing=$flag" assembleRelease
        if($LASTEXITCODE -ne 0){throw "Java candidate build $flag failed"}
        $apk=Get-ChildItem app/build/outputs/apk/release -Filter '*.apk'|Sort-Object LastWriteTime -Descending|Select-Object -First 1
        if(!$apk){throw 'Missing APK'}
        $name=if($flag -eq 'true'){'J-m62-on.apk'}else{'J-m62-off.apk'}
        Sign-Lab $apk.FullName $name 'com.zfdang.touchhelper.m0'
    }
    & .\gradlew.bat --offline --no-daemon --console=plain --max-workers=4 -p scripts/device-benchmark assembleRelease
    if($LASTEXITCODE -ne 0){throw 'Fixture build failed'}
    $fixture=Get-ChildItem scripts/device-benchmark/build/outputs/apk/release -Filter '*.apk'|Sort-Object LastWriteTime -Descending|Select-Object -First 1
    if(!$fixture){throw 'Missing fixture APK'}
    Sign-Lab $fixture.FullName 'fixture-m62.apk' 'com.zfdang.touchhelper.m0fixture'
}finally{Pop-Location}
