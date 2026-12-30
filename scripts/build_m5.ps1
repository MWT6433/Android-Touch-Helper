# Build equally minified release APKs; never signs or installs production.
param([Parameter(Mandatory=$true)][string]$JavaHome,
      [Parameter(Mandatory=$true)][string]$SdkRoot,
      [Parameter(Mandatory=$true)][string]$GradleCache,
      [Parameter(Mandatory=$true)][string]$AndroidUserHome)
$ErrorActionPreference='Stop'
$repo=(Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$out=Join-Path $repo 'scripts/output/m5'
if(Test-Path -LiteralPath $out){throw "M5 output already exists; preserve it"}
New-Item -ItemType Directory -Path $out | Out-Null
$env:JAVA_HOME=$JavaHome;$env:ANDROID_HOME=$SdkRoot;$env:ANDROID_SDK_ROOT=$SdkRoot
$env:GRADLE_USER_HOME=$GradleCache;$env:ANDROID_USER_HOME=$AndroidUserHome;$env:Path="$JavaHome\bin;"+$env:Path
$base=Join-Path $out 'upstream-worktree'
& git -C $repo worktree add --detach $base d896dc13954cdeaf7f6a71e6201cc01f9e751b77
if($LASTEXITCODE -ne 0){throw "Baseline worktree failed"}
$utf=[Text.UTF8Encoding]::new($false)
function EditExact($path,$old,$new){
    $s=[IO.File]::ReadAllText($path)
    if(([regex]::Matches($s,[regex]::Escape($old))).Count -ne 1){throw "Baseline source mismatch: $path"}
    [IO.File]::WriteAllText($path,$s.Replace($old,$new),$utf)
}
EditExact (Join-Path $base 'app/build.gradle') 'applicationId "com.zfdang.touchhelper"' 'applicationId "com.zfdang.touchhelper.m0"'
$pkgDir=Join-Path $base 'app/src/main/java/com/zfdang/touchhelper'
EditExact (Join-Path $pkgDir 'Settings.java') 'bDisclosureAccepted = mPreference.getBoolean(ACCESSIBILITY_DISCLOSURE_ACCEPTED, false);' 'bDisclosureAccepted = mPreference.getBoolean(ACCESSIBILITY_DISCLOSURE_ACCEPTED, false); if(context.getPackageName().equals("com.zfdang.touchhelper.m0")) { bDisclosureAccepted=true; bSkipAdNotification=false; }'
EditExact (Join-Path $pkgDir 'TouchHelperServiceImpl.java') 'this.setPackages = setPackages;' 'setPackages.retainAll(Collections.singleton("com.zfdang.touchhelper.m0fixture")); this.setPackages = setPackages;'
& git -C $base diff --stat
$key=Join-Path $out 'disposable-m5.jks'
& (Join-Path $JavaHome 'bin/keytool.exe') -genkeypair -keystore $key -alias m5 -keyalg RSA -keysize 2048 -validity 3650 -storepass android -keypass android -dname 'CN=Disposable M5 Testing,O=Local Development,C=US' -storetype JKS
if($LASTEXITCODE -ne 0){throw "Test key generation failed"}
$signer=Join-Path $SdkRoot 'build-tools/35.0.0/apksigner.bat'
$aapt=Join-Path $SdkRoot 'build-tools/35.0.0/aapt2.exe'
function SignVariant($apk,$name,$pkg){
    $dest=Join-Path $out "$name.apk"
    & $signer sign --ks $key --ks-key-alias m5 --ks-pass pass:android --key-pass pass:android --out $dest $apk
    if($LASTEXITCODE -ne 0){throw "Test signing failed"}
    & $signer verify $dest
    if($LASTEXITCODE -ne 0){throw "Test signature invalid"}
    $badging=(& $aapt dump badging $dest) -join [Environment]::NewLine
    if(($badging -notmatch "package: name='$pkg'") -or ($badging -match 'application-debuggable')){throw "Wrong package or debug build: $name"}
    Get-FileHash -LiteralPath $dest -Algorithm SHA256
}
function BuildVariant($work,$name,$gradleArgs){
    Push-Location $work
    try {
      & .\gradlew.bat --offline --no-daemon --console=plain --max-workers=4 @gradleArgs assembleRelease
      if($LASTEXITCODE -ne 0){throw "Build failed: $name"}
      $apk=Get-ChildItem app/build/outputs/apk/release -Filter '*.apk' | Sort-Object LastWriteTime -Descending | Select-Object -First 1
      if(!$apk){throw "No APK: $name"}
      SignVariant $apk.FullName $name 'com.zfdang.touchhelper.m0'
    } finally {Pop-Location}
}
BuildVariant $base 'A-original' @()
BuildVariant $repo 'B-guarded-java' @('-Pm5Backend=java')
$lib=(Resolve-Path (Join-Path $repo 'scripts/output/m3-jniLibs')).Path
BuildVariant $repo 'C-active-rust' @('-Pm5Backend=rust','-PrustActiveEnabled=true',"-PrustNativeDir=$lib")
Push-Location $repo
try {
    & .\gradlew.bat --offline --no-daemon --console=plain --max-workers=4 -p scripts/device-benchmark assembleRelease
    if($LASTEXITCODE -ne 0){throw "Fixture build failed"}
    $fixture=Get-ChildItem scripts/device-benchmark/build/outputs/apk/release -Filter '*.apk'|Sort-Object LastWriteTime -Descending|Select-Object -First 1
    if(!$fixture){throw "Fixture APK absent"}
    SignVariant $fixture.FullName 'fixture' 'com.zfdang.touchhelper.m0fixture'
}finally{Pop-Location}
