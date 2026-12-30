#!/bin/bash
# builds libhand.so and the little recorder (librec.so) for phones and for the emulator, into the app
set -euo pipefail; cd "$(dirname "$0")"
ndk=${ANDROID_NDK_HOME:-$(ls -d ~/sdk/android/ndk/* | tail -1)}/toolchains/llvm/prebuilt/linux-x86_64/bin
export CARGO_TARGET_DIR=${CARGO_TARGET_DIR:-target} PATH="$ndk:$PATH"
for x in "arm64-v8a aarch64-linux-android -Ctarget-feature=+dotprod,+fp16" "x86_64 x86_64-linux-android -Ctarget-cpu=x86-64-v2"; do
	set -- $x; [ -n "${ONLY:-}" ] && [ "$ONLY" != "$1" ] && continue
	u=${2//-/_}; U=${u^^}; out=../app/src/main/jniLibs/$1
	export "CARGO_TARGET_${U}_LINKER=$ndk/${2}33-clang" "CC_$u=$ndk/${2}33-clang" "AR_$u=$ndk/llvm-ar" "CARGO_TARGET_${U}_RUSTFLAGS=$3 --remap-path-prefix=$HOME=. -Clink-arg=-Wl,-z,max-page-size=16384"
	cargo build --release --target "$2" ${JOBS:+-j$JOBS}
	cp "$CARGO_TARGET_DIR/$2/release/libhand.so" "$out/"
	"$ndk/${2}33-clang" -O2 -s -Wl,-z,max-page-size=16384 -o "$out/librec.so" rec.c
done
ls -la ../app/src/main/jniLibs/*/lib{hand,rec}.so
