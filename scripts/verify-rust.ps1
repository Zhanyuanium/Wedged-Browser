$ErrorActionPreference = "Stop"
$RepoRoot = Resolve-Path (Join-Path $PSScriptRoot "..")

function Invoke-Gate([string]$Label, [scriptblock]$Action) {
    Write-Host "[Wedged][Rust] $Label..." -ForegroundColor Cyan
    & $Action
    if ($LASTEXITCODE -ne 0) {
        throw "$Label failed with exit code $LASTEXITCODE."
    }
}

Push-Location $RepoRoot
try {
    Invoke-Gate "Workspace tests (cargo test --workspace)" {
        & cargo test --workspace
    }
    Invoke-Gate "STORE_COMPLIANT FFI tests (cargo test -p wedged-ffi --no-default-features)" {
        & cargo test -p wedged-ffi --no-default-features
    }
    Invoke-Gate "Clippy zero-warning lint gate (cargo clippy --workspace --all-targets -- -D warnings)" {
        & cargo clippy --workspace --all-targets -- -D warnings
    }
    Write-Host "[Wedged][Rust] PASS: All Rust verification gates green." -ForegroundColor Green
}
finally {
    Pop-Location
}
