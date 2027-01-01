#!/usr/bin/env bash
# Builds the JNI library of sherpa-onnx with support for the Snapdragon NPU and
# puts it, with the QNN libraries it needs, where the app picks them up. The
# published sherpa-onnx has no NPU support. Without this step the app builds and
# runs too, with speech recognition on the CPU only and without the models for
# scoring pronunciation.
#
#   ANDROID_NDK=/path/to/ndk QNN_SDK_ROOT=/path/to/qairt/2.51.0.260929 ./build.sh
#
# The version has to be that of sherpa-onnx in gradle/libs.versions.toml: the
# Kotlin classes and libonnxruntime.so come from there. Not 2.x: it has no
# espeak-ng any more, which Kokoro needs for words its lexicon lacks.
#
# local-dream.patch: errors become exceptions instead of ending the app, the
# model file is mapped instead of read twice, the NPU runs at its highest clocks
# only while it works, the decoder and joiner of Parakeet can run on the CPU, and
# local-dream-phonemes.cc runs the models for scoring pronunciation.
set -euo pipefail

VERSION=1.13.8
SOURCE_SHA256=b0374cc56dbc186d442ae73d5de743bb092470b640c4c50ce7b029044c0c4fa8
ONNXRUNTIME_VERSION=1.28.2
ONNXRUNTIME_SHA256=01518867f78241138b6aa25925802e843a4fa9085af8d303d49e35bbb52aff4d

: "${ANDROID_NDK:?Set ANDROID_NDK to the Android NDK}"
: "${QNN_SDK_ROOT:?Set QNN_SDK_ROOT to the QNN SDK, the one the image backend is built with}"

HERE=$(cd "$(dirname "$0")" && pwd)
OUT="$HERE/../../app/src/main/jniLibs/arm64-v8a"
WORK="${WORK_DIR:-$HERE/../../build/sherpa-onnx-qnn}"
mkdir -p "$WORK" "$OUT"
WORK=$(cd "$WORK" && pwd)

fetch() { # url file sha256
    [ -f "$2" ] || { curl -fL --retry 3 -o "$2.part" "$1" && mv "$2.part" "$2"; }
    echo "$3  $2" | sha256sum -c -
}

cd "$WORK"
fetch "https://github.com/k2-fsa/sherpa-onnx/archive/refs/tags/v$VERSION.tar.gz" sherpa-onnx.tar.gz "$SOURCE_SHA256"
fetch "https://github.com/csukuangfj/onnxruntime-libs/releases/download/v$ONNXRUNTIME_VERSION/onnxruntime-android-$ONNXRUNTIME_VERSION.zip" \
    onnxruntime.zip "$ONNXRUNTIME_SHA256"
if [ ! -d "sherpa-onnx-$VERSION" ]; then
    rm -rf unpacked && mkdir unpacked
    tar xzf sherpa-onnx.tar.gz -C unpacked
    patch -d "unpacked/sherpa-onnx-$VERSION" -p1 < "$HERE/local-dream.patch"
    mv "unpacked/sherpa-onnx-$VERSION" .
fi
[ -d onnxruntime ] || unzip -q onnxruntime.zip -d onnxruntime

export SHERPA_ONNXRUNTIME_LIB_DIR="$WORK/onnxruntime/jni/arm64-v8a"
export SHERPA_ONNXRUNTIME_INCLUDE_DIR="$WORK/onnxruntime/headers"
cmake -G Ninja -S "sherpa-onnx-$VERSION" -B out \
    -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=arm64-v8a \
    -DANDROID_PLATFORM=android-28 \
    -DCMAKE_BUILD_TYPE=Release \
    -DBUILD_SHARED_LIBS=ON \
    -DSHERPA_ONNX_ENABLE_QNN=ON \
    -DSHERPA_ONNX_ENABLE_JNI=ON \
    -DSHERPA_ONNX_ENABLE_TTS=ON \
    -DSHERPA_ONNX_ENABLE_SPEAKER_DIARIZATION=OFF \
    -DSHERPA_ONNX_ENABLE_C_API=OFF \
    -DSHERPA_ONNX_ENABLE_BINARY=OFF \
    -DSHERPA_ONNX_ENABLE_WEBSOCKET=OFF \
    -DSHERPA_ONNX_ENABLE_PORTAUDIO=OFF \
    -DSHERPA_ONNX_ENABLE_PYTHON=OFF \
    -DSHERPA_ONNX_ENABLE_TESTS=OFF
ninja -C out sherpa-onnx-jni

STRIP=$(echo "$ANDROID_NDK"/toolchains/llvm/prebuilt/*/bin/llvm-strip)
"$STRIP" --strip-unneeded -o "$OUT/libsherpa-onnx-jni.so" out/lib/libsherpa-onnx-jni.so
# The part of QNN for the Snapdragon 8 Elite, the one chip there is a model for.
cp "$QNN_SDK_ROOT"/lib/aarch64-android/{libQnnHtp.so,libQnnSystem.so,libQnnHtpV79Stub.so} "$OUT/"
cp "$QNN_SDK_ROOT/lib/hexagon-v79/unsigned/libQnnHtpV79Skel.so" "$OUT/"
ls -l "$OUT"
