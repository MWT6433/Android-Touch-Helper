# Build only the two guarded M5.1 variants; reuse already signed M5 controls and fixture.
param([Parameter(Mandatory=$true)][string]$JavaHome,
      [Parameter(Mandatory=$true)][string]$SdkRoot,
      [Parameter(Mandatory=$true)][string]$GradleCache,
      [Parameter(Mandatory=$true)][string]$AndroidUserHome)
$ErrorActionPreference='Stop'
$repo=(Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$out=(Resolve-Path (Join-Path $repo 'scripts/output/m5')).Path
$key=Join-Path $out 'disposable-m5.jks'
foreach($required in @('disposable-m5.jks','B-guarded-java.apk','C-active-rust-fixed.apk','fixture.apk')){
    if(-not (Test-Path -LiteralPath (Join-Path $out $required))){throw "Missing M5 control $required"}
}
$env:JAVA_HOME=$JavaHome;$env:ANDROID_HOME=$SdkRoot;$env:ANDROID_SDK_ROOT=$SdkRoot
$env:GRADLE_USER_HOME=$GradleCache;$env:ANDROID_USER_HOME=$AndroidUserHome;$env:Path="$JavaHome\bin;"+$env:Path
$signer=Join-Path $SdkRoot 'build-tools/35.0.0/apksigner.bat'
$aapt=Join-Path $SdkRoot 'build-tools/35.0.0/aapt2.exe'
function Build($name,$flags) {
    $dest=Join-Path $out "$name.apk"
    if(Test-Path -LiteralPath $dest){throw "Refusing to overwrite $name"}
    Push-Location $repo
    try {
        & .\gradlew.bat --offline --no-daemon --console=plain --max-workers=4 @flags assembleRelease
        if($LASTEXITCODE -ne 0){throw "Build failed $name"}
        $apk=Get-ChildItem app/build/outputs/apk/release -Filter '*.apk'|Sort-Object LastWriteTime -Descending|Select-Object -First 1
        if(!$apk){throw "Missing APK"}
        & $signer sign --ks $key --ks-key-alias m5 --ks-pass pass:android --key-pass pass:android --out $dest $apk.FullName
        if($LASTEXITCODE -ne 0){throw "Test signing failed"}
        & $signer verify $dest
        if($LASTEXITCODE -ne 0){throw "Invalid signature"}
        $badging=(& $aapt dump badging $dest) -join [Environment]::NewLine
        if(($badging -notmatch "package: name='com.zfdang.touchhelper.m0'") -or ($badging -match 'application-debuggable')){throw "Wrong package or debug flag"}
        Get-FileHash -LiteralPath $dest -Algorithm SHA256
    }finally {Pop-Location}
}
Build 'B-m51-java' @('-Pm5Backend=java')
$lib=(Resolve-Path (Join-Path $repo 'scripts/output/m3-jniLibs')).Path
Build 'C-m51-rust' @('-Pm5Backend=rust','-PrustActiveEnabled=true',"-PrustNativeDir=$lib")
