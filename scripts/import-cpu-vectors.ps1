# Mechanically extract a small, reproducible offline subset of the upstream
# NES (binary ADC/SBC even when D=1) single-instruction corpus.
$ErrorActionPreference = 'Stop'
$revision = '2f6980a2d95757486c7bee24355c360e40e2a224'
$count = 64
$opcodes = @'
00 01 05 06 08 09 0a 0d 0e 10 11 15 16 18 19 1d 1e
20 21 24 25 26 28 29 2a 2c 2d 2e 30 31 35 36 38 39 3d 3e
40 41 45 46 48 49 4a 4c 4d 4e 50 51 55 56 58 59 5d 5e
60 61 65 66 68 69 6a 6c 6d 6e 70 71 75 76 78 79 7d 7e
81 84 85 86 88 8a 8c 8d 8e 90 91 94 95 96 98 99 9a 9d
a0 a1 a2 a4 a5 a6 a8 a9 aa ac ad ae b0 b1 b4 b5 b6 b8 b9 ba bc bd be
c0 c1 c4 c5 c6 c8 c9 ca cc cd ce d0 d1 d5 d6 d8 d9 dd de
e0 e1 e4 e5 e6 e8 e9 ea ec ed ee f0 f1 f5 f6 f8 f9 fd fe
'@ -split '\s+' | Where-Object { $_ }
if ($opcodes.Count -ne 151) { throw 'Official opcode manifest must contain 151 entries' }
$destination = Join-Path $PSScriptRoot '../src/sim/resources/cpu/nes6502'
[System.IO.Directory]::CreateDirectory($destination) | Out-Null
$opcodes | ForEach-Object -Parallel {
    $opcode = $_
    $output = Join-Path $using:destination "$opcode.jsonl"
    if ((Test-Path -LiteralPath $output) -and ([System.IO.File]::ReadAllLines($output).Count -eq $using:count)) {
        return
    }
    $client = [System.Net.Http.HttpClient]::new()
    $reader = $null
    try {
        $url = "https://raw.githubusercontent.com/SingleStepTests/65x02/$using:revision/nes6502/v1/$opcode.json"
        $response = $null
        for ($attempt = 0; $attempt -lt 4 -and -not $response; $attempt++) {
            try { $response = $client.GetAsync($url, [System.Net.Http.HttpCompletionOption]::ResponseHeadersRead).GetAwaiter().GetResult() }
            catch { if ($attempt -eq 3) { throw }; Start-Sleep -Seconds 1 }
        }
        $response.EnsureSuccessStatusCode() | Out-Null
        $reader = [System.IO.StreamReader]::new($response.Content.ReadAsStream())
        # Stop reading as soon as the first count complete objects are available.
        # Track JSON string quoting so braces inside strings cannot split objects.
        $depth = 0; $quoted = $false; $escaped = $false
        $object = [System.Text.StringBuilder]::new()
        $lines = [System.Collections.Generic.List[string]]::new()
        while ($lines.Count -lt $using:count) {
            $next = $reader.Read()
            if ($next -eq -1) { throw "Truncated corpus for $opcode" }
            $char = [char]$next
            if ($depth -gt 0 -or $char -eq '{') { [void]$object.Append($char) }
            if ($quoted) {
                if ($escaped) { $escaped = $false }
                elseif ($char -eq '\') { $escaped = $true }
                elseif ($char -eq '"') { $quoted = $false }
            } elseif ($char -eq '"') { $quoted = $true }
            elseif ($char -eq '{') { $depth++ }
            elseif ($char -eq '}') {
                $depth--
                if ($depth -eq 0) {
                    $test = $object.ToString() | ConvertFrom-Json
                    $lines.Add(($test | ConvertTo-Json -Depth 20 -Compress))
                    [void]$object.Clear()
                }
            }
        }
        [System.IO.File]::WriteAllLines((Join-Path $using:destination "$opcode.jsonl"), $lines,
            [System.Text.UTF8Encoding]::new($false))
        Write-Output "$opcode : $($lines.Count) vectors"
    } finally {
        if ($reader) { $reader.Dispose() }
        $client.Dispose()
    }
} -ThrottleLimit 8
