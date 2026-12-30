$ErrorActionPreference = "Stop"
Add-Type -AssemblyName System.IO.Compression.FileSystem

$RepoRoot = Resolve-Path (Join-Path $PSScriptRoot "..")
$AndroidRoot = Join-Path $RepoRoot "apps\android"
$IsWinHost = ($env:OS -eq "Windows_NT")
$Gradlew = Join-Path $AndroidRoot $(if ($IsWinHost) { "gradlew.bat" } else { "gradlew" })

function Invoke-GradleGate([string]$Label, [string[]]$Tasks) {
    Write-Host "[Wedged][Android] $Label..." -ForegroundColor Cyan
    & $Gradlew @Tasks --console=plain
    if ($LASTEXITCODE -ne 0) {
        throw "$Label failed with exit code $LASTEXITCODE."
    }
}

Push-Location $AndroidRoot
try {
    Invoke-GradleGate "Running dual-flavor unit tests (directDist & storeCompliant)" @(
        "testDirectDistDebugUnitTest",
        "testStoreCompliantDebugUnitTest"
    )
    Invoke-GradleGate "Building dual-flavor Debug APKs (directDist & storeCompliant)" @(
        "assembleDirectDistDebug",
        "assembleStoreCompliantDebug"
    )

    Write-Host "[Wedged][Android] Running source & APK Kill List + Play [STORE-GATE] scan..." -ForegroundColor Cyan
    $Violations = New-Object System.Collections.Generic.List[string]

    $MainDir = Join-Path $AndroidRoot "app\src\main"
    $StoreDir = Join-Path $AndroidRoot "app\src\storeCompliant"
    $UiDir = Join-Path $MainDir "kotlin\app\doubao\wedged\ui"
    $ResDir = Join-Path $MainDir "res"

    $StoreSourceFiles = Get-ChildItem -LiteralPath $MainDir, $StoreDir -Recurse -File -Include *.kt, *.xml
    $DeprecatedMenuPattern = 'Authorize\s+(?:Local|Parent\s+Folder|Folder|this\s+project)|ProjectsPanel|本地文件与项目|本地项目|授权本地'
    foreach ($Hit in ($StoreSourceFiles | Select-String -Pattern $DeprecatedMenuPattern)) {
        $Violations.Add("[Deprecated Local-Project UI] $($Hit.Path):$($Hit.LineNumber): $($Hit.Line.Trim())")
    }

    $UiFiles = Get-ChildItem -LiteralPath $UiDir, $ResDir -Recurse -File -Include *.kt, *.xml -ErrorAction SilentlyContinue
    $GlyphPseudoIconPattern = 'Text\(\s*"(?:[×✕✖⋯☰←→↑↓↻⟳⚙★☆🔍🔒⚠]|\.{3}|•••)"\s*[,\)]'
    if ($UiFiles) {
        foreach ($Hit in ($UiFiles | Select-String -Pattern $GlyphPseudoIconPattern)) {
            $Violations.Add("[UI Character Pseudo-Icon] $($Hit.Path):$($Hit.LineNumber): $($Hit.Line.Trim())")
        }
    }

    $StoreLeakSourcePattern = 'clients2\.google\.com|googleusercontent\.com|gvt1\.com|update2/crx|supportsRemoteInstall\s*=\s*true|localImportsOnly\s*=\s*false|install_extension_package|installExtensionPackage'
    foreach ($Hit in ($StoreSourceFiles | Select-String -Pattern $StoreLeakSourcePattern)) {
        $Violations.Add("[STORE-GATE Source Leak] $($Hit.Path):$($Hit.LineNumber): $($Hit.Line.Trim())")
    }

    $StoreApkDir = Join-Path $AndroidRoot "app\build\outputs\apk\storeCompliant\debug"
    $StoreApks = @(Get-ChildItem -LiteralPath $StoreApkDir -Filter *.apk -File -ErrorAction SilentlyContinue)
    if ($StoreApks.Count -eq 0) {
        throw "Missing storeCompliant APK under $StoreApkDir."
    }

    $Latin1 = [Text.Encoding]::GetEncoding(28591)
    $StoreLeakBinaryPattern = 'clients2\.google\.com|update2/crx|install_extension_package|installExtensionPackage|Cr24'
    foreach ($Apk in $StoreApks) {
        $Archive = [IO.Compression.ZipFile]::OpenRead($Apk.FullName)
        try {
            foreach ($Entry in $Archive.Entries) {
                if ($Entry.FullName -notmatch '^(?:classes\d*\.dex|lib/.+\.so)$') { continue }
                $Stream = $Entry.Open()
                $Mem = New-Object IO.MemoryStream
                try {
                    $Stream.CopyTo($Mem)
                    $BlobText = $Latin1.GetString($Mem.ToArray())
                    $Match = [regex]::Match($BlobText, $StoreLeakBinaryPattern)
                    if ($Match.Success) {
                        $Violations.Add("[STORE-GATE APK Binary Leak] $($Apk.Name)!$($Entry.FullName) matched '$($Match.Value)'")
                    }
                }
                finally {
                    $Mem.Dispose()
                    $Stream.Dispose()
                }
            }
        }
        finally {
            $Archive.Dispose()
        }
    }

    if ($Violations.Count -gt 0) {
        Write-Host "[Wedged][Android] FAIL: Kill List or Play [STORE-GATE] violations ($($Violations.Count) hits):" -ForegroundColor Red
        $Violations | ForEach-Object { Write-Host "  $_" -ForegroundColor Red }
        throw "Android verification gate failed."
    }

    Write-Host "[Wedged][Android] PASS: Dual-flavor tests, APKs, and Kill List / Play [STORE-GATE] green." -ForegroundColor Green
}
finally {
    Pop-Location
}
