#requires -Version 7.0
[CmdletBinding()]
param(
    [ValidateRange(1,8)] [int] $VerilatorThreads = 1,
    [string] $RtlDirectory,
    [string] $BaseModelDirectory
)
. "$PSScriptRoot/native-common.ps1"
if (!$RtlDirectory) { $RtlDirectory = "$native/rtl" }
if (!$BaseModelDirectory) { $BaseModelDirectory = "$native/model-$VerilatorThreads" }
$RtlDirectory = (Resolve-Path -LiteralPath $RtlDirectory).Path
$compilerFile = Get-ChildItem "$BaseModelDirectory/CMakeFiles/*/CMakeCXXCompiler.cmake" | Select-Object -First 1
if (!$compilerFile) { throw 'Build the native simulator before training PGO' }
$compilerText = Get-Content $compilerFile -Raw
$compiler = [regex]::Match($compilerText, 'set\(CMAKE_CXX_COMPILER "([^"]+)"\)').Groups[1].Value
$inputs = @(Get-ChildItem -LiteralPath $RtlDirectory -File -Filter '*.sv' | ForEach-Object FullName) +
    @("$repo/native/CMakeLists.txt", "$repo/native/model.cpp", "$repo/native/platform.cpp", "$repo/native/model.h",
      "$PSScriptRoot/native-pgo.ps1", "$PSScriptRoot/native-optimization-fixtures.py", "$PSScriptRoot/native-deps.json")
$exeName = if ($IsWindows) { 'famisoc.exe' } else { 'famisoc' }
$inputs += "$native/app/bin/$exeName"
$identityParts = @($platform, $VerilatorThreads, $compilerText) + @(& cmake --version) +
    @($inputs | Sort-Object | ForEach-Object { "$_`:$((Get-FileHash -LiteralPath $_).Hash)" })
$identity = $identityParts -join "`n"
$key = [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData([Text.Encoding]::UTF8.GetBytes($identity)))
$work = "$native/pgo/$($key.Substring(0,16))"
New-Item -ItemType Directory -Force $work | Out-Null
# Prevent two launchers from training or replacing the same profile concurrently.
$lock = [IO.File]::Open("$work/build.lock", 'OpenOrCreate', 'ReadWrite', 'None')
try {
    $model = "$work/model"
    $profile = "$work/profile"
    $training = "$work/training"
    $manifest = "$work/complete.json"
    $library = if ($IsWindows) { 'famisoc_model.dll' } else { 'libfamisoc_model.so' }
    $builtLibrary = "$training/bin/$library"
    if (Test-Path $manifest) {
        $saved = Get-Content $manifest -Raw | ConvertFrom-Json
        if ($saved.key -eq $key -and (Test-Path $builtLibrary) -and
            (Get-FileHash $builtLibrary).Hash -eq $saved.library_sha256) {
            Write-Host "PGO cache: $work"
            Invoke-CMake --install $model --config Release --prefix "$native/app"
            return
        }
    }
    # A failed run gets a fresh profile directory; never merge stale counters.
    $profile = "$profile/$([Guid]::NewGuid().ToString('N'))"
    $options = @('-DCMAKE_BUILD_TYPE=Release', "-DCMAKE_PREFIX_PATH=$prefix", "-DRTL_DIR=$RtlDirectory",
        "-DMODEL_THREADS=$VerilatorThreads", '-DSIMULATOR_FAST_MODEL=ON', '-DSIMULATOR_LTO=ON',
        "-DSIMULATOR_PROFILE_DIR=$profile")
    if ($IsWindows) { $options += @('-A', 'x64') }
    $timer = [Diagnostics.Stopwatch]::StartNew()
    Invoke-CMake -S "$repo/native" -B $model @options -DSIMULATOR_PGO=GENERATE
    Invoke-CMake --build $model --config Release --parallel $jobs
    Invoke-CMake --install $model --config Release --prefix $training
    New-Item -ItemType Directory -Force "$training/bin" | Out-Null
    Copy-Item "$native/app/bin/$exeName" "$training/bin/$exeName" -Force
    if ($IsWindows) {
        Copy-Item "$prefix/bin/SDL3.dll" "$training/bin/SDL3.dll" -Force
        # The instrumentation runtime ships beside the selected MSVC compiler.
        $runtime = @(Get-ChildItem -LiteralPath (Split-Path $compiler) -Filter 'pgort*.dll')
        if (!$runtime) { throw "MSVC PGO runtime missing beside $compiler" }
        $runtime | Copy-Item -Destination "$training/bin" -Force
        # MSVC writes counters beside the loaded DLL, even with an absolute PGD.
        # Only remove this training directory's generated counters on retry.
        Get-ChildItem -LiteralPath "$training/bin" -Filter '*.pgc' |
            ForEach-Object { Remove-Item -LiteralPath $_.FullName }
    }
    $generateSeconds = $timer.Elapsed.TotalSeconds
    $timer.Restart()
    & python "$PSScriptRoot/native-optimization-fixtures.py" "$work/roms"
    if ($LASTEXITCODE -ne 0) { throw 'PGO ROM generation failed' }
    $trainExe = "$training/bin/$exeName"
    & $trainExe --self-test
    if ($LASTEXITCODE -ne 0) { throw 'Instrumented model self-test failed' }
    & $trainExe --benchmark --warmup 0 --seconds 1 --repeat 1
    if ($LASTEXITCODE -ne 0) { throw 'PGO background training failed' }
    foreach ($rom in Get-ChildItem "$work/roms" -Filter '*.nes' | Sort-Object Name) {
        & $trainExe --benchmark --rom $rom.FullName --warmup 0 --seconds 1 --repeat 1
        if ($LASTEXITCODE -ne 0) { throw "PGO training failed: $($rom.Name)" }
    }
    $pattern = if ($IsWindows) { '*.pgc' } else { '*.gcda' }
    if ($IsWindows) {
        Get-ChildItem -LiteralPath "$training/bin" -Filter '*.pgc' |
            Copy-Item -Destination $profile -Force
    }
    $profiles = @(Get-ChildItem -LiteralPath $profile -Recurse -Filter $pattern | Where-Object Length -GT 0)
    if (!$profiles) { throw "Training produced no $pattern files in $profile" }
    $trainSeconds = $timer.Elapsed.TotalSeconds
    $timer.Restart()
    # Reuse the build directory: GCC profile filenames include object paths.
    Invoke-CMake -S "$repo/native" -B $model @options -DSIMULATOR_PGO=USE
    Invoke-CMake --build $model --config Release --parallel $jobs
    Invoke-CMake --install $model --config Release --prefix $training
    & $trainExe --self-test
    if ($LASTEXITCODE -ne 0) { throw 'PGO optimized model self-test failed' }
    $record = @{ key=$key; library_sha256=(Get-FileHash $builtLibrary).Hash; profile_files=$profiles.Count;
        generate_s=$generateSeconds; training_s=$trainSeconds; optimize_s=$timer.Elapsed.TotalSeconds;
        compiler=$compiler; model_threads=$VerilatorThreads; training_sim_s=5;
        rom_sha256=@(Get-ChildItem "$work/roms" -Filter '*.nes' | Get-FileHash | Select-Object Path,Hash) }
    $record | ConvertTo-Json -Depth 5 | Set-Content $manifest
    Invoke-CMake --install $model --config Release --prefix "$native/app"
    Write-Host "PGO ready: $manifest"
} finally { $lock.Dispose() }
