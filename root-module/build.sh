#!/usr/bin/env bash
set -euo pipefail

cd -- "$(dirname -- "$0")"
output="${PWD}/build/syncclipboard-root-network.zip"
ndk=${ANDROID_NDK_HOME:-${ANDROID_HOME:?Set ANDROID_HOME or ANDROID_NDK_HOME}/ndk/28.2.13676358}
toolchain="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
stage=$(mktemp -d)
trap 'rm -rf -- "$stage"' EXIT
mkdir -p build "$stage/bin"
install -m 644 module/module.prop "$stage/module.prop"
install -m 644 ../LICENSE "$stage/LICENSE"
install -m 644 module/customize.sh "$stage/customize.sh"
install -m 755 module/service.sh "$stage/service.sh"

for arch in arm64 amd64; do
    case "$arch" in
        arm64) target=aarch64-linux-android ;;
        amd64) target=x86_64-linux-android ;;
    esac
    (cd daemon && CC="$toolchain/${target}29-clang" CGO_ENABLED=1 GOOS=android GOARCH="$arch" \
        go build -trimpath -tags netcgo -ldflags='-s -w' \
        -o "$stage/bin/syncclipboard-root-network-$arch" .)
done

(cd "$stage" && zip -q -r syncclipboard-root-network.zip module.prop customize.sh service.sh LICENSE bin)
mv -- "$stage/syncclipboard-root-network.zip" "$output"
printf '%s\n' "$output"
