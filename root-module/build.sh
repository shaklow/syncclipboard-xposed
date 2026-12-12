#!/usr/bin/env bash
set -euo pipefail

cd -- "$(dirname -- "$0")"
output="${PWD}/build/syncclipboard-root-network.zip"
ndk=${ANDROID_NDK_HOME:-${ANDROID_HOME:?Set ANDROID_HOME or ANDROID_NDK_HOME}/ndk/28.2.13676358}
toolchain="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
version=$(sed -n 's/^version=//p' module/module.prop)
stage=$(mktemp -d)
trap 'rm -rf -- "$stage"' EXIT
mkdir -p build "$stage/bin"
install -m 644 module/module.prop module/skip_mount module/customize.sh module/module-lib.sh \
    README.md CHANGELOG.md ../LICENSE -t "$stage"
install -m 755 module/service.sh module/action.sh module/uninstall.sh module/hotinstall.sh -t "$stage"

for arch in arm64 amd64; do
    case "$arch" in
        arm64) target=aarch64-linux-android ;;
        amd64) target=x86_64-linux-android ;;
    esac
    (cd daemon && CC="$toolchain/${target}29-clang" CGO_ENABLED=1 GOOS=android GOARCH="$arch" \
        go build -trimpath -tags netcgo,sqlite_omit_load_extension -ldflags="-s -w -X main.moduleVersion=$version" \
        -o "$stage/bin/syncclipboard-root-network-$arch" .)
done

sqlite_source=$(cd daemon && go list -m -f '{{.Dir}}' github.com/mattn/go-sqlite3)
install -m 644 "$sqlite_source/LICENSE" "$stage/LICENSE-sqlite3.txt"
websocket_source=$(cd daemon && go list -m -f '{{.Dir}}' github.com/coder/websocket)
install -m 644 "$websocket_source/LICENSE.txt" "$stage/LICENSE-coder-websocket.txt"

(cd "$stage" && zip -q -r syncclipboard-root-network.zip \
    module.prop skip_mount customize.sh module-lib.sh service.sh action.sh uninstall.sh hotinstall.sh \
    README.md CHANGELOG.md LICENSE LICENSE-coder-websocket.txt bin LICENSE-sqlite3.txt)
mv -- "$stage/syncclipboard-root-network.zip" "$output"
printf '%s\n' "$output"
