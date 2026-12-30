#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$repo_root"

if [[ "$(uname -s)" != "Darwin" ]] || ! command -v xcodebuild >/dev/null 2>&1; then
    echo "[Wedged][Apple] verify-apple.sh requires macOS with Xcode command-line tools." >&2
    exit 1
fi

apple_root="$repo_root/apps/apple"
pkg_root="$apple_root/Packages/WedgedAppleCore"
direct_xcf="$pkg_root/Artifacts/WedgedFFI.xcframework"
store_xcf="$pkg_root/Artifacts/Store/WedgedFFI.xcframework"

if [[ ! -d "$direct_xcf" ]]; then
    echo "[Wedged][Apple] Building DirectDist WedgedFFI.xcframework..."
    "$repo_root/scripts/build-apple-rust.sh"
fi
if [[ ! -d "$store_xcf" ]]; then
    echo "[Wedged][Apple] Building StoreCompliant WedgedFFI.xcframework..."
    "$repo_root/scripts/build-apple-rust.sh" --store
fi

echo "[Wedged][Apple] Running SwiftPM tests (DirectDist & StoreCompliant)..."
(cd "$pkg_root" && WEDGED_DISTRIBUTION=direct swift test)
(cd "$pkg_root" && WEDGED_DISTRIBUTION=store swift test)

if command -v xcodegen >/dev/null 2>&1 || [[ ! -d "$apple_root/Wedged.xcodeproj" ]]; then
    echo "[Wedged][Apple] Generating Xcode project via XcodeGen..."
    (cd "$apple_root" && xcodegen generate)
fi

derived_direct="$apple_root/DerivedData/VerifyDirect"
derived_store="$apple_root/DerivedData/VerifyStore"
rm -rf "$derived_store"

echo "[Wedged][Apple] Building DirectDist targets (WedgedMacDirect & WedgediOSDirect)..."
WEDGED_DISTRIBUTION=direct xcodebuild \
    -project "$apple_root/Wedged.xcodeproj" \
    -scheme WedgedMacDirect \
    -configuration Release \
    -derivedDataPath "$derived_direct" \
    CODE_SIGNING_ALLOWED=NO \
    build
WEDGED_DISTRIBUTION=direct xcodebuild \
    -project "$apple_root/Wedged.xcodeproj" \
    -scheme WedgediOSDirect \
    -configuration Release \
    -destination "generic/platform=iOS" \
    -derivedDataPath "$derived_direct" \
    CODE_SIGNING_ALLOWED=NO \
    build

echo "[Wedged][Apple] Building StoreCompliant targets (WedgedMac & WedgediOS, Store config)..."
WEDGED_DISTRIBUTION=store xcodebuild \
    -project "$apple_root/Wedged.xcodeproj" \
    -scheme WedgedMac \
    -configuration Store \
    -derivedDataPath "$derived_store" \
    CODE_SIGNING_ALLOWED=NO \
    build
WEDGED_DISTRIBUTION=store xcodebuild \
    -project "$apple_root/Wedged.xcodeproj" \
    -scheme WedgediOS \
    -configuration Store \
    -destination "generic/platform=iOS" \
    -derivedDataPath "$derived_store" \
    CODE_SIGNING_ALLOWED=NO \
    build

echo "[Wedged][Apple] Running source Kill List scan..."
violations=0
scan_dirs=(
    "$apple_root/WedgedMac"
    "$apple_root/WedgediOS"
    "$apple_root/WedgedMacShare"
    "$pkg_root/Sources"
)

if grep -RInE \
    --include='*.swift' \
    --exclude-dir='Generated' \
    --exclude-dir='Artifacts' \
    --exclude-dir='Tests' \
    'Authorize Local|Authorize Parent Folder|Local Projects|本地文件与项目|本地项目|授权本地' \
    "${scan_dirs[@]}"; then
    echo "[Wedged][Apple] FAIL: Deprecated local-project UI strings detected above." >&2
    violations=1
fi

if grep -RInE \
    --include='*.swift' \
    --exclude-dir='Generated' \
    --exclude-dir='Artifacts' \
    --exclude-dir='Tests' \
    '(Text|Button)\([[:space:]]*"([×✕✖⋯☰←→↑↓↻⟳⚙]|\.\.\.|•••)"[[:space:]]*[,\)]' \
    "${scan_dirs[@]}"; then
    echo "[Wedged][Apple] FAIL: Character pseudo-icon regression detected above." >&2
    violations=1
fi

echo "[Wedged][Apple] Scanning Store Mach-O binaries via nm & strings..."
store_bins=(
    "$derived_store/Build/Products/Store/Wedged.app/Contents/MacOS/Wedged"
    "$derived_store/Build/Products/Store/Wedged.app/Contents/PlugIns/WedgedMacShare.appex/Contents/MacOS/WedgedMacShare"
    "$derived_store/Build/Products/Store-iphoneos/Wedged.app/Wedged"
)

# ObjC adds a separator before public names (CLASS_$_WKWebView,
# METHODS_WKDownloadDelegate). Private names retain their own underscore
# (CLASS_$__WKInspector, METHODS__WK...) or start a symbol/selector.
store_pattern='((^|[^[:alpha:]$])_WK[[:alnum:]_]*|_WKInspector|_inspector|[Dd]eveloperExtrasEnabled|install_extension_package|installExtensionPackage|Cr24|clients2\.google\.com)'
for bin in "${store_bins[@]}"; do
    if [[ ! -f "$bin" ]]; then
        echo "[Wedged][Apple] FAIL: Expected Store Mach-O binary missing: $bin" >&2
        exit 1
    fi
    if nm -a "$bin" | grep -E "$store_pattern"; then
        echo "[Wedged][Apple] FAIL: Prohibited symbols found via nm in Store binary: $bin" >&2
        violations=1
    fi
    if strings -a "$bin" | grep -E "$store_pattern"; then
        echo "[Wedged][Apple] FAIL: Prohibited strings/selectors found in Store binary: $bin" >&2
        violations=1
    fi
done

if [[ "$violations" -ne 0 ]]; then
    echo "[Wedged][Apple] FAIL: Kill List or MAS [STORE-GATE] verification failed." >&2
    exit 1
fi

echo "[Wedged][Apple] PASS: Swift tests, Direct/Store builds, and Kill List / MAS [STORE-GATE] green."
