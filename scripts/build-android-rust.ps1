# Requires cargo-ndk and rustup target add aarch64-linux-android
# (also x86_64-linux-android for -IncludeX86_64).
param(
    [ValidateSet("Debug", "Release")]
    [string]$Configuration = "Release",
    [switch]$IncludeX86_64,
    [switch]$StoreCompliant,
    [string]$OutLibsDir = "$PSScriptRoot/../apps/android/app/src/main/jniLibs",
    [string]$OutBindingsDir = "$PSScriptRoot/../apps/android/app/src/main/java"
)

$ErrorActionPreference = "Stop"
if (-not (Get-Command cargo-ndk -ErrorAction SilentlyContinue)) {
    throw "Install cargo-ndk with 'cargo install cargo-ndk'."
}

$Sdk = $env:ANDROID_HOME
if (-not $Sdk -and $env:LOCALAPPDATA) {
    $Sdk = Join-Path $env:LOCALAPPDATA "Android/Sdk"
}
if (-not $Sdk -or -not (Test-Path -LiteralPath "$Sdk/ndk" -PathType Container)) {
    throw "Set ANDROID_HOME to an Android SDK with a side-by-side NDK for API 37."
}
$Ndk = Get-ChildItem -LiteralPath "$Sdk/ndk" -Directory |
    Where-Object { ($_.Name -as [version]) -and (Test-Path -LiteralPath "$($_.FullName)/source.properties") } |
    Sort-Object { [version]$_.Name } -Descending |
    Select-Object -First 1
if (-not $Ndk -or (Get-Content -Raw "$($Ndk.FullName)/meta/platforms.json" | ConvertFrom-Json).max -lt 37) {
    throw "Install an NDK supporting API 37 under $Sdk/ndk."
}

# Resolve caller-relative overrides before changing to the workspace.
$OutLibsDir = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($OutLibsDir)
$OutBindingsDir = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($OutBindingsDir)
$NdkArgs = @("-t", "arm64-v8a", "--platform", "37", "-o", $OutLibsDir)
if ($IncludeX86_64) { $NdkArgs += @("-t", "x86_64") }
$BuildArgs = @("build", "-p", "wedged-ffi", "--lib", "--locked")
$BindgenArgs = @("run", "--locked", "-p", "wedged-ffi")
$TrackLabel = "DirectDist"
if ($StoreCompliant) {
    $BuildArgs += "--no-default-features"
    $BindgenArgs += "--no-default-features"
    $TrackLabel = "StoreCompliant"
}
$BindgenArgs += @("--features", "cli", "--bin", "uniffi-bindgen", "--")
if ($Configuration -eq "Release") {
    # UniFFI reads ELF .symtab before Android packaging strips the library.
    $BuildArgs += @("--release", "--config", "profile.release.strip=false")
}

$PreviousNdk = $env:ANDROID_NDK_HOME
$PreviousPanicHook = $env:CARGO_NDK_NO_PANIC_HOOK
Push-Location "$PSScriptRoot/.."
try {
    $env:ANDROID_NDK_HOME = $Ndk.FullName
    # cargo-ndk's panic report otherwise dumps the process environment.
    $env:CARGO_NDK_NO_PANIC_HOOK = "1"
    Write-Host "[Wedged] Building Android libraries ($Configuration, $TrackLabel, NDK $($Ndk.Name), API 37)..."
    & cargo ndk @NdkArgs @BuildArgs
    if ($LASTEXITCODE -ne 0) { throw "cargo ndk failed with exit code $LASTEXITCODE" }

    $Library = Join-Path $OutLibsDir "arm64-v8a/libwedged_ffi.so"
    & cargo @BindgenArgs `
        generate --library $Library --language kotlin --no-format --metadata-no-deps --out-dir $OutBindingsDir
    if ($LASTEXITCODE -ne 0) { throw "Kotlin binding generation failed with exit code $LASTEXITCODE" }

    if ($StoreCompliant) {
        $GeneratedKotlin = Join-Path $OutBindingsDir "app/doubao/wedged/ffi/wedged_ffi.kt"
        if (Test-Path -LiteralPath $GeneratedKotlin) {
            $KotlinText = [IO.File]::ReadAllText($GeneratedKotlin)
            if ($KotlinText -match 'install_extension_package|installExtensionPackage|Cr24') {
                throw "STORE_COMPLIANT gate failed: prohibited extension installer symbols found in $GeneratedKotlin."
            }
        }
        $Abis = @("arm64-v8a")
        if ($IncludeX86_64) { $Abis += "x86_64" }
        foreach ($Abi in $Abis) {
            $SoPath = Join-Path $OutLibsDir "$Abi/libwedged_ffi.so"
            $SoText = [Text.Encoding]::GetEncoding(28591).GetString([IO.File]::ReadAllBytes($SoPath))
            if ($SoText -match 'install_extension_package|Cr24') {
                throw "STORE_COMPLIANT gate failed: prohibited symbols/strings found in $SoPath."
            }
        }
    }

    Write-Host "[Wedged] ($TrackLabel) Android libraries in $OutLibsDir and Kotlin bindings in $OutBindingsDir."
}
finally {
    $env:ANDROID_NDK_HOME = $PreviousNdk
    $env:CARGO_NDK_NO_PANIC_HOOK = $PreviousPanicHook
    Pop-Location
}
