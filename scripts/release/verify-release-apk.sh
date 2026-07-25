#!/usr/bin/env bash
set -euo pipefail

die() {
  printf 'Release 验证失败：%s\n' "$*" >&2
  exit 1
}

project_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
apk_input="${1:-}"
metadata_output="${2:-}"
expected_package="${3:-}"
expected_version_code="${4:-}"
expected_version_name="${5:-}"
expected_abis_csv="${6:-}"
expected_certificate_sha256="${7:-}"
expected_build_tools_version="${8:-}"
expected_min_sdk="${9:-}"
expected_target_sdk="${10:-}"

[[ -n "$apk_input" && -n "$metadata_output" ]] || die "用法：verify-release-apk.sh <APK|目录> <metadata.json> <applicationId> <versionCode> <versionName> <ABI逗号列表> <证书SHA-256> <build-tools版本> <minSdk> <targetSdk>"

metadata_directory="$(dirname "$metadata_output")"
mkdir -p "$metadata_directory"
# A failed verification must never leave metadata from an older successful APK.
rm -f -- "$metadata_output"

entries_file=""
metadata_temporary=""
badging_file=""
xmltree_file=""
cleanup() {
  [[ -z "$entries_file" ]] || rm -f -- "$entries_file"
  [[ -z "$metadata_temporary" ]] || rm -f -- "$metadata_temporary"
  [[ -z "$badging_file" ]] || rm -f -- "$badging_file"
  [[ -z "$xmltree_file" ]] || rm -f -- "$xmltree_file"
}
trap cleanup EXIT HUP INT TERM

