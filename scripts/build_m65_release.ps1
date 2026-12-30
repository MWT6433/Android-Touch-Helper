# Builds only unsigned official release candidates (no key access, no install).
param([Parameter(Mandatory=$true)][string]$JavaHome,
      [Parameter(Mandatory=$true)][string]$SdkRoot,
      [Parameter(Mandatory=$true)][string]$GradleCache,
      [Parameter(Mandatory=$true)][string]$AndroidUserHome,
      [ValidatePattern("^m65-release(?:-[a-z0-9-]+)?$")][string]$OutputName="m65-release")
$ErrorActionPreference='Stop'
$repo=(Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$out=Join-Path $repo ('scripts/output/'+$OutputName)
if(Test-Path -LiteralPath $out){throw 'Refusing to overwrite release outputs'}
New-Item -ItemType Directory -Path $out|Out-Null
$env:JAVA_HOME=$JavaHome;$env:ANDROID_HOME=$SdkRoot;$env:ANDROID_SDK_ROOT=$SdkRoot
$env:GRADLE_USER_HOME=$GradleCache;$env:ANDROID_USER_HOME=$AndroidUserHome;$env:Path="$JavaHome\bin;"+$env:Path
$signer=Join-Path $SdkRoot 'build-tools/35.0.0/apksigner.bat'
$aapt=Join-Path $SdkRoot 'build-tools/35.0.0/aapt2.exe'
Push-Location $repo
try {
    foreach($identity in @('original','fork')){
        & .\gradlew.bat --offline --no-daemon --console=plain --max-workers=4 '-Pm63ProductionGuard=true' "-Pm65CandidateIdentity=$identity" assembleRelease
        if($LASTEXITCODE -ne 0){throw "Candidate $identity failed"}
        $metadata=Get-Content -Raw 'app/build/outputs/apk/release/output-metadata.json' | ConvertFrom-Json
        if($metadata.elements.Count -ne 1 -or $metadata.elements[0].versionCode -ne 279){throw 'Unexpected metadata'}
        $apk=Join-Path 'app/build/outputs/apk/release' $metadata.elements[0].outputFile
        $dest=Join-Path $out ("TouchHelper-M65-"+$identity+"-UNSIGNED.apk")
        Copy-Item -LiteralPath $apk -Destination $dest
        $pkg=if($identity -eq 'original'){'com.zfdang.touchhelper'}else{'com.mwt6433.touchhelper'}
        $badging=(& $aapt dump badging $dest) -join [Environment]::NewLine
        if($LASTEXITCODE -ne 0 -or $badging -notmatch [regex]::Escape("package: name='$pkg' versionCode='279'") -or $badging -match 'application-debuggable'){throw 'Unexpected candidate identity'}
        $tree=(& $aapt dump xmltree $dest --file AndroidManifest.xml) -join [Environment]::NewLine
        if($LASTEXITCODE -ne 0 -or $tree -match 'm65lab|UpgradeProbe|E: instrumentation'){throw 'Lab leaked into candidate'}
        $zip=[IO.Compression.ZipFile]::OpenRead($dest)
        try{if(@($zip.Entries|Where-Object FullName -like '*libtouchhelper_jni.so').Count){throw 'Unexpected Rust library'}}finally{$zip.Dispose()}
        & $signer verify $dest 2>$null
        if($LASTEXITCODE -eq 0){throw 'Expected unsigned candidate'}
        Write-Output ($identity+' '+($badging.Split([Environment]::NewLine)[0]))
        Get-FileHash -LiteralPath $dest -Algorithm SHA256
    }
}finally{Pop-Location}
exit 0
