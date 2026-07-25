#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd -P)"
PROVENANCE_FILE="$PROJECT_ROOT/config/supply-chain-provenance.properties"
[[ -f "$PROVENANCE_FILE" ]] || { echo "Missing provenance pins: $PROVENANCE_FILE" >&2; exit 1; }
pin() {
  local key="$1" value
  value="$(sed -n "s/^${key}=//p" "$PROVENANCE_FILE")"
  [[ -n "$value" && "$(sed -n "s/^${key}=//p" "$PROVENANCE_FILE" | wc -l | tr -d ' ')" == 1 ]] || {
    echo "Missing or duplicate provenance pin: $key" >&2; exit 1;
  }
  printf '%s' "$value"
}
TDLIB_COMMIT="$(pin tdlib.commit)"
TDLIB_VERSION="$(pin tdlib.version)"
TDLIB_SOURCE_SHA256="$(pin tdlib.source.sha256)"
TDLIB_SOURCE_URL="$(pin tdlib.source.url)"
ANDROID_NDK_VERSION="$(pin android.ndk)"
ANDROID_CMAKE_VERSION="3.22.1"
OPENSSL_VERSION="$(pin openssl.version)"
OPENSSL_SOURCE_SHA256="$(pin openssl.source.sha256)"
OPENSSL_SOURCE_URL="$(pin openssl.source.url)"
OPENSSL_LICENSE_SHA256="$(pin openssl.license.sha256)"
ANNOTATION_SHA256="96fefbad518e9f84ec34eff605adfaa07e4547ef9046b98f8100b8ce655f9eba"
ANNOTATION_URL="https://dl.google.com/dl/android/maven2/androidx/annotation/annotation/1.4.0/annotation-1.4.0.jar"
TDLIB_BUILD_ABIS="arm64-v8a x86_64"

BUILD_ROOT="$PROJECT_ROOT/.tdlib-build"
SOURCE_ROOT="$BUILD_ROOT/td"
CACHE_ROOT="$BUILD_ROOT/cache"
RUNTIME_MODULE="$PROJECT_ROOT/tdlib-runtime"
ANDROID_SDK_ROOT="${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}"
DEFAULT_JAVA_HOME="/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home"
if [[ ! -d "$DEFAULT_JAVA_HOME" ]]; then
  DEFAULT_JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
fi
JAVA_HOME="${JAVA_HOME:-$DEFAULT_JAVA_HOME}"
PREPARE_SDK=false
CLEAN=false

usage() {
  cat <<'EOF'
Usage: scripts/tdlib/build-android-runtime.sh [--prepare-sdk] [--clean]
  --prepare-sdk  Install pinned SDK components through sdkmanager.
  --clean        Remove only PROJECT_ROOT/.tdlib-build before rebuilding.
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --prepare-sdk) PREPARE_SDK=true ;;
    --clean) CLEAN=true ;;
    --help|-h) usage; exit 0 ;;
    *) echo "Unknown argument: $1" >&2; usage >&2; exit 2 ;;
  esac
  shift
done

# Fail closed before any recursive deletion. BUILD_ROOT is not user-overridable.
[[ "$BUILD_ROOT" == "$PROJECT_ROOT/.tdlib-build" && "$PROJECT_ROOT" != "/" ]] || {
  echo "Unsafe build root: $BUILD_ROOT" >&2
  exit 1
}
if $CLEAN; then
  rm -rf -- "$BUILD_ROOT"
fi

export ANDROID_SDK_ROOT JAVA_HOME TDLIB_BUILD_ABIS
export PATH="$JAVA_HOME/bin:/opt/homebrew/bin:$ANDROID_SDK_ROOT/cmdline-tools/latest/bin:$PATH"
for tool in curl java jar javadoc php perl gperf make cmake ninja sed tar unzip; do
  command -v "$tool" >/dev/null || { echo "Missing required tool: $tool" >&2; exit 1; }
done

if $PREPARE_SDK; then
  yes | sdkmanager --licenses >/dev/null
  sdkmanager --install \
    "ndk;$ANDROID_NDK_VERSION" \
    "cmake;$ANDROID_CMAKE_VERSION" \
    "build-tools;34.0.0" \
    "platforms;android-34"
