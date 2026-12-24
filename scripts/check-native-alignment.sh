#!/usr/bin/env bash
set -euo pipefail

apk=${1:?Usage: check-native-alignment.sh APK}
readelf=${READELF:-readelf}
work=$(mktemp -d)
trap 'rm -r -- "$work"' EXIT
unzip -q "$apk" 'lib/*/*.so' -d "$work"
for abi in arm64-v8a armeabi-v7a x86 x86_64; do
    test -f "$work/lib/$abi/libsherpa-onnx-jni.so"
    test -f "$work/lib/$abi/libonnxruntime.so"
    test -f "$work/lib/$abi/libcaption-rbt3.so"
done

for library in "$work"/lib/*/*.so; do
    count=0
    while read -r alignment; do
        count=$((count + 1))
        if (( alignment < 0x4000 )); then
            echo "${library#"$work"/}: unaligned ELF LOAD segment ($alignment)" >&2
            exit 1
        fi
    done < <("$readelf" --program-headers --wide "$library" | awk '$1 == "LOAD" { print $NF }')
    if (( count == 0 )); then
        echo "${library#"$work"/}: no ELF LOAD segments" >&2
        exit 1
    fi
    echo "${library#"$work"/}: $count aligned ELF LOAD segments"
done