[[ "$expected_package" =~ ^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$ ]] || die "预期 applicationId 格式无效：$expected_package"
[[ "$expected_version_code" =~ ^[1-9][0-9]*$ ]] || die "预期 versionCode 必须是正整数"
[[ -n "$expected_version_name" ]] || die "预期 versionName 不能为空"
[[ "$expected_build_tools_version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || die "预期 Android build-tools 版本格式无效"
[[ "$expected_min_sdk" =~ ^[1-9][0-9]*$ ]] || die "预期 minSdk 必须是正整数"
[[ "$expected_target_sdk" =~ ^[1-9][0-9]*$ ]] || die "预期 targetSdk 必须是正整数"
expected_certificate_sha256="$(printf '%s' "$expected_certificate_sha256" | tr '[:upper:]' '[:lower:]')"
[[ "$expected_certificate_sha256" =~ ^[0-9a-f]{64}$ ]] || die "预期签名证书 SHA-256 必须是恰好 64 位十六进制"

IFS=',' read -r -a expected_abis <<< "$expected_abis_csv"
[[ ${#expected_abis[@]} -gt 0 ]] || die "预期 ABI 集合不能为空"
for abi in "${expected_abis[@]}"; do
  [[ "$abi" =~ ^[A-Za-z0-9_-]+$ ]] || die "预期 ABI 格式无效：$abi"
done
expected_abis_sorted="$(printf '%s\n' "${expected_abis[@]}" | LC_ALL=C sort -u)"
[[ "$(printf '%s\n' "${expected_abis[@]}" | wc -l | tr -d ' ')" == "$(printf '%s\n' "$expected_abis_sorted" | wc -l | tr -d ' ')" ]] || die "预期 ABI 列表不能重复"

if [[ -d "$apk_input" ]]; then
  apk_candidates=()
  while IFS= read -r candidate; do apk_candidates+=("$candidate"); done < <(
    find "$apk_input" -maxdepth 1 -type f -name '*.apk' ! -name '*unsigned*' -print | sort
  )
  [[ ${#apk_candidates[@]} -eq 1 ]] || die "应在 $apk_input 找到唯一已签名 APK，实际为 ${#apk_candidates[@]} 个。请配置 keystore.properties 并运行 :app:assembleRelease。"
  apk="${apk_candidates[0]}"
else
  apk="$apk_input"
fi
[[ -f "$apk" ]] || die "APK 不存在：$apk"
[[ "$(basename "$apk")" != *unsigned* ]] || die "拒绝验证未签名 APK：$apk"

if [[ ! -x "${JAVA_HOME:-}/bin/java" ]]; then
  for java_home_candidate in \
    "/Applications/Android Studio.app/Contents/jbr/Contents/Home" \
    "/opt/android-studio/jbr"; do
    if [[ -x "$java_home_candidate/bin/java" ]]; then
      export JAVA_HOME="$java_home_candidate"
      break
    fi
  done
fi
[[ -x "${JAVA_HOME:-}/bin/java" ]] || die "找不到 Java 17+。请设置 JAVA_HOME 为 Android Studio JBR/JDK。"

sdk_root="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [[ -z "$sdk_root" && -f "$project_root/local.properties" ]]; then
  sdk_root="$(sed -n 's/^sdk\.dir=//p' "$project_root/local.properties" | tail -1 | sed 's/\\:/:/g; s/\\\\/\\/g')"
fi
[[ -n "$sdk_root" && -d "$sdk_root/build-tools" ]] || die "找不到 Android SDK。请设置 ANDROID_HOME/ANDROID_SDK_ROOT 或 local.properties 的 sdk.dir。"
build_tools="$sdk_root/build-tools/$expected_build_tools_version"
apksigner="$build_tools/apksigner"
zipalign="$build_tools/zipalign"
aapt="$build_tools/aapt"
[[ -x "$apksigner" && -x "$zipalign" && -x "$aapt" ]] || die "Gradle 指定的 Android build-tools 不完整：$build_tools"

signature_report="$($apksigner verify --Werr --verbose --print-certs "$apk")" || die "apksigner 验证未通过"
printf '%s\n' "$signature_report"
signer_count="$(printf '%s\n' "$signature_report" | sed -n 's/^Number of signers: //p')"
[[ "$signer_count" == "1" ]] || die "APK 必须恰好有 1 个签名者，实际为：${signer_count:-无法读取}"
certificate_sha256="$(printf '%s\n' "$signature_report" | sed -n 's/^.*Signer.*certificate SHA-256 digest: //p')"
[[ "$certificate_sha256" =~ ^[0-9a-fA-F]{64}$ ]] || die "无法唯一读取签名证书 SHA-256"
certificate_sha256="$(printf '%s' "$certificate_sha256" | tr '[:upper:]' '[:lower:]')"
[[ "$certificate_sha256" == "$expected_certificate_sha256" ]] || die "签名证书 SHA-256 与预期指纹不匹配"
"$zipalign" -c -P 16 -v 4 "$apk" >/dev/null || die "zipalign -P16 验证未通过"

badging_file="$(mktemp "${TMPDIR:-/tmp}/telegram-archiver-apk-badging.XXXXXX")"
xmltree_file="$(mktemp "${TMPDIR:-/tmp}/telegram-archiver-apk-xmltree.XXXXXX")"
"$aapt" dump badging "$apk" > "$badging_file" || die "aapt 无法读取 APK badging"
"$aapt" dump xmltree "$apk" AndroidManifest.xml > "$xmltree_file" || die "aapt 无法读取 APK Manifest 树"
badging="$(cat "$badging_file")"
package_line="$(printf '%s\n' "$badging" | sed -n "s/^package: name='\([^']*\)' versionCode='\([^']*\)' versionName='\([^']*\)'.*/\1|\2|\3/p" | head -1)"
[[ -n "$package_line" ]] || die "无法从 APK 读取包名和版本"
IFS='|' read -r package_name version_code version_name <<< "$package_line"
[[ "$package_name" == "$expected_package" ]] || die "applicationId 不匹配：预期 ${expected_package}，实际 $package_name"
[[ "$version_code" == "$expected_version_code" ]] || die "versionCode 不匹配：预期 ${expected_version_code}，实际 $version_code"
[[ "$version_name" == "$expected_version_name" ]] || die "versionName 不匹配：预期 ${expected_version_name}，实际 $version_name"

compatibility_verifier="$project_root/scripts/release/verify-android-compat.py"
[[ -f "$compatibility_verifier" ]] || die "Android 兼容性验证器不存在：$compatibility_verifier"
python_command="$(command -v python3 || true)"
[[ -n "$python_command" ]] || die "找不到 python3，无法执行 Android 兼容性验证"
"$python_command" "$compatibility_verifier" \
  --badging "$badging_file" \
  --xmltree "$xmltree_file" \
  --apk "$apk" \
  --expected-min-sdk "$expected_min_sdk" \
  --expected-target-sdk "$expected_target_sdk" || die "APK Android 兼容性门禁未通过"

entries_file="$(mktemp "${TMPDIR:-/tmp}/telegram-archiver-apk-entries.XXXXXX")"
unzip -Z1 "$apk" > "$entries_file"
actual_abis=()
while IFS= read -r abi; do actual_abis+=("$abi"); done < <(sed -n 's#^lib/\([^/]*\)/[^/]*\.so$#\1#p' "$entries_file" | LC_ALL=C sort -u)
[[ ${#actual_abis[@]} -gt 0 ]] || die "APK 不包含任何原生 ABI"
actual_abis_sorted="$(printf '%s\n' "${actual_abis[@]}")"
[[ "$actual_abis_sorted" == "$expected_abis_sorted" ]] || die "ABI 集合不匹配：预期 [$(printf '%s' "$expected_abis_sorted" | tr '\n' ' ')]，实际 [$(printf '%s' "$actual_abis_sorted" | tr '\n' ' ')]"
for abi in "${actual_abis[@]}"; do
  grep -Fxq "lib/$abi/libtdjni.so" "$entries_file" || die "ABI $abi 缺少 libtdjni.so"
done
for license in META-INF/LICENSE-TDLIB.txt META-INF/LICENSE-OPENSSL-3.5.txt META-INF/LICENSE-LLVM-LIBCXX.txt; do
  grep -Fxq "$license" "$entries_file" || die "APK 缺少许可证：$license"
done

if command -v shasum >/dev/null 2>&1; then
  apk_sha256="$(shasum -a 256 "$apk" | awk '{print $1}')"
elif command -v sha256sum >/dev/null 2>&1; then
  apk_sha256="$(sha256sum "$apk" | awk '{print $1}')"
else
  die "找不到 shasum 或 sha256sum"
fi

metadata_temporary="$(mktemp "$metadata_directory/.release-metadata.XXXXXX")"
"$python_command" - "$metadata_temporary" "$(basename "$apk")" "$package_name" "$version_code" "$version_name" "$expected_abis_csv" "$apk_sha256" "$certificate_sha256" "$(basename "$build_tools")" "$expected_min_sdk" "$expected_target_sdk" <<'PY'
import json
import sys

path, artifact, package_name, version_code, version_name, abis, apk_sha, cert_sha, tools, min_sdk, target_sdk = sys.argv[1:]
document = {
    "artifact": artifact,
    "packageName": package_name,
    "versionCode": int(version_code),
    "versionName": version_name,
    "abis": sorted(abis.split(",")),
    "apkSha256": apk_sha,
    "certificateSha256": cert_sha,
    "verifiedWithBuildTools": tools,
    "minSdk": int(min_sdk),
    "targetSdk": int(target_sdk),
}
with open(path, "w", encoding="utf-8", newline="\n") as stream:
    json.dump(document, stream, ensure_ascii=False, indent=2, sort_keys=True)
    stream.write("\n")
with open(path, "r", encoding="utf-8") as stream:
    parsed = json.load(stream)
if parsed != document:
    raise SystemExit("metadata JSON round-trip mismatch")
PY
if command -v shasum >/dev/null 2>&1; then
  final_apk_sha256="$(shasum -a 256 "$apk" | awk '{print $1}')"
else
  final_apk_sha256="$(sha256sum "$apk" | awk '{print $1}')"
fi
[[ "$final_apk_sha256" == "$apk_sha256" ]] || die "APK 在 metadata 生成期间发生变化"
mv -f -- "$metadata_temporary" "$metadata_output"
metadata_temporary=""

printf 'Release APK 验证通过：%s\n' "$apk"
printf '包名=%s 版本=%s(%s) SDK=%s-%s ABI=%s\n' "$package_name" "$version_name" "$version_code" "$expected_min_sdk" "$expected_target_sdk" "${actual_abis[*]}"
printf 'APK SHA-256=%s\n元数据=%s\n' "$apk_sha256" "$metadata_output"
