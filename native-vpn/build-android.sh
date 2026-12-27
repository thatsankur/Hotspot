#!/usr/bin/env sh
set -eu
cd "$(dirname "$0")"
./prepare-openvpn.sh
go_bin=${WG_RELAY_GO:-go}
output=../app/src/main/jniLibs
build() {
    abi=$1
    arch=$2
    mkdir -p "$output/$abi"
    GOOS=linux GOARCH="$arch" CGO_ENABLED=0 GOARM=7 "$go_bin" build -trimpath \
        -ldflags='-s -w -buildid=' -o "$output/$abi/libwgrelayvpn.so" .
}
build arm64-v8a arm64
build armeabi-v7a arm
build x86_64 amd64
build x86 386
