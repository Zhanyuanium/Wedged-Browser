#!/usr/bin/env bash
set -euo pipefail

usage() {
    echo "Usage: $0 [--debug | --release] [--macos-only]"
    echo "Build arm64 macOS, iOS and iOS Simulator slices (release by default)."
    echo "Install Rust targets with: rustup target add aarch64-apple-darwin aarch64-apple-ios aarch64-apple-ios-sim"
}

profile=release
targets=(aarch64-apple-darwin aarch64-apple-ios aarch64-apple-ios-sim)
for arg in "$@"; do
    case "$arg" in
        --debug) profile=debug ;;
        --release) profile=release ;;
        --macos-only) targets=(aarch64-apple-darwin) ;;
        -h|--help) usage; exit 0 ;;
        *) usage >&2; exit 2 ;;
    esac
done

if [[ $(uname -s) != Darwin ]] || ! command -v xcodebuild >/dev/null; then
    echo "Building WedgedFFI.xcframework requires macOS with Xcode." >&2
    exit 1
fi

cd "$(dirname "$0")/.."
target_dir=${CARGO_TARGET_DIR:-"$PWD/target"}
[[ $target_dir == /* ]] || target_dir="$PWD/$target_dir"
export MACOSX_DEPLOYMENT_TARGET=27.0 IPHONEOS_DEPLOYMENT_TARGET=27.0
package="$PWD/apps/apple/Packages/WedgedAppleCore"
artifacts="$package/Artifacts"
sources="$package/Sources/WedgedFFI/Generated"
mkdir -p "$artifacts"
stage=$(mktemp -d "$artifacts/.wedged-ffi.XXXXXX")
trap 'rm -rf "$stage"' EXIT

build=(cargo build --locked -p wedged-ffi --lib --target-dir "$target_dir")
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
cargo run --locked -p wedged-ffi --features cli --bin uniffi-bindgen -- \
    generate --library "$target_dir/aarch64-apple-darwin/$profile/libwedged_ffi.dylib" \
    --language swift --no-format --metadata-no-deps --out-dir "$stage"
mkdir "$headers"
mv "$stage/WedgedFFI_C.h" "$headers/"
mv "$stage/WedgedFFI_C.modulemap" "$headers/module.modulemap"

# Verify the generated Swift wrapper can import the packaged Clang module.
xcrun --sdk macosx swiftc -swift-version 6 -strict-concurrency=complete -typecheck -module-name WedgedFFI -I "$headers" "$stage/WedgedFFI.swift"
xcodebuild -create-xcframework "${libraries[@]}" -output "$stage/WedgedFFI.xcframework"
mkdir -p "$sources"
if [[ -d "$artifacts/WedgedFFI.xcframework" ]]; then
    mv "$artifacts/WedgedFFI.xcframework" "$stage/previous.xcframework"
fi
mv "$stage/WedgedFFI.xcframework" "$artifacts/"
mv "$stage/WedgedFFI.swift" "$sources/"
echo "[Wedged] XCFramework in $artifacts and Swift bindings in $sources."
