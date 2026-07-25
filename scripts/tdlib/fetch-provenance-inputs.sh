#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd -P)"
PROVENANCE_FILE="$PROJECT_ROOT/config/supply-chain-provenance.properties"
CACHE_ROOT="$PROJECT_ROOT/.tdlib-build/cache"

pin() {
  local key="$1" value
  value="$(sed -n "s/^${key}=//p" "$PROVENANCE_FILE")"
  [[ -n "$value" && "$(sed -n "s/^${key}=//p" "$PROVENANCE_FILE" | wc -l | tr -d ' ')" == 1 ]] || {
    echo "Missing or duplicate provenance pin: $key" >&2
    exit 1
  }
  printf '%s' "$value"
}

sha256_file() {
  if command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | awk '{print $1}'
  else
    sha256sum "$1" | awk '{print $1}'
  fi
}

download_verified() {
  local url="$1" expected="$2" destination="$3"
  local actual partial="$destination.part.$$"
  if [[ -f "$destination" ]]; then
    actual="$(sha256_file "$destination")"
    [[ "$actual" == "$expected" ]] && return
  fi
  trap 'rm -f -- "$partial"' RETURN
  curl -fL --retry 3 --retry-all-errors "$url" -o "$partial"
  actual="$(sha256_file "$partial")"
  [[ "$actual" == "$expected" ]] || {
    echo "Checksum mismatch for $url: expected $expected, got $actual" >&2
    exit 1
  }
  mv -f -- "$partial" "$destination"
  trap - RETURN
}

command -v curl >/dev/null || { echo "Missing required tool: curl" >&2; exit 1; }
[[ -f "$PROVENANCE_FILE" ]] || { echo "Missing provenance pins: $PROVENANCE_FILE" >&2; exit 1; }
mkdir -p "$CACHE_ROOT"

tdlib_commit="$(pin tdlib.commit)"
tdlib_url="$(pin tdlib.source.url)"
tdlib_sha256="$(pin tdlib.source.sha256)"
openssl_version="$(pin openssl.version)"
openssl_url="$(pin openssl.source.url)"
openssl_sha256="$(pin openssl.source.sha256)"

download_verified "$tdlib_url" "$tdlib_sha256" "$CACHE_ROOT/tdlib-$tdlib_commit.tar.gz"
download_verified "$openssl_url" "$openssl_sha256" "$CACHE_ROOT/openssl-$openssl_version.tar.gz"

echo "Pinned native provenance inputs are present and checksum-verified."
