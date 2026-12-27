param(
    [ValidateSet("Debug", "Release")]
    [string]$Configuration = "Release"
)

$ErrorActionPreference = "Stop"
$RepoRoot = Resolve-Path (Join-Path $PSScriptRoot "..")
Push-Location $RepoRoot
try {
    $CargoArgs = @("build", "--locked", "-p", "wedged-ffi")
    $ProfileDir = "debug"
    if ($Configuration -eq "Release") {
        $CargoArgs += "--release"
        $ProfileDir = "release"
    }

    Write-Host "[Wedged] Building wedged-ffi ($Configuration)..." -ForegroundColor Cyan
    & cargo @CargoArgs
    if ($LASTEXITCODE -ne 0) { throw "cargo build failed with exit code $LASTEXITCODE" }

    $Metadata = cargo metadata --locked --no-deps --format-version 1 | ConvertFrom-Json
    if ($LASTEXITCODE -ne 0) { throw "cargo metadata failed with exit code $LASTEXITCODE" }
    $DllPath = Join-Path $Metadata.target_directory "$ProfileDir\wedged_ffi.dll"
    if (-not (Test-Path $DllPath)) { throw "Missing compiled DLL: $DllPath" }

    $NativeOut = Join-Path $RepoRoot "apps\windows\Wedged.WinUI\Native"
    $BindingsOut = Join-Path $RepoRoot "apps\windows\Wedged.WinUI\Bridge\Generated"
    New-Item -ItemType Directory -Force -Path $NativeOut, $BindingsOut | Out-Null

    Write-Host "[Wedged] Generating C# [LibraryImport] UniFFI bindings..." -ForegroundColor Cyan
    & uniffi-bindgen-cs --no-format --library $DllPath --config (Join-Path $RepoRoot "crates\wedged-ffi\uniffi.toml") --out-dir $BindingsOut
    if ($LASTEXITCODE -ne 0) { throw "uniffi-bindgen-cs failed with exit code $LASTEXITCODE" }

    # Pin formatting independently of any globally installed CSharpier version.
    $Source = Join-Path $BindingsOut "wedged_ffi.cs"
    $Code = [IO.File]::ReadAllText($Source).Replace("`r`n", "`n") -replace '(?m)[ \t]+$', ''
    if ($Code -notmatch '#if NET8_0_OR_GREATER\s+\[LibraryImport\("wedged_ffi"\)\]') {
        throw "Expected source-generated LibraryImport bindings for .NET 11"
    }
    [IO.File]::WriteAllText($Source, ($Code.TrimEnd() -replace '\n{3,}', "`n`n") + "`n")
    Copy-Item -Force $DllPath (Join-Path $NativeOut "wedged_ffi.dll")

    Write-Host "[Wedged] Rust FFI & C# bindings ready." -ForegroundColor Green
}
finally {
    Pop-Location
}
