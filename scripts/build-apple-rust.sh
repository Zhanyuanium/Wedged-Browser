#!/usr/bin/env bash
set -euo pipefail

usage() {
    echo "Usage: $0 [--debug | --release] [--macos-only] [--store] [--artifacts-dir <dir>] [--sources-dir <dir>]"
    echo "Build arm64 macOS, iOS and iOS Simulator slices (release by default)."
    echo "Pass --store for STORE_COMPLIANT (--no-default-features) output under Artifacts/Store by default."
    echo "Install Rust targets with: rustup target add aarch64-apple-darwin aarch64-apple-ios aarch64-apple-ios-sim"
}

profile=release
store=0
artifacts_override=""
sources_override=""
targets=(aarch64-apple-darwin aarch64-apple-ios aarch64-apple-ios-sim)
while [[ $# -gt 0 ]]; do
    case "$1" in
        --debug) profile=debug; shift ;;
        --release) profile=release; shift ;;
        --macos-only) targets=(aarch64-apple-darwin); shift ;;
        --store) store=1; shift ;;
        --artifacts-dir)
            [[ $# -ge 2 ]] || { usage >&2; exit 2; }
            artifacts_override="$2"
            shift 2
            ;;
        --sources-dir)
            [[ $# -ge 2 ]] || { usage >&2; exit 2; }
            sources_override="$2"
            shift 2
            ;;
        -h|--help) usage; exit 0 ;;
        *) usage >&2; exit 2 ;;
    esac
done

resolve_dir() {
    case "$1" in
        /*) printf '%s\n' "$1" ;;
        *) printf '%s/%s\n' "$PWD" "$1" ;;
    esac
}
if [[ -n "$artifacts_override" ]]; then
    artifacts_override=$(resolve_dir "$artifacts_override")
fi
if [[ -n "$sources_override" ]]; then
    sources_override=$(resolve_dir "$sources_override")
fi

if [[ $(uname -s) != Darwin ]] || ! command -v xcodebuild >/dev/null; then
    echo "Building WedgedFFI.xcframework requires macOS with Xcode." >&2
    exit 1
fi

cd "$(dirname "$0")/.."
target_dir=${CARGO_TARGET_DIR:-"$PWD/target"}
[[ $target_dir == /* ]] || target_dir="$PWD/$target_dir"
export MACOSX_DEPLOYMENT_TARGET=27.0 IPHONEOS_DEPLOYMENT_TARGET=27.0
package="$PWD/apps/apple/Packages/WedgedAppleCore"
if [[ $store -eq 1 ]]; then
    artifacts="${artifacts_override:-$package/Artifacts/Store}"
    sources="${sources_override:-$package/Artifacts/Store/Generated}"
else
    artifacts="${artifacts_override:-$package/Artifacts}"
    sources="${sources_override:-$package/Sources/WedgedFFI/Generated}"
fi
mkdir -p "$artifacts"
stage=$(mktemp -d "$artifacts/.wedged-ffi.XXXXXX")
trap 'rm -rf "$stage"' EXIT

build=(cargo build --locked -p wedged-ffi --lib --target-dir "$target_dir")
bindgen=(cargo run --locked -p wedged-ffi)
if [[ $store -eq 1 ]]; then
    build+=(--no-default-features)
    bindgen+=(--no-default-features)
fi
bindgen+=(--features cli --bin uniffi-bindgen --)
if [[ $profile == release ]]; then
    # Keep the UniFFI metadata symbols available until binding generation.
    build+=(--release --config profile.release.strip=false)
fi

headers="$stage/Headers"
libraries=()
for target in "${targets[@]}"; do
    "${build[@]}" --target "$target"
    libraries+=(-library "$target_dir/$target/$profile/libwedged_ffi.a" -headers "$headers")
done

# All slices expose the same API. Read the macOS dylib once on the host.
"${bindgen[@]}" \
    generate --library "$target_dir/aarch64-apple-darwin/$profile/libwedged_ffi.dylib" \
    --language swift --no-format --metadata-no-deps --out-dir "$stage"
mkdir "$headers"
mv "$stage/WedgedFFI_C.h" "$headers/"
mv "$stage/WedgedFFI_C.modulemap" "$headers/module.modulemap"

if [[ $store -eq 1 ]]; then
    if grep -Eq 'install_extension_package|installExtensionPackage|Cr24' "$stage/WedgedFFI.swift" "$headers/WedgedFFI_C.h"; then
        echo "[Wedged] STORE_COMPLIANT gate failed: prohibited extension installer symbols found in generated Apple bindings." >&2
        exit 1
    fi
    for target in "${targets[@]}"; do
        if strings "$target_dir/$target/$profile/libwedged_ffi.a" | grep -Eq 'install_extension_package|Cr24'; then
            echo "[Wedged] STORE_COMPLIANT gate failed: prohibited symbols/strings found in $target libwedged_ffi.a." >&2
            exit 1
        fi
    done
fi

# Verify the generated Swift wrapper can import the packaged Clang module.
xcrun --sdk macosx swiftc -swift-version 6 -strict-concurrency=complete -typecheck -module-name WedgedFFI -I "$headers" "$stage/WedgedFFI.swift"
xcodebuild -create-xcframework "${libraries[@]}" -output "$stage/WedgedFFI.xcframework"
mkdir -p "$sources"
if [[ -d "$artifacts/WedgedFFI.xcframework" ]]; then
    mv "$artifacts/WedgedFFI.xcframework" "$stage/previous.xcframework"
fi
mv "$stage/WedgedFFI.xcframework" "$artifacts/"
mv "$stage/WedgedFFI.swift" "$sources/"
track="DirectDist"
if [[ $store -eq 1 ]]; then
    track="StoreCompliant"
fi
echo "[Wedged] ($track) XCFramework in $artifacts and Swift bindings in $sources."
