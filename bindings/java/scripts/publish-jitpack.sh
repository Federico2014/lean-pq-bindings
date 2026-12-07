#!/bin/sh
# Install the JitPack artifact with the Linux and macOS natives, built from the checked-out revision.
set -eu

: "${GROUP:?JitPack Maven group is required}"
: "${ARTIFACT:?JitPack Maven artifact is required}"
: "${VERSION:?JitPack Maven version is required}"

script_dir=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd)
repo_dir=$(CDPATH='' cd -- "$script_dir/../../.." && pwd)
native_dir=$(mktemp -d)
trap 'rm -rf "$native_dir"' EXIT

cd "$repo_dir"
for platform in linux-x86_64 linux-aarch64 macos-universal; do
    sh "$script_dir/build-native.sh" "$platform" "$native_dir"
done
"$script_dir/../gradlew" -p "$script_dir/.." --no-daemon publishToMavenLocal \
    "-PjitpackGroup=$GROUP" "-PjitpackArtifact=$ARTIFACT" "-Pversion=$VERSION" \
    "-PleanPqNativeDir=$native_dir" "$@"
