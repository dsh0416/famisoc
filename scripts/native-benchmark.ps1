#requires -Version 7.0
param([string] $RomPath, [switch] $Desktop, [switch] $SkipBuild)
. "$PSScriptRoot/native-common.ps1"
if (!$SkipBuild) { & "$PSScriptRoot/native.ps1" -Action build }
$exe = Join-Path $native $(if($IsWindows) { 'app/bin/famisoc.exe' } else { 'app/bin/famisoc' })
$arguments = @('--benchmark', '--seconds', '10', '--warmup', '2', '--repeat', '3')
if($RomPath) { $arguments += @('--rom', (Resolve-Path -LiteralPath $RomPath).Path) }
if($Desktop) { $arguments += '--desktop' }
$cpu = if($IsWindows) { (Get-CimInstance Win32_Processor).Name } else { (Get-Content /proc/cpuinfo | Select-String '^model name' | Select-Object -First 1).Line }
$compilerFile = Get-ChildItem "$native/model-1/CMakeFiles/*/CMakeCXXCompiler.cmake" | Select-Object -First 1
$compiler = if($compilerFile) { [regex]::Match((Get-Content $compilerFile -Raw), 'set\(CMAKE_CXX_COMPILER_VERSION "([^"]+)"\)').Groups[1].Value } else { 'unknown' }
$modelLibrary = Join-Path "$native/app/bin" $(if($IsWindows) { 'famisoc_model.dll' } else { 'libfamisoc_model.so' })
$modelHash = (Get-FileHash -LiteralPath $modelLibrary).Hash
$pgoProfile = $null
if (Test-Path "$native/pgo") {
    foreach ($manifest in Get-ChildItem "$native/pgo/*/complete.json") {
        if ((Get-Content $manifest -Raw | ConvertFrom-Json).library_sha256 -eq $modelHash) {
            $pgoProfile = $manifest.FullName
            break
        }
    }
}
Write-Host (@{ platform=$platform; os=[Runtime.InteropServices.RuntimeInformation]::OSDescription; cpu=$cpu; cxx=$compiler; zig=(& zig version); verilator=$deps.verilator.version; sdl=$deps.sdl.version; optimize='ReleaseFast'; model_sha256=$modelHash; pgo_manifest=$pgoProfile; trace=$false; desktop=[bool]$Desktop; warmup_sim_s=2; measured_sim_s=10; repeats=3; model_threads=1 } | ConvertTo-Json -Compress)
& $exe @arguments
if($LASTEXITCODE -ne 0) { throw 'Benchmark failed' }
