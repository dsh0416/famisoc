#requires -Version 7.0
[CmdletBinding()]
param(
    [ValidateSet('prepare','build','test','run','benchmark')] [string] $Action = 'build',
    [ValidateRange(1,8)] [int] $VerilatorThreads = 1,
    [switch] $NoPgo,
    [Parameter(ValueFromRemainingArguments)] [string[]] $SimulatorArgs = @()
)
. "$PSScriptRoot/native-common.ps1"
Push-Location $repo
try {
    Prepare-Native
    if ($Action -eq 'prepare') { return }
    $rtl = "$native/rtl"
    $watch = [Diagnostics.Stopwatch]::StartNew()
    $sources = @(Get-ChildItem src/main,src/sim/scala -Recurse -File -Filter '*.scala' | ForEach-Object FullName) + @('build.sbt','lock.sbt','mise.lock','project/build.properties','project/plugins.sbt')
    $sourceHashes = ($sources | Sort-Object | ForEach-Object { "$($_):$((Get-FileHash -LiteralPath $_).Hash)" }) -join "`n"
    $sourceHash = [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData([Text.Encoding]::UTF8.GetBytes($sourceHashes)))
    $rtlStamp = "$native/rtl.sha256"
    if (!(Test-Path "$rtl/NativeConsole.sv") -or !(Test-Path $rtlStamp) -or (Get-Content $rtlStamp) -ne $sourceHash) {
        & sbt "Sim/runMain famisoc.sim.GenerateNative $($rtl.Replace('\','/'))"
        if ($LASTEXITCODE -ne 0) { throw 'RTL generation failed' }
        Set-Content $rtlStamp $sourceHash
    }
    Write-Host "RTL generation/cache: $($watch.Elapsed.TotalSeconds.ToString('F3')) s"
    $watch.Restart()
    $smoke = "$native/smoke"
    $options = @('-DCMAKE_BUILD_TYPE=Release', "-DCMAKE_PREFIX_PATH=$prefix", "-DRTL_DIR=$rtl")
    if ($IsWindows) { $options += @('-A','x64') }
    Invoke-CMake -S native/smoke -B $smoke @options
    Invoke-CMake --build $smoke --config Release --parallel $jobs
    Invoke-CMake --install $smoke --config Release --prefix "$native/app"
    $smokeExe = Join-Path $native $(if($IsWindows) { 'app/bin/smoke.exe' } else { 'app/bin/smoke' })
    $smokeLib = Join-Path $native $(if($IsWindows) { 'app/lib' } else { 'app/bin' })
    & zig build-exe --cache-dir $zigCache native/smoke/main.zig -lc -lnative_smoke -L $smokeLib "-femit-bin=$smokeExe" -rpath '$ORIGIN'
    if ($LASTEXITCODE -ne 0) { throw 'Zig smoke build failed' }
    & $smokeExe
    if ($LASTEXITCODE -ne 0) { throw 'Native toolchain smoke failed' }
    $model = "$native/model-$VerilatorThreads"
    $options = @('-DCMAKE_BUILD_TYPE=Release', "-DCMAKE_PREFIX_PATH=$prefix", "-DRTL_DIR=$rtl", "-DMODEL_THREADS=$VerilatorThreads", '-DSIMULATOR_PGO=OFF')
    if ($IsWindows) { $options += @('-A','x64') }
    Invoke-CMake -S native -B $model @options
    Invoke-CMake --build $model --config Release --parallel $jobs
    Invoke-CMake --install $model --config Release --prefix "$native/app"
    $env:PATH = "$prefix/bin$([IO.Path]::PathSeparator)$env:PATH"
    & zig build --cache-dir $zigCache --build-file native/build.zig "-Dnative-prefix=$prefix" "-Dmodel-prefix=$native/app" -Doptimize=ReleaseFast --prefix "$native/app"
    if ($LASTEXITCODE -ne 0) { throw 'Zig build failed' }
    if ($IsWindows) { Copy-Item "$prefix/bin/SDL3.dll" "$native/app/bin/SDL3.dll" -Force }
    Write-Host "Native build/cache: $($watch.Elapsed.TotalSeconds.ToString('F3')) s"
    $exe = Join-Path $native $(if ($IsWindows) { 'app/bin/famisoc.exe' } else { 'app/bin/famisoc' })
    if (!$NoPgo) {
        & "$PSScriptRoot/native-pgo.ps1" -VerilatorThreads $VerilatorThreads -RtlDirectory $rtl -BaseModelDirectory $model
    }
    if ($Action -eq 'test') {
        & zig build --cache-dir $zigCache --build-file native/build.zig "-Dnative-prefix=$prefix" "-Dmodel-prefix=$native/app" test
        if ($LASTEXITCODE -ne 0) { throw 'Zig unit tests failed' }
        & $exe --self-test
    } elseif ($Action -eq 'run') { & $exe @SimulatorArgs }
    elseif ($Action -eq 'benchmark') { & $exe --benchmark @SimulatorArgs }
    if ($LASTEXITCODE -ne 0) { throw "Native simulator failed ($LASTEXITCODE)" }
} finally { Pop-Location }

