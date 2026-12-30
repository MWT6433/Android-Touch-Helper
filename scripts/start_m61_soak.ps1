# Local PowerShell launcher only; a process launched from a remote exec job may be killed when that job exits.
# Explicit device-test permission is required for every invocation.
param([Parameter(Mandatory=$true)][string]$Python,
      [Parameter(Mandatory=$true)][string]$Adb,
      [Parameter(Mandatory=$true)][string]$Aapt2,
      [Parameter(Mandatory=$true)][string]$RunName,
      [switch]$Approved,
      [ValidateRange(1,20)][int]$Cycles=6,
      [ValidateRange(30,300)][int]$IdleSeconds=120,
      [ValidateRange(10,60)][int]$BudgetMinutes=35)
$ErrorActionPreference='Stop'
if(!$Approved){throw 'Requires current explicit device-test consent'}
if($RunName -notmatch '^[a-zA-Z0-9_.-]{1,80}$' -or $RunName -in @('.','..')){throw 'Invalid run name'}
$repo=(Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$output=(Resolve-Path (Join-Path $repo 'scripts/output')).Path
$active=@(Get-CimInstance Win32_Process -Filter "Name='python.exe'"|Where-Object {$_.CommandLine -match 'run_m5_device\.py'})
if($active.Count -ne 0){throw 'Existing benchmark runner; do not start another'}
$devices=@(& $Adb devices|Where-Object {$_ -match '^\S+\s+device\s*$'})
if($devices.Count -ne 1){throw 'Exactly one authorized ADB device required'}
$serial=($devices[0] -split '\s+')[0]
if($serial -notmatch '^[a-zA-Z0-9_.:-]+$'){throw 'Unexpected device identifier'}
$base=Join-Path $output $RunName
$report="$base.json";$stdout="$base.stdout.log";$stderr="$base.stderr.log";$meta="$base.launch.json"
foreach($path in @($report,$stdout,$stderr,$meta)){if(Test-Path -LiteralPath $path){throw "Refusing to overwrite $path"}}
function Q([string]$s){if($s.Contains('"')){throw 'Unexpected quote in path'};return '"'+$s+'"'}
$arguments=@('-B',(Q (Join-Path $repo 'scripts/run_m5_device.py')),'--adb',(Q $Adb),'--serial',$serial,
    '--aapt2',(Q $Aapt2),'--apk-dir',(Q (Join-Path $output 'm5')),'--output',(Q $report),
    '--approved','--soak','--soak-cycles',"$Cycles",'--soak-idle-seconds',"$IdleSeconds",'--soak-budget-minutes',"$BudgetMinutes")
$p=Start-Process -FilePath $Python -ArgumentList $arguments -WorkingDirectory $repo -WindowStyle Hidden -RedirectStandardOutput $stdout -RedirectStandardError $stderr -PassThru
[pscustomobject]@{pid=$p.Id;started=(Get-Date).ToString('o');report=$report;stdout=$stdout;stderr=$stderr;cycles=$Cycles;idle_seconds=$IdleSeconds;budget_minutes=$BudgetMinutes}|ConvertTo-Json|Set-Content -LiteralPath $meta -Encoding utf8
Write-Output ('M6.1 local runner PID='+$p.Id+'; result='+$report)
