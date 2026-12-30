# Build an isolated, locally signed release-like APK without touching source checkout.
# The standard android password is for this disposable test key only, not a release key.
param(
    [Parameter(Mandatory=$true)][string]$Ref,
    [Parameter(Mandatory=$true)][string]$Worktree,
    [Parameter(Mandatory=$true)][string]$OutputApk,
    [Parameter(Mandatory=$true)][string]$TestKeystore,
    [Parameter(Mandatory=$true)][string]$JavaHome,
    [Parameter(Mandatory=$true)][string]$SdkRoot,
    [Parameter(Mandatory=$true)][string]$GradleCache,
    [Parameter(Mandatory=$true)][string]$AndroidUserHome
)
$ErrorActionPreference='Stop'
$repo=(Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
if((Test-Path -LiteralPath $Worktree) -or (Test-Path -LiteralPath $OutputApk)){throw 'Refusing to overwrite existing worktree/output'}
$work=[IO.Path]::GetFullPath($Worktree);$out=[IO.Path]::GetFullPath($OutputApk);$key=[IO.Path]::GetFullPath($TestKeystore)
$vars=@('JAVA_HOME','ANDROID_HOME','ANDROID_SDK_ROOT','GRADLE_USER_HOME','ANDROID_USER_HOME','Path');$saved=@{}
foreach($name in $vars){$saved[$name]=[Environment]::GetEnvironmentVariable($name,'Process')}
$utf=[Text.UTF8Encoding]::new($false)
try {
    & git -C $repo worktree add --detach $work $Ref; if($LASTEXITCODE -ne 0){throw 'Worktree creation failed'}
    $cfg=Join-Path $work 'app/build.gradle';$s=[IO.File]::ReadAllText($cfg)
    $old='applicationId "com.zfdang.touchhelper"';if(!$s.Contains($old)){throw 'Unexpected original applicationId; review before building'}
    [IO.File]::WriteAllText($cfg,$s.Replace($old,'applicationId "com.zfdang.touchhelper.m0"'),$utf)
    $res=Join-Path $work 'app/src/main/res/values/strings.xml';$s=[IO.File]::ReadAllText($res)
    $s=[regex]::Replace($s,'(<string name="app_name">)([^<]+)(</string>)','$1AdSkip M0$3')
    $s=[regex]::Replace($s,'(<string name="touch_helper_service_label">)([^<]+)(</string>)','$1AdSkip M0 Test Service$3')
    [IO.File]::WriteAllText($res,$s,$utf)
    & git -C $work diff --stat
    $env:JAVA_HOME=$JavaHome;$env:ANDROID_HOME=$SdkRoot;$env:ANDROID_SDK_ROOT=$SdkRoot;$env:GRADLE_USER_HOME=$GradleCache;$env:ANDROID_USER_HOME=$AndroidUserHome
    $env:Path="$JavaHome\bin;"+$env:Path
    Push-Location $work
    try { & .\gradlew.bat --no-daemon --console=plain --max-workers=4 assembleRelease; if($LASTEXITCODE -ne 0){throw 'Build failed'} } finally {Pop-Location}
    $apk=Get-ChildItem -LiteralPath (Join-Path $work 'app/build/outputs/apk/release') -Filter '*.apk' | Select-Object -First 1
    if(!$apk){throw 'Release APK missing'}
    if(!(Test-Path -LiteralPath $key)){
        & (Join-Path $JavaHome 'bin/keytool.exe') -genkeypair -keystore $key -alias m0 -keyalg RSA -keysize 2048 -validity 3650 -storepass android -keypass android -dname 'CN=Local M0 Testing,O=Local Development,C=US' -storetype JKS
        if($LASTEXITCODE -ne 0){throw 'Test key generation failed'}
    }
    $signer=Join-Path $SdkRoot 'build-tools/35.0.0/apksigner.bat'
    & $signer sign --ks $key --ks-key-alias m0 --ks-pass pass:android --key-pass pass:android --out $out $apk.FullName
    if($LASTEXITCODE -ne 0){throw 'Signing failed'}
    & $signer verify $out; if($LASTEXITCODE -ne 0){throw 'Signature verification failed'}
    $badging=& (Join-Path $SdkRoot 'build-tools/35.0.0/aapt2.exe') dump badging $out
    $badgingText=$badging -join "`n"
    if(($badgingText -notmatch "package: name='com.zfdang.touchhelper.m0'") -or ($badgingText -match 'application-debuggable')){throw 'Unexpected test package or debuggable flag'}
    $badging | Select-String "^package:|^application-label:"
    Get-FileHash -LiteralPath $out -Algorithm SHA256
} finally { foreach($n in $vars){[Environment]::SetEnvironmentVariable($n,$saved[$n],'Process')} }
