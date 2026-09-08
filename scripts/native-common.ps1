#requires -Version 7.0
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
$repo = Split-Path -Parent $PSScriptRoot
$platform = if ($IsWindows) { 'windows-x64' } else { 'linux-x64' }
if ([System.Runtime.InteropServices.RuntimeInformation]::OSArchitecture -ne 'X64') { throw 'Native simulator currently supports x64 hosts' }
$native = Join-Path $repo "build/native/$platform"
# Zig atomically renames directories containing running build executables.
# Linux caches must therefore live on a Linux filesystem, including for /mnt
# checkouts under WSL (DrvFS rejects that rename while the executable is open).
$zigCache = "$native/zig-cache"
if (!$IsWindows) {
    $cacheRoot = if ($env:XDG_CACHE_HOME) { $env:XDG_CACHE_HOME } else { Join-Path $env:HOME '.cache' }
    $repoKey = [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData([Text.Encoding]::UTF8.GetBytes($repo))).Substring(0,16)
    $zigCache = Join-Path $cacheRoot "famisoc/$repoKey/$platform/zig"
}
$deps = Get-Content (Join-Path $PSScriptRoot 'native-deps.json') -Raw | ConvertFrom-Json
$prefix = Join-Path $native 'installed'
$jobs = [Math]::Min(12, [Environment]::ProcessorCount)
function Invoke-CMake { & cmake @args; if ($LASTEXITCODE -ne 0) { throw "CMake failed: $args" } }
function Prepare-Native {
    if ($IsWindows) {
        $vswhere = Join-Path ${env:ProgramFiles(x86)} 'Microsoft Visual Studio/Installer/vswhere.exe'
        if (!(Test-Path $vswhere)) { throw 'Install Visual Studio C++ Build Tools and Windows SDK' }
        $vs = & $vswhere -latest -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
        if (!$vs) { throw 'Visual Studio requires the Desktop development with C++ workload and Windows SDK' }
    }
    $download = Join-Path $repo 'build/native/downloads'
    New-Item -ItemType Directory -Force $download, "$native/src", $prefix | Out-Null
    $lockHash = (Get-FileHash (Join-Path $PSScriptRoot 'native-deps.json')).Hash
    $stamp = Join-Path $prefix 'dependencies.sha256'
    if ((Test-Path $stamp) -and (Get-Content $stamp) -eq $lockHash) { return }
    foreach ($name in @('verilator','sdl') + $(if ($IsWindows) { @('winflex') } else { @() })) {
        $d = $deps.$name
        $archive = Join-Path $download $d.archive
        if (!(Test-Path $archive)) { Invoke-WebRequest $d.url -OutFile $archive }
        if ((Get-FileHash $archive -Algorithm SHA256).Hash.ToLowerInvariant() -ne $d.sha256) { throw "Checksum mismatch: $archive" }
        if ($name -eq 'winflex') { Expand-Archive $archive "$native/winflex" -Force }
        else { & tar -xf $archive -C "$native/src" --exclude '*/test_regress/*' --exclude '*/android-project-ant/*' }
    }
    $options = @('-DCMAKE_BUILD_TYPE=Release', "-DCMAKE_INSTALL_PREFIX=$prefix", '-DOBJCACHE_ENABLED=OFF', "-DPython3_EXECUTABLE=$((Get-Command python).Source)")
    if ($IsWindows) { $options += @('-A','x64', "-DWIN_FLEX_BISON=$native/winflex", "-DCMAKE_CXX_FLAGS=/MP$jobs /EHsc") }
    Invoke-CMake -S "$native/src/$($deps.verilator.directory)" -B "$native/verilator-build" @options
    $previousVersion = $env:VERILATOR_SRC_VERSION
    try {
        $env:VERILATOR_SRC_VERSION = "v$($deps.verilator.version)"
        Invoke-CMake --build "$native/verilator-build" --config Release --parallel $jobs
    } finally { $env:VERILATOR_SRC_VERSION = $previousVersion }
    Invoke-CMake --install "$native/verilator-build" --config Release
    $options = @('-DCMAKE_BUILD_TYPE=Release', "-DCMAKE_INSTALL_PREFIX=$prefix", '-DSDL_TEST_LIBRARY=OFF', '-DSDL_TESTS=OFF', '-DSDL_EXAMPLES=OFF', '-DSDL_SHARED=ON', '-DSDL_STATIC=OFF')
    if ($IsWindows) { $options += @('-A','x64') }
    Invoke-CMake -S "$native/src/$($deps.sdl.directory)" -B "$native/sdl3-build" @options
    Invoke-CMake --build "$native/sdl3-build" --config Release --parallel $jobs
    Invoke-CMake --install "$native/sdl3-build" --config Release
    Set-Content $stamp $lockHash
}

