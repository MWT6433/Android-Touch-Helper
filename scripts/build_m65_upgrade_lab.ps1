# Prepare three disposable, minified, settings-only APKs. No phone access.
# The historical tree is archived from Git, NOT checked out over the worktree.
param([Parameter(Mandatory=$true)][string]$JavaHome,
      [Parameter(Mandatory=$true)][string]$SdkRoot,
      [Parameter(Mandatory=$true)][string]$GradleCache,
      [Parameter(Mandatory=$true)][string]$AndroidUserHome,
      [ValidatePattern("^m65-upgrade-lab(?:-[a-z0-9-]+)?$")][string]$OutputName="m65-upgrade-lab")
$ErrorActionPreference='Stop'
$repo=(Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$out=Join-Path $repo ('scripts/output/'+$OutputName)
if(Test-Path -LiteralPath $out){throw 'Refusing to overwrite upgrade artifacts'}
New-Item -ItemType Directory -Path $out|Out-Null
$env:JAVA_HOME=$JavaHome;$env:ANDROID_HOME=$SdkRoot;$env:ANDROID_SDK_ROOT=$SdkRoot
$env:GRADLE_USER_HOME=$GradleCache;$env:ANDROID_USER_HOME=$AndroidUserHome;$env:Path="$JavaHome\bin;"+$env:Path
$signer=Join-Path $SdkRoot 'build-tools/35.0.0/apksigner.bat'
$aapt=Join-Path $SdkRoot 'build-tools/35.0.0/aapt2.exe'
$key=Join-Path $repo 'scripts/output/m5/disposable-m5.jks'
if(!(Test-Path -LiteralPath $key)){throw 'Disposable signing key missing'}
$probe=Join-Path $PSScriptRoot 'm65_upgrade_lab/UpgradeProbe.java'
$manifest=Join-Path $PSScriptRoot 'm65_upgrade_lab/AndroidManifest.xml'
$baseline=(git -C $repo rev-parse d896dc1).Trim()
$candidate=(git -C $repo rev-parse 320ecc8).Trim()
$artifacts=[ordered]@{}
function Write-Utf8($path,$value){[IO.File]::WriteAllText($path,$value,[Text.UTF8Encoding]::new($false))}
function Prepare-Tree($commit,$name){
    $tree=Join-Path $out $name
    $archive=Join-Path $out ($name+'.zip')
    # Archive only required tracked code, never the repository's signing file.
    git -C $repo archive --format=zip "--output=$archive" $commit -- build.gradle gradle.properties settings.gradle gradle gradlew gradlew.bat app/build.gradle app/proguard-rules.pro app/src/main
    if($LASTEXITCODE -ne 0){throw 'Git archive failed'}
    Expand-Archive -LiteralPath $archive -DestinationPath $tree
    if(Test-Path -LiteralPath (Join-Path $tree 'app/touch_helper.keystore')){throw 'Unexpected key included'}
    $g=Join-Path $tree 'app/build.gradle';$s=Get-Content -Raw -Encoding UTF8 -LiteralPath $g
    if(!$s.Contains('applicationId "com.zfdang.touchhelper"') -or !$s.Contains('versionCode 278')){throw 'Unexpected archive build schema'}
    $s=$s.Replace('applicationId "com.zfdang.touchhelper"','applicationId "com.zfdang.touchhelper.m65lab"')
    Write-Utf8 $g $s
    Copy-Item -LiteralPath $manifest -Destination (Join-Path $tree 'app/src/main/AndroidManifest.xml')
    Copy-Item -LiteralPath $probe -Destination (Join-Path $tree 'app/src/main/java/com/zfdang/touchhelper/UpgradeProbe.java')
    return $tree
}
function Set-LabVersion($tree,$from,$to){
    $g=Join-Path $tree 'app/build.gradle';$s=Get-Content -Raw -Encoding UTF8 -LiteralPath $g
    if(!$s.Contains("versionCode $from")){throw 'Unexpected base version'}
    Write-Utf8 $g ($s.Replace("versionCode $from","versionCode $to"))
}
function Build-One($tree,$commit,$version,$name,$guard){
    Push-Location $tree
    try {
        $flags=@();if($guard){$flags+= '-Pm63ProductionGuard=true'}
        & .\gradlew.bat --offline --no-daemon --console=plain --max-workers=4 @flags assembleRelease
        if($LASTEXITCODE -ne 0){throw "Lab build failed: $name"}
        $metadata=Get-Content -Raw 'app/build/outputs/apk/release/output-metadata.json'|ConvertFrom-Json
        if($metadata.elements.Count -ne 1 -or $metadata.elements[0].versionCode -ne $version){throw 'Version mismatch'}
        $apk=Join-Path 'app/build/outputs/apk/release' $metadata.elements[0].outputFile
        $dest=Join-Path $out $name
        & $signer verify $apk 2>$null
        if($LASTEXITCODE -eq 0){throw 'Unexpected pre-existing signer'}
        & $signer sign --ks $key --ks-key-alias m5 --ks-pass pass:android --key-pass pass:android --out $dest $apk
        if($LASTEXITCODE -ne 0){throw 'Disposable lab signing failed'}
        $badging=(& $aapt dump badging $dest) -join [Environment]::NewLine
        if($LASTEXITCODE -ne 0 -or $badging -notmatch [regex]::Escape("package: name='com.zfdang.touchhelper.m65lab' versionCode='$version'") -or $badging -match 'application-debuggable|uses-permission|launchable-activity'){throw 'Unexpected lab configuration'}
        $xml=(& $aapt dump xmltree $dest --file AndroidManifest.xml) -join [Environment]::NewLine
        if($LASTEXITCODE -ne 0 -or $xml -match 'E: (service|activity|receiver|provider|uses-permission)( |$|\()' -or $xml -notmatch 'UpgradeProbe' -or $xml -notmatch 'targetPackage.*com.zfdang.touchhelper.m65lab'){throw 'Lab manifest not isolated'}
        $cert=(& $signer verify --print-certs $dest 2>$null) -join [Environment]::NewLine
        if($LASTEXITCODE -ne 0 -or $cert -notmatch 'certificate SHA-256 digest: ([a-fA-F0-9]{64})'){throw 'Signer verification failed'}
        $digest=$Matches[1].ToLowerInvariant()
        $zip=[IO.Compression.ZipFile]::OpenRead($dest)
        try{if(@($zip.Entries|Where-Object FullName -like '*libtouchhelper_jni.so').Count){throw 'Unexpected Rust library'}}finally{$zip.Dispose()}
        $artifacts[$name]=[ordered]@{source=$commit;version=$version;sha256=(Get-FileHash -LiteralPath $dest).Hash.ToLowerInvariant();certificate_sha256=$digest;bytes=(Get-Item -LiteralPath $dest).Length}
        Write-Output ($name+' '+$artifacts[$name].sha256)
    }finally{Pop-Location}
}
$b=Prepare-Tree $baseline 'b'
$c=Prepare-Tree $candidate 'c'
Build-One $b $baseline 278 'm65-baseline.apk' $false
Set-LabVersion $c 278 279
Build-One $c $candidate 279 'm65-candidate.apk' $true
Set-LabVersion $b 278 280
Build-One $b $baseline 280 'm65-rollback.apk' $false
if(@($artifacts.Values|ForEach-Object {$_.certificate_sha256}|Select-Object -Unique).Count -ne 1){throw 'Different lab signers'}
$report=[ordered]@{package='com.zfdang.touchhelper.m65lab';probe='com.zfdang.touchhelper.UpgradeProbe';artifacts=$artifacts}
Write-Utf8 (Join-Path $out 'manifest.json') (($report|ConvertTo-Json -Depth 5)+[char]10)
