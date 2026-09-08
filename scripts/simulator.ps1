#requires -Version 7.0
[CmdletBinding()]
param(
    [string] $RomPath,
    [ValidateRange(0.001, 120)] [double] $Seconds = 10,
    [ValidateRange(1, 8)] [int] $Scale = 3,
    [ValidateRange(1, 8)] [int] $VerilatorThreads = 1,
    [switch] $ExitWhenDone
)
$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
# Resolve the caller's relative ROM path before changing the working directory.
if ($RomPath) { $resolvedRom = (Resolve-Path -LiteralPath $RomPath).Path }
Push-Location $projectRoot
try {
    Write-Host 'Preparing simulator...'
    $compileOutput = & sbt 'Sim/compile' 'export Sim/fullClasspath' 2>&1
    if ($LASTEXITCODE -ne 0) { $compileOutput | ForEach-Object { Write-Host $_ }; throw 'Simulator compilation failed' }
    $classPath = (Get-Content -LiteralPath 'target/streams/sim/fullClasspath/_global/streams/export' -Raw).Trim()
    $javaArguments = @('-cp', $classPath, 'famisoc.sim.Simulator', '--seconds', $Seconds.ToString([Globalization.CultureInfo]::InvariantCulture), '--scale', "$Scale", '--verilator-threads', "$VerilatorThreads")
    if ($RomPath) { $javaArguments += @('--rom', $resolvedRom) }
    if ($ExitWhenDone) { $javaArguments += '--exit-when-done' }
    & java @javaArguments
    if ($LASTEXITCODE -ne 0) { throw "Simulator failed with exit code $LASTEXITCODE" }
} finally { Pop-Location }
