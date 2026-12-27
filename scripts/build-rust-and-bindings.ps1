param(
    [ValidateSet("Debug", "Release")]
    [string]$Configuration = "Release"
)

$ErrorActionPreference = "Stop"
$RepoRoot = Resolve-Path (Join-Path $PSScriptRoot "..")
Push-Location $RepoRoot
try {
    $CargoArgs = @("build", "-p", "wedged-ffi")
    $ProfileDir = "debug"
    if ($Configuration -eq "Release") {
        $CargoArgs += "--release"
        $ProfileDir = "release"
    }

    Write-Host "[Wedged] Building wedged-ffi ($Configuration)..." -ForegroundColor Cyan
    & cargo @CargoArgs
    if ($LASTEXITCODE -ne 0) { throw "cargo build failed with exit code $LASTEXITCODE" }

    $DllPath = Join-Path $RepoRoot "target\$ProfileDir\wedged_ffi.dll"
    if (-not (Test-Path $DllPath)) { throw "Missing compiled DLL: $DllPath" }

    $NativeOut = Join-Path $RepoRoot "apps\windows\Wedged.WinUI\Native"
    $BindingsOut = Join-Path $RepoRoot "apps\windows\Wedged.WinUI\Bridge\Generated"
    New-Item -ItemType Directory -Force -Path $NativeOut, $BindingsOut | Out-Null

    Copy-Item -Force $DllPath (Join-Path $NativeOut "wedged_ffi.dll")

    Write-Host "[Wedged] Generating C# [LibraryImport] UniFFI bindings..." -ForegroundColor Cyan
    & uniffi-bindgen-cs --library $DllPath --config (Join-Path $RepoRoot "crates\wedged-ffi\uniffi.toml") --out-dir $BindingsOut
    if ($LASTEXITCODE -ne 0) { throw "uniffi-bindgen-cs failed with exit code $LASTEXITCODE" }

    Write-Host "[Wedged] Rust FFI & C# bindings ready." -ForegroundColor Green
}
finally {
    Pop-Location
}
