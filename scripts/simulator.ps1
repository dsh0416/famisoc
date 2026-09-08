#requires -Version 7.0
[CmdletBinding()]
param(
    [string] $RomPath,
    [ValidateRange(0, 120)] [double] $Seconds = 0,
    [ValidateRange(1, 8)] [int] $Scale = 3,
    [ValidateRange(1, 8)] [int] $VerilatorThreads = 1,
    [switch] $ExitWhenDone
)
$ErrorActionPreference = 'Stop'
if ($ExitWhenDone -and $Seconds -eq 0) { throw '-ExitWhenDone requires -Seconds greater than 0' }
$projectRoot = Split-Path -Parent $PSScriptRoot
# Resolve the caller's relative ROM path before changing the working directory.
if ($RomPath) { $resolvedRom = (Resolve-Path -LiteralPath $RomPath).Path }
Push-Location $projectRoot
try {
    $arguments = @('--seconds', $Seconds.ToString([Globalization.CultureInfo]::InvariantCulture), '--scale', "$Scale", '--verilator-threads', "$VerilatorThreads")
    if ($RomPath) { $arguments += @('--rom', $resolvedRom) }
    if ($ExitWhenDone) { $arguments += '--exit-when-done' }
    & "$PSScriptRoot/native.ps1" -Action run -VerilatorThreads $VerilatorThreads -SimulatorArgs $arguments
} finally { Pop-Location }