fi
for required in \
  "$ANDROID_SDK_ROOT/ndk/$ANDROID_NDK_VERSION" \
  "$ANDROID_SDK_ROOT/cmake/$ANDROID_CMAKE_VERSION" \
  "$ANDROID_SDK_ROOT/platforms/android-34"; do
  [[ -d "$required" ]] || {
    echo "Missing Android component: $required (run with --prepare-sdk)" >&2
    exit 1
  }
done

mkdir -p "$CACHE_ROOT"
download_verified() {
  local url="$1" expected="$2" destination="$3"
  local actual partial="$destination.part.$$"
  if [[ -f "$destination" ]]; then
    actual="$(shasum -a 256 "$destination" | awk '{print $1}')"
    [[ "$actual" == "$expected" ]] && return
    rm -f -- "$destination"
  fi
  rm -f -- "$partial"
  curl -fL --retry 3 --retry-all-errors "$url" -o "$partial"
  actual="$(shasum -a 256 "$partial" | awk '{print $1}')"
  [[ "$actual" == "$expected" ]] || {
    rm -f -- "$partial"
    echo "Checksum mismatch for $url: $actual" >&2
    exit 1
  }
  mv -f -- "$partial" "$destination"
}

TDLIB_ARCHIVE="$CACHE_ROOT/tdlib-$TDLIB_COMMIT.tar.gz"
OPENSSL_ARCHIVE="$CACHE_ROOT/openssl-$OPENSSL_VERSION.tar.gz"
ANNOTATION_JAR="$CACHE_ROOT/annotation-1.4.0.jar"
download_verified "$TDLIB_SOURCE_URL" "$TDLIB_SOURCE_SHA256" "$TDLIB_ARCHIVE"
download_verified "$OPENSSL_SOURCE_URL" "$OPENSSL_SOURCE_SHA256" "$OPENSSL_ARCHIVE"
download_verified "$ANNOTATION_URL" "$ANNOTATION_SHA256" "$ANNOTATION_JAR"

if [[ ! -f "$SOURCE_ROOT/.tdlib-source-$TDLIB_COMMIT" ]]; then
  SOURCE_STAGE="$BUILD_ROOT/source-stage.$$"
  rm -rf -- "$SOURCE_STAGE" "$SOURCE_ROOT"
  mkdir -p "$SOURCE_STAGE"
  tar xzf "$TDLIB_ARCHIVE" -C "$SOURCE_STAGE"
  EXTRACTED_SOURCE="$SOURCE_STAGE/td-$TDLIB_COMMIT"
  [[ -f "$EXTRACTED_SOURCE/CMakeLists.txt" ]] || { echo "Invalid TDLib archive" >&2; exit 1; }
  touch "$EXTRACTED_SOURCE/.tdlib-source-$TDLIB_COMMIT"
  mv -- "$EXTRACTED_SOURCE" "$SOURCE_ROOT"
  rm -rf -- "$SOURCE_STAGE"
fi

export OPENSSL_SOURCE_ARCHIVE="$OPENSSL_ARCHIVE"
export ANDROID_ANNOTATION_JAR="$ANNOTATION_JAR"

# Patch only the ignored, checksum-verified private source staging area.
OPENSSL_SCRIPT="$SOURCE_ROOT/example/android/build-openssl.sh"
TDLIB_SCRIPT="$SOURCE_ROOT/example/android/build-tdlib.sh"
for script_path in "$OPENSSL_SCRIPT" "$TDLIB_SCRIPT"; do
  if grep -q 'for ABI in arm64-v8a armeabi-v7a x86_64 x86 ; do' "$script_path"; then
    sed -i.bak 's/for ABI in arm64-v8a armeabi-v7a x86_64 x86 ; do/for ABI in $TDLIB_BUILD_ABIS ; do/' "$script_path"
  fi
  grep -q 'for ABI in $TDLIB_BUILD_ABIS ; do' "$script_path" || {
    echo "Unable to apply ABI filter to $script_path" >&2; exit 1;
  }
