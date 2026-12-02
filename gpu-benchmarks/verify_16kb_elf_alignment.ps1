<#
.SYNOPSIS
    Verifies Android 15+ 16 KB ELF PT_LOAD page alignment (`align 2**14` = 16,384 bytes)
    for all compiled arm64-v8a binaries in `gpu-benchmarks/out/arm64-v8a/{mnn,llamacpp}`
    and optionally inside `app/build/outputs/apk/debug/app-debug.apk`.
#>
[CmdletBinding()]
param(
    [string]$NdkPath = "$env:LOCALAPPDATA\Android\Sdk\ndk\30.0.16248370",
    [string]$RepoRoot = "",
    [switch]$IncludeApk
)

$ErrorActionPreference = "Stop"
if ([string]::IsNullOrWhiteSpace($RepoRoot)) {
    $RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
}

$objdump = Join-Path $NdkPath "toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-objdump.exe"
if (-not (Test-Path $objdump)) { throw "llvm-objdump.exe not found at: $objdump" }

function Test-ElfAlignment {
    param([string]$FilePath, [string]$Group)
    $out = & $objdump -p $FilePath 2>$null
    $loads = $out | Where-Object { $_ -match '^\s*LOAD\s+' }
    if (-not $loads) {
        return [PSCustomObject]@{ Group=$Group; File=(Split-Path $FilePath -Leaf); SizeMB=[math]::Round((Get-Item $FilePath).Length/1MB,2); LoadSegments=0; MinAlign="N/A"; Compliant=$false }
    }
    $minPower = 99
    foreach ($line in $loads) {
        if ($line -match 'align\s+2\*\*(\d+)') {
            $p = [int]$Matches[1]
            if ($p -lt $minPower) { $minPower = $p }
        } else {
            $minPower = 0
        }
    }
    [PSCustomObject]@{
        Group        = $Group
        File         = Split-Path $FilePath -Leaf
        SizeMB       = [math]::Round((Get-Item $FilePath).Length / 1MB, 2)
        LoadSegments = ($loads | Measure-Object).Count
        MinAlign     = "2**$minPower ($([math]::Pow(2, $minPower)) B)"
        Compliant    = ($minPower -ge 14)
    }
}

$results = New-Object System.Collections.Generic.List[object]

foreach ($sub in @("mnn", "llamacpp")) {
    $dir = Join-Path $RepoRoot "gpu-benchmarks\out\arm64-v8a\$sub"
    if (Test-Path $dir) {
        Get-ChildItem -Path $dir -File | ForEach-Object {
            $results.Add((Test-ElfAlignment -FilePath $_.FullName -Group $sub))
        }
    }
}

if ($IncludeApk) {
    $apk = Join-Path $RepoRoot "app\build\outputs\apk\debug\app-debug.apk"
    if (Test-Path $apk) {
        Add-Type -AssemblyName System.IO.Compression.FileSystem
        $tmpApk = Join-Path $env:TEMP "scanocr_apk_elf_check"
        Remove-Item -Recurse -Force $tmpApk -ErrorAction SilentlyContinue
        $zip = [System.IO.Compression.ZipFile]::OpenRead($apk)
        try {
            New-Item -ItemType Directory -Force -Path $tmpApk | Out-Null
            foreach ($entry in $zip.Entries) {
                if ($entry.FullName -like "lib/arm64-v8a/*.so") {
                    $dest = Join-Path $tmpApk (Split-Path $entry.FullName -Leaf)
                    [System.IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $dest, $true)
                    $results.Add((Test-ElfAlignment -FilePath $dest -Group "apk(arm64)"))
                }
            }
        } finally {
            $zip.Dispose()
            Remove-Item -Recurse -Force $tmpApk -ErrorAction SilentlyContinue
        }
    }
}

$results | Format-Table -AutoSize
$failed = $results | Where-Object { -not $_.Compliant }
Write-Host ("Total inspected: {0} | 16 KB Compliant: {1} | Non-Compliant: {2}" -f $results.Count, ($results.Count - $failed.Count), $failed.Count)
if ($failed.Count -gt 0) {
    exit 1
}
