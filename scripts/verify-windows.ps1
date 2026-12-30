param(
    [switch]$SkipRustBindings
)

$ErrorActionPreference = "Stop"
$RepoRoot = Resolve-Path (Join-Path $PSScriptRoot "..")
$WinAppRoot = Join-Path $RepoRoot "apps\windows\Wedged.WinUI"
$ProjectPath = Join-Path $WinAppRoot "Wedged.WinUI.csproj"

Push-Location $RepoRoot
try {
    $DllPath = Join-Path $WinAppRoot "Native\wedged_ffi.dll"
    $BindingsPath = Join-Path $WinAppRoot "Bridge\Generated\wedged_ffi.cs"
    if (-not $SkipRustBindings -and (-not (Test-Path -LiteralPath $DllPath) -or -not (Test-Path -LiteralPath $BindingsPath))) {
        Write-Host "[Wedged][Windows] Missing FFI artifacts; generating Debug Rust bindings..." -ForegroundColor Cyan
        & (Join-Path $PSScriptRoot "build-rust-and-bindings.ps1") -Configuration Debug
    }

    Write-Host "[Wedged][Windows] Building Wedged.WinUI (x64 Debug)..." -ForegroundColor Cyan
    & dotnet build $ProjectPath -c Debug -p:Platform=x64 -p:RuntimeIdentifier=win-x64 -nologo
    if ($LASTEXITCODE -ne 0) {
        throw "Wedged.WinUI x64 Debug build failed with exit code $LASTEXITCODE."
    }

    Write-Host "[Wedged][Windows] Running static Kill List scan..." -ForegroundColor Cyan
    $SourceFiles = Get-ChildItem -LiteralPath $WinAppRoot -Recurse -File -Include *.xaml, *.cs, *.resw |
        Where-Object { $_.FullName -notmatch '\\(bin|obj)\\' -and $_.FullName -notmatch '\\Bridge\\Generated\\' }

    $Violations = New-Object System.Collections.Generic.List[string]
    $DeprecatedLocalProjectPattern = 'Authorize\s+(?:Local|Parent\s+Folder|Folder)|AuthorizeFolderBanner|OnAuthorizeParentFolder|授权本地|本地文件与项目|本地项目'
    $GlyphPseudoIconPattern = '<(?:\w+:)?(?:Button|RepeatButton|ToggleButton|AppBarButton|MenuFlyoutItem)\b[^>]*\b(?:Content|Text)\s*=\s*"(?:[×✕✖⋯☰←→↑↓↻⟳⚙]|\.{3}|•••)"'

    foreach ($Hit in ($SourceFiles | Select-String -Pattern $DeprecatedLocalProjectPattern)) {
        $Violations.Add("[Deprecated Local-Project UI] $($Hit.Path):$($Hit.LineNumber): $($Hit.Line.Trim())")
    }
    $XamlFiles = $SourceFiles | Where-Object { $_.Extension -eq ".xaml" }
    if ($XamlFiles) {
        foreach ($Hit in ($XamlFiles | Select-String -Pattern $GlyphPseudoIconPattern)) {
            $Violations.Add("[Character Pseudo-Icon] $($Hit.Path):$($Hit.LineNumber): $($Hit.Line.Trim())")
        }
    }

    if ($Violations.Count -gt 0) {
        Write-Host "[Wedged][Windows] FAIL: Kill List residue detected ($($Violations.Count) hits):" -ForegroundColor Red
        $Violations | ForEach-Object { Write-Host "  $_" -ForegroundColor Red }
        throw "Windows Kill List gate failed."
    }

    Write-Host "[Wedged][Windows] PASS: x64 Debug build and Kill List gate green." -ForegroundColor Green
}
finally {
    Pop-Location
}