done
if grep -q '\$WGET https://github.com/openssl/openssl/archive/refs/tags/\$OPENSSL_VERSION.tar.gz' "$OPENSSL_SCRIPT"; then
  sed -i.bak 's|$WGET https://github.com/openssl/openssl/archive/refs/tags/$OPENSSL_VERSION.tar.gz|cp "$OPENSSL_SOURCE_ARCHIVE" "$OPENSSL_VERSION.tar.gz"|' "$OPENSSL_SCRIPT"
fi
grep -q 'cp "$OPENSSL_SOURCE_ARCHIVE" "$OPENSSL_VERSION.tar.gz"' "$OPENSSL_SCRIPT" || {
  echo "Unable to replace OpenSSL network download" >&2; exit 1;
}
if grep -q '\$WGET https://maven.google.com/androidx/annotation/annotation/1.4.0/annotation-1.4.0.jar' "$TDLIB_SCRIPT"; then
  sed -i.bak 's|$WGET https://maven.google.com/androidx/annotation/annotation/1.4.0/annotation-1.4.0.jar|cp "$ANDROID_ANNOTATION_JAR" annotation-1.4.0.jar|' "$TDLIB_SCRIPT"
fi
grep -q 'cp "$ANDROID_ANNOTATION_JAR" annotation-1.4.0.jar' "$TDLIB_SCRIPT" || {
  echo "Unable to replace annotation network download" >&2; exit 1;
}
if grep -q -- '-DANDROID_PLATFORM=android-16' "$TDLIB_SCRIPT"; then
  sed -i.bak 's|-DANDROID_PLATFORM=android-16|-DANDROID_PLATFORM=android-21 -DCMAKE_SHARED_LINKER_FLAGS="-Wl,-z,max-page-size=16384"|' "$TDLIB_SCRIPT"
fi
grep -q -- 'CMAKE_SHARED_LINKER_FLAGS="-Wl,-z,max-page-size=16384"' "$TDLIB_SCRIPT" || {
  echo "Unable to enforce 16 KiB shared-library alignment" >&2; exit 1;
}

cd "$SOURCE_ROOT/example/android"
./check-environment.sh
BUILD_STARTED_AT="$(date +%s)"
if [[ ! -f third-party/openssl/arm64-v8a/lib/libcrypto.a ||
      ! -f third-party/openssl/x86_64/lib/libcrypto.a ]]; then
  rm -rf third-party/openssl
  ./build-openssl.sh \
    "$ANDROID_SDK_ROOT" "$ANDROID_NDK_VERSION" \
    third-party/openssl "$OPENSSL_VERSION"
fi
./build-tdlib.sh \
  "$ANDROID_SDK_ROOT" "$ANDROID_NDK_VERSION" \
  third-party/openssl c++_static Java
BUILD_FINISHED_AT="$(date +%s)"

NDK_PREBUILT_ROOT="$(find "$ANDROID_SDK_ROOT/ndk/$ANDROID_NDK_VERSION/toolchains/llvm/prebuilt" \
  -mindepth 1 -maxdepth 1 -type d -print -quit)"
LLVM_READELF="$NDK_PREBUILT_ROOT/bin/llvm-readelf"
[[ -x "$LLVM_READELF" ]] || { echo "Missing llvm-readelf under NDK prebuilt toolchain: $LLVM_READELF" >&2; exit 1; }

STAGE_ROOT="$BUILD_ROOT/runtime-stage.$$"
STAGE_GENERATED="$STAGE_ROOT/generated"
rm -rf -- "$STAGE_ROOT"
mkdir -p "$STAGE_GENERATED/java/org/drinkless" "$STAGE_GENERATED/jniLibs"
cp -R tdlib/java/org/drinkless/tdlib "$STAGE_GENERATED/java/org/drinkless/"

