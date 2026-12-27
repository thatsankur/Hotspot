#!/usr/bin/env sh
set -eu
cd "$(dirname "$0")"
checkout=.dependencies/veepin
revision=9a7c1624b3e0e753f0247827c7f60f9bac311be9
if [ ! -f "$checkout/.wgrelay-patched" ]; then
    mkdir -p .dependencies
    if [ ! -d "$checkout/.git" ]; then
        git init -q "$checkout"
        git -C "$checkout" remote add origin https://github.com/xen0bit/veepin.git
    fi
    git -C "$checkout" fetch --depth=1 origin "$revision"
    git -C "$checkout" checkout -q --detach "$revision"
    git -C "$checkout" apply "$(pwd)/openvpn-userspace.patch"
    touch "$checkout/.wgrelay-patched"
fi
if [ ! -f "$checkout/.wgrelay-client-patched" ]; then
    git -C "$checkout" apply "$(pwd)/openvpn-client-userspace.patch"
    touch "$checkout/.wgrelay-client-patched"
fi
