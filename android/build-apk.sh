#!/usr/bin/env bash
set -euo pipefail

work="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
sdk="${ANDROID_HOME:?Set ANDROID_HOME to your Android SDK}"
tools="$sdk/build-tools/35.0.1"
platform="$sdk/platforms/android-35/android.jar"
bin="${ANDROID_NDK_HOME:-$sdk/ndk/28.2.13676358}/toolchains/llvm/prebuilt/linux-x86_64/bin"
out="${1:-$work/target/ytm-rs-android.apk}"
out="$(realpath -m "$out")"
keystore="${ANDROID_KEYSTORE:?Set ANDROID_KEYSTORE to the app signing keystore}"
alias="${ANDROID_KEY_ALIAS:-androiddebugkey}"
# Phones are arm64; add x86_64 only for emulators: ANDROID_ABIS="arm64-v8a x86_64".
read -r -a abis <<< "${ANDROID_ABIS:-arm64-v8a}"
declare -A triple_of=([arm64-v8a]=aarch64-linux-android [x86_64]=x86_64-linux-android)
targets=()
for abi in "${abis[@]}"; do
    [[ -n "${triple_of[$abi]:-}" ]] || { echo "Unsupported ABI: $abi" >&2; exit 1; }
    targets+=(--target "${triple_of[$abi]}")
done
scratch="$(mktemp -d)"
trap 'rm -rf "$scratch"' EXIT

cd "$work"
python3 android/alignment/build_transcription.py --ndk "${ANDROID_NDK_HOME:-$sdk/ndk/28.2.13676358}"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$bin/aarch64-linux-android26-clang"
export CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER="$bin/x86_64-linux-android26-clang"
export CC_aarch64_linux_android="$CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER"
export CC_x86_64_linux_android="$CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER"
export CXX_aarch64_linux_android="$bin/aarch64-linux-android26-clang++"
export CXX_x86_64_linux_android="$bin/x86_64-linux-android26-clang++"
export AR_aarch64_linux_android="$bin/llvm-ar" AR_x86_64_linux_android="$bin/llvm-ar"
export LIBCLANG_PATH="$bin/../lib"
export BINDGEN_EXTRA_CLANG_ARGS="--sysroot=$bin/../sysroot -resource-dir=$bin/../lib/clang/19"

if [[ "${YTM_SKIP_RUST_BUILD:-0}" != 1 ]]; then
    cargo build --locked --profile android --lib "${targets[@]}"
fi
mkdir -p "$scratch/classes" "$scratch/dex" "$(dirname "$out")"
for abi in "${abis[@]}"; do mkdir -p "$scratch/apk/lib/$abi"; done
sdk_jars=()
if [[ -n "${DISCORD_ANDROID_AAR:-}" ]]; then
    discord_id="${DISCORD_APPLICATION_ID:?Set DISCORD_APPLICATION_ID to your public Discord Application ID}"
    [[ "$discord_id" =~ ^[1-9][0-9]{16,18}$ ]] || { echo "Invalid Discord Application ID" >&2; exit 1; }
    mkdir -p "$scratch/discord"
    unzip -q "$DISCORD_ANDROID_AAR" 'libs/*.jar' 'prefab/modules/discord_partner_sdk/include/*' -d "$scratch/discord"
    sdk_jars=("$scratch/discord/libs/"*.jar)
    for abi in "${abis[@]}"; do
        triple="${triple_of[$abi]}"
        lib_dir="$scratch/apk/lib/$abi"
        unzip -q -o "$DISCORD_ANDROID_AAR" "jni/$abi/libdiscord_partner_sdk.so" -d "$scratch/discord"
        "$bin/llvm-strip" --strip-unneeded -o "$lib_dir/libdiscord_partner_sdk.so" \
            "$scratch/discord/jni/$abi/libdiscord_partner_sdk.so"
        "$bin/${triple}26-clang++" -std=c++20 -O2 -shared -fPIC -fvisibility=hidden -static-libstdc++ \
            "-DYTM_DISCORD_APPLICATION_ID=${discord_id}ULL" \
            -I "$scratch/discord/prefab/modules/discord_partner_sdk/include" \
            "$work/android/discord-presence.cpp" -L "$lib_dir" -ldiscord_partner_sdk -llog \
            -Wl,--no-undefined -s -o "$lib_dir/libytm_discord.so"
    done
fi
"$tools/aapt2" compile --dir "$work/android/res" -o "$scratch/resources.zip"
"$tools/aapt2" link -I "$platform" --manifest "$work/android/AndroidManifest.xml" \
    --java "$scratch" -o "$scratch/base.apk" "$scratch/resources.zip"
mapfile -t java_sources < <(find "$work/android/src" "$scratch/org" -name '*.java' | sort)
if [[ -n "${ANDROID_ECJ_JAR:-}" ]]; then
    java -jar "$ANDROID_ECJ_JAR" -8 -proc:none -warn:none -classpath "$platform" -d "$scratch/classes" "${java_sources[@]}"
else
    javac --release 8 -classpath "$platform" -d "$scratch/classes" "${java_sources[@]}"
fi
mapfile -t class_files < <(find "$scratch/classes" -name '*.class' | sort)
"$tools/d8" --release --lib "$platform" --min-api 26 --output "$scratch/dex" "${class_files[@]}" "${sdk_jars[@]}"
cp "$scratch/dex/"classes*.dex "$scratch/apk/"
strip_into() { "$bin/llvm-strip" --strip-unneeded -o "$2/$(basename "$1")" "$1"; }
for abi in "${abis[@]}"; do
    triple="${triple_of[$abi]}"
    lib_dir="$scratch/apk/lib/$abi"
    cp "target/$triple/android/libytm_rs.so" "$lib_dir/"
    for lib in libonnxruntime.so libytm_transcription.so; do
        strip_into "target/lyric-alignment/jni/$abi/$lib" "$lib_dir"
    done
    # The onnx and whisper runtimes link libc++_shared; ship it stripped (it carries ~7 MB of DWARF).
    if "$bin/llvm-readelf" -d "$lib_dir/"*.so | grep 'libc++_shared.so' >/dev/null; then
        strip_into "$bin/../sysroot/usr/lib/$triple/libc++_shared.so" "$lib_dir"
    fi
done
# The lyric models (~155 MB) are downloaded by the app on first use over Wi-Fi
# (src/android/models.rs); only their licence notices ship.
mkdir -p "$scratch/apk/assets/alignment"
cp -r android/alignment/notices "$scratch/apk/assets/alignment/"
(cd "$scratch/apk" && zip -q -r "$scratch/base.apk" classes*.dex lib assets)
"$tools/zipalign" -P 16 -f 4 "$scratch/base.apk" "$scratch/aligned.apk"
"$tools/apksigner" sign --ks "$keystore" --ks-key-alias "$alias" --ks-pass "${ANDROID_KEYSTORE_PASS:-stdin}" --out "$out" "$scratch/aligned.apk"
"$tools/apksigner" verify "$out"