for abi in $TDLIB_BUILD_ABIS; do
  source_so="tdlib/libs/$abi/libtdjni.so"
  target_dir="$STAGE_GENERATED/jniLibs/$abi"
  [[ -f "$source_so" ]] || { echo "Missing $source_so" >&2; exit 1; }
  mkdir -p "$target_dir"
  cp "$source_so" "$target_dir/libtdjni.so"
  "$LLVM_READELF" -lW "$source_so" > "$STAGE_ROOT/readelf-$abi.txt"
  perl -ne '
    if (/^\s*LOAD\s.*\s(0x[0-9a-f]+)\s*$/i) {
      $count++; $bad = 1 if hex($1) < 0x4000;
    }
    END { exit(($count && !$bad) ? 0 : 1) }
  ' "$STAGE_ROOT/readelf-$abi.txt" || {
    echo "$abi libtdjni.so has a LOAD alignment below 0x4000" >&2
    exit 1
  }
done

MANIFEST_STAGE="$STAGE_ROOT/BUILD-MANIFEST.txt"
{
  echo "tdlib.commit=$TDLIB_COMMIT"
  echo "tdlib.version=$TDLIB_VERSION"
  echo "tdlib.source.sha256=$TDLIB_SOURCE_SHA256"
  echo "android.ndk=$ANDROID_NDK_VERSION"
  echo "android.cmake=$ANDROID_CMAKE_VERSION"
  echo "openssl.version=$OPENSSL_VERSION"
  echo "openssl.source.sha256=$OPENSSL_SOURCE_SHA256"
  echo "abis=${TDLIB_BUILD_ABIS// /,}"
  echo "linker.max_page_size=16384"
  echo "native_build_seconds=$((BUILD_FINISHED_AT - BUILD_STARTED_AT))"
  for abi in $TDLIB_BUILD_ABIS; do
    file="$STAGE_GENERATED/jniLibs/$abi/libtdjni.so"
    echo "$(shasum -a 256 "$file" | awk '{print $1}')  generated/jniLibs/$abi/libtdjni.so"
  done
  for file in Client.java TdApi.java; do
    path="$STAGE_GENERATED/java/org/drinkless/tdlib/$file"
    echo "$(shasum -a 256 "$path" | awk '{print $1}')  generated/java/org/drinkless/tdlib/$file"
  done
} > "$MANIFEST_STAGE"

# Licenses are derived from already checksum-verified source archives.
LICENSE_STAGE="$STAGE_ROOT/licenses"
mkdir -p "$LICENSE_STAGE"
cp "$SOURCE_ROOT/LICENSE_1_0.txt" "$LICENSE_STAGE/LICENSE-TDLIB.txt"
tar xOf "$OPENSSL_ARCHIVE" "openssl-$OPENSSL_VERSION/LICENSE.txt" > "$LICENSE_STAGE/LICENSE-OPENSSL.txt"
[[ "$(shasum -a 256 "$LICENSE_STAGE/LICENSE-OPENSSL.txt" | awk '{print $1}')" == "$OPENSSL_LICENSE_SHA256" ]] || {
  echo "OpenSSL license checksum mismatch" >&2; exit 1;
}

GENERATED_TARGET="$RUNTIME_MODULE/generated"
GENERATED_BACKUP="$BUILD_ROOT/generated-backup.$$"
rm -rf -- "$GENERATED_BACKUP"
[[ ! -e "$GENERATED_TARGET" ]] || mv -- "$GENERATED_TARGET" "$GENERATED_BACKUP"
mv -- "$STAGE_GENERATED" "$GENERATED_TARGET"
rm -rf -- "$GENERATED_BACKUP"
mv -f -- "$MANIFEST_STAGE" "$RUNTIME_MODULE/BUILD-MANIFEST.txt"
mkdir -p "$RUNTIME_MODULE/src/main/resources/META-INF"
mv -f -- "$LICENSE_STAGE/LICENSE-TDLIB.txt" "$RUNTIME_MODULE/src/main/resources/META-INF/LICENSE-TDLIB.txt"
mv -f -- "$LICENSE_STAGE/LICENSE-OPENSSL.txt" "$RUNTIME_MODULE/src/main/resources/META-INF/LICENSE-OPENSSL-3.5.txt"
rm -rf -- "$STAGE_ROOT"

echo "TDLib Android runtime generated and 16 KiB-alignment verified."
cat "$RUNTIME_MODULE/BUILD-MANIFEST.txt"
