#requires -Version 7.0
param(
    [string] $Reference = 'generated/native-reference',
    [string] $Executable = ''
)
. "$PSScriptRoot/native-common.ps1"
$referencePath = (Resolve-Path $Reference).Path
$exe = if ($Executable) { (Resolve-Path -LiteralPath $Executable).Path }
    else { Join-Path $native $(if($IsWindows) { 'app/bin/famisoc.exe' } else { 'app/bin/famisoc' }) }
$output = Join-Path $native 'comparison'
New-Item -ItemType Directory -Force $output | Out-Null
$roms = @(Get-ChildItem -LiteralPath $referencePath -Filter '*.nes')
if ($roms.Count -eq 0) { throw 'Generate reference fixtures with mise run native:reference first' }
foreach($rom in $roms) {
    $result = Join-Path $output $rom.BaseName
    & $exe --headless --rom $rom.FullName --seconds 0.1 --capture $result
    if($LASTEXITCODE -ne 0) { throw "Native run failed for $($rom.Name)" }
    $frames = [int]((Get-Content (Join-Path $referencePath "$($rom.BaseName).state")).Split(',')[2])
    $extensions = @('pcm','ppu','apu.csv','state') + @(1..$frames | ForEach-Object { 'frame-{0:D8}.ppu' -f $_ })
    foreach($extension in $extensions) {
        $actual = (Get-FileHash -LiteralPath "$result.$extension").Hash
        $expected = (Get-FileHash -LiteralPath (Join-Path $referencePath "$($rom.BaseName).$extension")).Hash
        if($actual -ne $expected) { throw "Differential mismatch: $($rom.BaseName).$extension" }
    }
    Write-Host "MATCH $($rom.BaseName): $frames complete frames, raw snapshot, PCM, APU events and CPU/NMI state"
}
