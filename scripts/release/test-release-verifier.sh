#!/usr/bin/env bash
set -euo pipefail

project_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
verifier="$project_root/scripts/release/verify-release-apk.sh"
apk_input="${1:-}"
valid_metadata="${2:-}"
expected_package="${3:-}"
expected_version_code="${4:-}"
expected_version_name="${5:-}"
expected_abis="${6:-}"
expected_certificate="${7:-}"
expected_build_tools="${8:-}"
expected_min_sdk="${9:-}"
expected_target_sdk="${10:-}"

[[ -f "$valid_metadata" ]] || {
  printf '用法：test-release-verifier.sh <APK|目录> <有效metadata> <applicationId> <versionCode> <versionName> <ABIs> <证书SHA-256> <build-tools版本> <minSdk> <targetSdk>\n' >&2
  exit 2
}

test_directory="$(mktemp -d "${TMPDIR:-/tmp}/telegram-archiver-verifier-contract.XXXXXX")"
cleanup() { rm -rf -- "$test_directory"; }
trap cleanup EXIT HUP INT TERM

run_negative() {
  case_name="$1"
  expected_message="$2"
  shift 2
  output="$test_directory/$case_name.json"
  log="$test_directory/$case_name.log"
  cp "$valid_metadata" "$output"
  if bash "$verifier" "$apk_input" "$output" "$@" >"$log" 2>&1; then
    printf '反向测试意外通过：%s\n' "$case_name" >&2
    exit 1
  fi
  [[ ! -e "$output" ]] || {
    printf '反向测试留下旧 metadata：%s\n' "$case_name" >&2
    exit 1
  }
  grep -Fq "$expected_message" "$log" || {
    printf '反向测试错误不精确：%s\n' "$case_name" >&2
    tail -20 "$log" >&2
    exit 1
  }
  printf '反向测试通过：%s\n' "$case_name"
}

replacement="0"
[[ "${expected_certificate:0:1}" == "0" ]] && replacement="1"
wrong_certificate="$replacement${expected_certificate:1}"
wrong_version_code="$((expected_version_code + 1))"
wrong_abis="$expected_abis,verifier-test-abi"

run_negative wrong_certificate "签名证书 SHA-256 与预期指纹不匹配" \
  "$expected_package" "$expected_version_code" "$expected_version_name" "$expected_abis" "$wrong_certificate" "$expected_build_tools" "$expected_min_sdk" "$expected_target_sdk"
run_negative wrong_package "applicationId 不匹配" \
  "$expected_package.wrong" "$expected_version_code" "$expected_version_name" "$expected_abis" "$expected_certificate" "$expected_build_tools" "$expected_min_sdk" "$expected_target_sdk"
run_negative wrong_version_code "versionCode 不匹配" \
  "$expected_package" "$wrong_version_code" "$expected_version_name" "$expected_abis" "$expected_certificate" "$expected_build_tools" "$expected_min_sdk" "$expected_target_sdk"
run_negative wrong_version_name "versionName 不匹配" \
  "$expected_package" "$expected_version_code" "$expected_version_name-verifier-test" "$expected_abis" "$expected_certificate" "$expected_build_tools" "$expected_min_sdk" "$expected_target_sdk"
run_negative wrong_abis "ABI 集合不匹配" \
  "$expected_package" "$expected_version_code" "$expected_version_name" "$wrong_abis" "$expected_certificate" "$expected_build_tools" "$expected_min_sdk" "$expected_target_sdk"
run_negative wrong_build_tools "Gradle 指定的 Android build-tools 不完整" \
  "$expected_package" "$expected_version_code" "$expected_version_name" "$expected_abis" "$expected_certificate" "0.0.0" "$expected_min_sdk" "$expected_target_sdk"
run_negative wrong_min_sdk "minSdkVersion 不匹配" \
  "$expected_package" "$expected_version_code" "$expected_version_name" "$expected_abis" "$expected_certificate" "$expected_build_tools" "$((expected_min_sdk + 1))" "$expected_target_sdk"
run_negative wrong_target_sdk "targetSdkVersion 不匹配" \
  "$expected_package" "$expected_version_code" "$expected_version_name" "$expected_abis" "$expected_certificate" "$expected_build_tools" "$expected_min_sdk" "$((expected_target_sdk + 1))"

python3 "$project_root/scripts/release/test-android-compat-verifier.py"

printf '验证器核心反向合同测试全部通过。\n'
printf '多签名者 APK 生成留给有可控双签名 fixture 的 CI/设备测试；验证器已强制 Number of signers == 1。\n'
