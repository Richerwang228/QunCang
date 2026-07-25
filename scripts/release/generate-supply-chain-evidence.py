#!/usr/bin/env python3
"""Merge the JVM and native release inventory and fail closed on missing evidence."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import subprocess
import sys
import tarfile
import xml.etree.ElementTree as ET
from pathlib import Path

SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
POLLUTION_RE = re.compile(r"(^|[-_.:/?&])(debug|test|androidtest|lint|ksp)([-_.:/?&=]|$)", re.I)


def fail(message: str) -> None:
    raise RuntimeError(message)


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def require_file(path: Path, label: str) -> Path:
    if not path.is_file() or path.stat().st_size == 0:
        fail(f"Missing or empty {label}: {path}")
    return path


def parse_manifest(path: Path, runtime: Path) -> tuple[dict[str, str], list[dict[str, str]]]:
    values: dict[str, str] = {}
    files: list[dict[str, str]] = []
    for raw in require_file(path, "TDLib BUILD-MANIFEST").read_text().splitlines():
        line = raw.strip()
        if not line:
            continue
        match = re.fullmatch(r"([0-9a-f]{64})\s{2}(.+)", line)
        if match:
            expected, relative = match.groups()
            artifact = runtime / relative
            require_file(artifact, f"manifest artifact {relative}")
            actual = sha256(artifact)
            if actual != expected:
                fail(f"TDLib manifest hash mismatch for {relative}: {actual} != {expected}")
            files.append({"path": relative, "sha256": actual})
            continue
        if "=" not in line:
            fail(f"Malformed TDLib manifest line: {raw}")
        key, value = line.split("=", 1)
        if key in values or not key or not value:
            fail(f"Duplicate or empty TDLib manifest key: {key}")
        values[key] = value
    required = {
        "tdlib.commit", "tdlib.version", "tdlib.source.sha256", "android.ndk",
        "android.cmake", "openssl.version", "openssl.source.sha256", "abis",
        "linker.max_page_size",
    }
    missing = sorted(required - values.keys())
    if missing:
        fail(f"TDLib manifest is missing keys: {', '.join(missing)}")
    for key in ("tdlib.source.sha256", "openssl.source.sha256"):
        if not SHA256_RE.fullmatch(values[key]):
            fail(f"Invalid SHA-256 in TDLib manifest: {key}")
    abis = values["abis"].split(",")
    if abis != ["arm64-v8a", "x86_64"]:
        fail(f"Unexpected TDLib ABI inventory: {abis}")
    expected_native = {f"generated/jniLibs/{abi}/libtdjni.so" for abi in abis}
    recorded = {item["path"] for item in files}
    if not expected_native.issubset(recorded):
        fail("TDLib manifest does not hash both required libtdjni.so files")
    return values, files


def license(name: str, identifier: str) -> dict:
    # CycloneDX 1.6 models SPDX id and free-form name as mutually exclusive.
    return {"license": {"id": identifier}}


def license_name(name: str) -> dict:
    return {"license": {"name": name}}


def license_expression(expression: str) -> dict:
    return {"expression": expression}


def component(ref: str, name: str, version: str, hashes: list[str], licenses: list[dict], **extra) -> dict:
    value = {"type": "library", "bom-ref": ref, "name": name, "version": version}
    if hashes:
        value["hashes"] = [{"alg": "SHA-256", "content": item} for item in sorted(set(hashes))]
    if licenses:
        value["licenses"] = licenses
    value.update(extra)
    return value


def parse_properties(path: Path) -> dict[str, str]:
    result: dict[str, str] = {}
    for raw in require_file(path, "native provenance pins").read_text().splitlines():
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        if "=" not in line:
            fail(f"Malformed provenance line: {raw}")
        key, value = line.split("=", 1)
        if not key or not value or key in result:
            fail(f"Duplicate or empty provenance pin: {key}")
        result[key] = value
    return result


def archive_member(archive: Path, suffix: str) -> bytes:
    with tarfile.open(require_file(archive, "source archive"), "r:gz") as source:
        matches = [member for member in source.getmembers() if member.isfile() and member.name.endswith(suffix)]
        if len(matches) != 1:
            fail(f"Expected exactly one {suffix} in {archive}, found {len(matches)}")
        stream = source.extractfile(matches[0])
        if stream is None:
            fail(f"Unable to read {suffix} from {archive}")
        return stream.read()


def bytes_sha256(value: bytes) -> str:
    return hashlib.sha256(value).hexdigest()


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--project-root", type=Path, required=True)
    parser.add_argument("--jvm-sbom", type=Path, required=True)
    parser.add_argument("--output-dir", type=Path, required=True)
    parser.add_argument("--application-id", required=True)
    parser.add_argument("--version-name", required=True)
    parser.add_argument("--version-code", type=int, required=True)
    parser.add_argument("--android-sdk", type=Path, default=Path(os.environ.get("ANDROID_SDK_ROOT", Path.home() / "Library/Android/sdk")))
    args = parser.parse_args()
    root = args.project_root.resolve()
    runtime = root / "tdlib-runtime"
    lockfile = require_file(root / "app/gradle.lockfile", "release dependency lock")
    verification = require_file(root / "gradle/verification-metadata.xml", "Gradle verification metadata")
    wrapper = require_file(root / "gradle/wrapper/gradle-wrapper.properties", "Gradle wrapper properties")
    wrapper_text = wrapper.read_text()
    required_wrapper_hash = "f397b287023acdba1e9f6fc5ea72d22dd63669d59ed4a289a29b1a76eee151c6"
    if f"distributionSha256Sum={required_wrapper_hash}" not in wrapper_text:
        fail("Gradle wrapper distribution checksum is absent or incorrect")

    pins_path = root / "config/supply-chain-provenance.properties"
    pins = parse_properties(pins_path)
    required_pins = {
        "tdlib.commit", "tdlib.version", "tdlib.source.url", "tdlib.source.sha256", "tdlib.license.sha256",
        "openssl.version", "openssl.source.url", "openssl.source.sha256", "openssl.license.sha256",
        "sqlite.version", "sqlite.source.path", "sqlite.source.sha256", "sqlite.public_domain.marker",
        "android.ndk", "android.ndk.notice.sha256", "android.ndk.libcxx.license.sha256",
    }
    missing_pins = sorted(required_pins - pins.keys())
    if missing_pins:
        fail(f"Native provenance is missing pins: {', '.join(missing_pins)}")
    manifest_values, manifest_files = parse_manifest(runtime / "BUILD-MANIFEST.txt", runtime)
    manifest_pin_map = {
        "tdlib.commit": "tdlib.commit", "tdlib.version": "tdlib.version",
        "tdlib.source.sha256": "tdlib.source.sha256", "openssl.version": "openssl.version",
        "openssl.source.sha256": "openssl.source.sha256", "android.ndk": "android.ndk",
    }
    for manifest_key, pin_key in manifest_pin_map.items():
        if manifest_values[manifest_key] != pins[pin_key]:
            fail(f"BUILD-MANIFEST disagrees with independent provenance pin: {manifest_key}")
    td_archive = require_file(root / f".tdlib-build/cache/tdlib-{pins['tdlib.commit']}.tar.gz", "pinned TDLib source archive")
    openssl_archive = require_file(root / f".tdlib-build/cache/openssl-{pins['openssl.version']}.tar.gz", "pinned OpenSSL source archive")
    if sha256(td_archive) != pins["tdlib.source.sha256"] or sha256(openssl_archive) != pins["openssl.source.sha256"]:
        fail("A pinned native source archive hash does not match independent provenance")
    sqlite_source = archive_member(td_archive, "/" + pins["sqlite.source.path"])
    if bytes_sha256(sqlite_source) != pins["sqlite.source.sha256"]:
        fail("SQLite source hash does not match independent provenance")
    sqlite_text = sqlite_source.decode("utf-8", errors="strict")
    if not re.search(rf'^#define\s+SQLITE_VERSION\s+"{re.escape(pins["sqlite.version"])}"$', sqlite_text, re.M) or pins["sqlite.public_domain.marker"] not in sqlite_text:
        fail("SQLite version or public-domain evidence is absent from the verified source")
    td_license = require_file(runtime / "src/main/resources/META-INF/LICENSE-TDLIB.txt", "TDLib license")
    openssl_license = require_file(runtime / "src/main/resources/META-INF/LICENSE-OPENSSL-3.5.txt", "OpenSSL license")
    libcxx_license = require_file(runtime / "src/main/resources/META-INF/LICENSE-LLVM-LIBCXX.txt", "LLVM libc++ license")
    if sha256(td_license) != pins["tdlib.license.sha256"] or sha256(openssl_license) != pins["openssl.license.sha256"]:
        fail("Packaged native license text hash does not match independent provenance")
    if sha256(libcxx_license) != pins["android.ndk.libcxx.license.sha256"]:
        fail("Packaged LLVM libc++ license text hash does not match independent provenance")
    if bytes_sha256(archive_member(td_archive, f"td-{pins['tdlib.commit']}/LICENSE_1_0.txt")) != pins["tdlib.license.sha256"]:
        fail("TDLib source archive license does not match the packaged license")
    if bytes_sha256(archive_member(openssl_archive, f"openssl-{pins['openssl.version']}/LICENSE.txt")) != pins["openssl.license.sha256"]:
        fail("OpenSSL source archive license does not match the packaged license")

    try:
        jvm = json.loads(require_file(args.jvm_sbom, "CycloneDX JVM SBOM").read_text())
    except (ValueError, OSError) as exc:
        fail(f"Invalid JVM SBOM: {exc}")
    if jvm.get("bomFormat") != "CycloneDX" or jvm.get("specVersion") != "1.6":
        fail("JVM SBOM is not CycloneDX JSON 1.6")
    jvm.pop("serialNumber", None)
    metadata = jvm.setdefault("metadata", {})
    metadata.pop("timestamp", None)
    metadata.pop("tools", None)
    metadata.pop("manufacture", None)
    metadata.pop("supplier", None)

    components = jvm.setdefault("components", [])
    dependencies = jvm.setdefault("dependencies", [])
    refs = {item.get("bom-ref") for item in components if item.get("bom-ref")}
    root_component = metadata.get("component", {})
    root_ref = root_component.get("bom-ref")
    if not root_ref:
        fail("JVM SBOM metadata.component has no bom-ref")
    expected_component_version = f"{args.version_name}+{args.version_code}"
    if root_component.get("name") != args.application_id or root_component.get("version") != expected_component_version:
        fail("CycloneDX application component is not bound to the Release variant identity")
    root_component["properties"] = sorted([
        {"name": "com.wangzexiang.quncang.applicationId", "value": args.application_id},
        {"name": "com.wangzexiang.quncang.versionName", "value": args.version_name},
        {"name": "com.wangzexiang.quncang.versionCode", "value": str(args.version_code)},
    ], key=lambda item: item["name"])
    refs.add(root_ref)
    dependency_map = {item.get("ref"): set(item.get("dependsOn", [])) for item in dependencies}
    if root_ref not in dependency_map:
        fail("JVM SBOM does not contain the application dependency root")
    all_dependency_refs = set(dependency_map)
    for targets in dependency_map.values():
        all_dependency_refs.update(targets)
    unknown = sorted(all_dependency_refs - refs)
    if unknown:
        fail(f"JVM SBOM dependency graph references absent components: {unknown[:3]}")
    reachable, pending = set(), [root_ref]
    while pending:
        ref = pending.pop()
        if ref in reachable:
            continue
        reachable.add(ref)
        pending.extend(dependency_map.get(ref, ()))
    unreachable = sorted(refs - reachable)
    if unreachable:
        fail(f"JVM SBOM contains components outside release dependency graph: {unreachable[:3]}")

    lock_coordinates = set()
    for line in lockfile.read_text().splitlines():
        if line.startswith("#") or not line.strip():
            continue
        coordinate = line.split("=", 1)[0]
        if coordinate.count(":") >= 2:
            lock_coordinates.add(coordinate)
    tree = ET.parse(verification)
    verification_nodes = {node.tag.rsplit("}", 1)[-1]: (node.text or "").strip() for node in tree.iter()}
    if verification_nodes.get("verify-metadata") != "true":
        fail("Gradle dependency verification must verify repository metadata")
    signatures_enabled = verification_nodes.get("verify-signatures") == "true"
    artifact_nodes = [node for node in tree.iter() if node.tag.rsplit("}", 1)[-1] == "artifact"]
    checksum_pinned_artifacts = [
        node for node in artifact_nodes
        if any(child.tag.rsplit("}", 1)[-1] == "sha256" and SHA256_RE.fullmatch(child.attrib.get("value", ""))
               for child in list(node))
    ]
    if not artifact_nodes or len(checksum_pinned_artifacts) != len(artifact_nodes):
        fail("Every Gradle verification artifact must have an exact SHA-256 pin")
    verified_coordinates = {
        f"{node.attrib['group']}:{node.attrib['name']}:{node.attrib['version']}"
        for node in tree.iter()
        if node.tag.rsplit("}", 1)[-1] == "component"
        if {"group", "name", "version"}.issubset(node.attrib)
    }
    trusted_keys = [node for node in tree.iter() if node.tag.rsplit("}", 1)[-1] == "trusted-key"]
    signature_baseline = {
        "configuredVerifySignatures": signatures_enabled,
        "configuredVerifyMetadata": True,
        "checksumOnlyMode": not signatures_enabled,
        "sha256PinnedArtifactCount": len(checksum_pinned_artifacts),
        "trustedPgpKeyCount": len(trusted_keys),
        "independentPgpTrustEstablished": False,
        "status": (
            "PGP verification enabled, but independent trust is not established; exact SHA-256 pins remain authoritative"
            if signatures_enabled else
            "offline checksum-only mode: remote PGP key discovery disabled; every accepted artifact and metadata file is pinned by exact SHA-256"
        ),
    }
    for item in components:
        text = " ".join(str(item.get(key, "")) for key in ("name", "purl", "bom-ref"))
        if POLLUTION_RE.search(text):
            fail(f"Non-release component polluted the SBOM: {text}")
        purl = item.get("purl", "")
        match = re.match(r"pkg:maven/([^/]+)/([^@]+)@([^?]+)", purl)
        if match and "project_path=" not in purl:
            coordinate = ":".join(match.groups())
            if coordinate not in lock_coordinates:
                fail(f"SBOM dependency is absent from release lock: {coordinate}")
            if coordinate not in verified_coordinates:
                fail(f"SBOM dependency is absent from verification metadata: {coordinate}")

    android_sqlite = [item for item in components if item.get("name") in {"sqlite", "sqlite-android", "sqlite-framework", "sqlite-framework-android"}]
    if not android_sqlite:
        fail("Release JVM SBOM does not contain the SQLite runtime")

    ndk_version = manifest_values["android.ndk"]
    ndk_root = args.android_sdk / "ndk" / ndk_version
    ndk_source = require_file(ndk_root / "source.properties", "pinned Android NDK source.properties")
    ndk_notice = require_file(ndk_root / "NOTICE", "pinned Android NDK NOTICE")
    if sha256(ndk_notice) != pins["android.ndk.notice.sha256"]:
        fail("Android NDK NOTICE hash does not match independent provenance")
    prebuilt_roots = list((ndk_root / "toolchains/llvm/prebuilt").glob("*"))
    prebuilt = next((path for path in prebuilt_roots if path.is_dir()), None)
    if prebuilt is None:
        fail(f"NDK prebuilt toolchain is missing under {ndk_root}")
    readelf = require_file(prebuilt / "bin/llvm-readelf", "NDK llvm-readelf")

    native_components: list[dict] = []
    native_refs: list[str] = []
    td_ref = f"pkg:github/tdlib/td@{manifest_values['tdlib.commit']}"
    openssl_ref = f"pkg:generic/openssl@{manifest_values['openssl.version']}"
    sqlite_ref = f"pkg:generic/sqlite@{pins['sqlite.version']}?embedded-in=tdlib"
    ndk_ref = f"pkg:generic/android-ndk@{ndk_version}"
    native_components += [
        component(td_ref, "TDLib", manifest_values["tdlib.version"], [manifest_values["tdlib.source.sha256"]], [license("Boost Software License 1.0", "BSL-1.0")], purl=td_ref),
        component(openssl_ref, "OpenSSL", manifest_values["openssl.version"], [manifest_values["openssl.source.sha256"]], [license("Apache License 2.0", "Apache-2.0")], purl=openssl_ref),
        component(sqlite_ref, "SQLite", pins["sqlite.version"], [pins["sqlite.source.sha256"]], [license_name("Public Domain")], purl=sqlite_ref,
            properties=[{"name": "com.wangzexiang.quncang.public-domain-evidence", "value": pins["sqlite.public_domain.marker"]}]),
        component(ndk_ref, "Android NDK", ndk_version, [], [], purl=ndk_ref,
            properties=[
                {"name": "com.wangzexiang.quncang.source-properties-sha256", "value": sha256(ndk_source)},
                {"name": "com.wangzexiang.quncang.notice-sha256", "value": sha256(ndk_notice)},
            ]),
    ]
    native_refs += [td_ref, openssl_ref, sqlite_ref, ndk_ref]
    native_dependencies = {td_ref: [openssl_ref, sqlite_ref, ndk_ref], openssl_ref: [], sqlite_ref: [], ndk_ref: []}
    native_evidence = []
    system_refs: set[str] = set()
    abi_triplets = {"arm64-v8a": "aarch64-linux-android", "x86_64": "x86_64-linux-android"}
    file_hashes = {entry["path"]: entry["sha256"] for entry in manifest_files}
    for abi, triplet in abi_triplets.items():
        relative = f"generated/jniLibs/{abi}/libtdjni.so"
        so = require_file(runtime / relative, f"TDLib JNI {abi}")
        so_hash = file_hashes.get(relative)
        if so_hash != sha256(so):
            fail(f"Unverified TDLib JNI artifact: {abi}")
        so_ref = f"pkg:generic/libtdjni@{manifest_values['tdlib.version']}?arch={abi}"
        result = subprocess.run([str(readelf), "-d", str(so)], check=True, text=True, capture_output=True)
        needed = sorted(set(re.findall(r"Shared library: \[([^]]+)]", result.stdout)))
        if not needed:
            fail(f"No dynamic dependency evidence found for {abi} libtdjni.so")
        for library in needed:
            system_ref = f"pkg:generic/android-system-{library}@{ndk_version}?arch={abi}"
            if system_ref not in system_refs:
                system_refs.add(system_ref)
                native_components.append({"type": "library", "bom-ref": system_ref, "name": library,
                    "version": "platform-provided", "scope": "required",
                    "properties": [{"name": "com.wangzexiang.quncang.provided-by", "value": "Android platform; external to APK"}]})
            native_dependencies.setdefault(system_ref, [])
        native_components.append(component(so_ref, "libtdjni.so", manifest_values["tdlib.version"], [so_hash], [license("Boost Software License 1.0", "BSL-1.0")],
            properties=[{"name": "com.wangzexiang.quncang.abi", "value": abi}]))
        native_refs.append(so_ref)
        native_dependencies[so_ref] = [td_ref, openssl_ref, sqlite_ref, ndk_ref] + sorted(ref for ref in system_refs if f"arch={abi}" in ref)
        libcxx = require_file(prebuilt / f"sysroot/usr/lib/{triplet}/libc++_static.a", f"NDK libc++ static archive {abi}")
        libcxx_ref = f"pkg:generic/llvm-libcxx@{ndk_version}?arch={abi}&link=static"
        native_components.append(component(libcxx_ref, "libc++_static.a", ndk_version, [sha256(libcxx)], [license_expression("Apache-2.0 WITH LLVM-exception")],
            properties=[
                {"name": "com.wangzexiang.quncang.linkage", "value": "static"},
                {"name": "com.wangzexiang.quncang.ndk-notice-sha256", "value": sha256(ndk_notice)},
            ]))
        native_refs.append(libcxx_ref)
        native_dependencies[libcxx_ref] = [ndk_ref]
        native_dependencies[so_ref].append(libcxx_ref)
        native_evidence.append({"abi": abi, "libtdjniSha256": so_hash, "libcxxStaticSha256": sha256(libcxx), "needed": needed})

    components.extend(native_components)
    root_deps = dependency_map[root_ref]
    root_deps.update(native_refs)
    merged_dependencies = {item.get("ref"): set(item.get("dependsOn", [])) for item in dependencies}
    merged_dependencies[root_ref] = root_deps
    for ref, targets in native_dependencies.items():
        merged_dependencies.setdefault(ref, set()).update(targets)
    all_refs = {root_ref} | {item["bom-ref"] for item in components}
    for ref, targets in merged_dependencies.items():
        if ref not in all_refs or not targets.issubset(all_refs):
            fail(f"Merged SBOM contains an invalid dependency reference: {ref}")
    jvm["components"] = sorted(components, key=lambda item: item["bom-ref"])
    jvm["dependencies"] = [{"ref": ref, "dependsOn": sorted(targets)} for ref, targets in sorted(merged_dependencies.items())]
    jvm["version"] = 1

    output = args.output_dir
    output.mkdir(parents=True, exist_ok=True)
    complete = output / "application-complete.cdx.json"
    complete.write_text(json.dumps(jvm, ensure_ascii=False, sort_keys=True, separators=(",", ":")) + "\n")
    complete_hash = sha256(complete)
    (output / "application-complete.cdx.json.sha256").write_text(f"{complete_hash}  {complete.name}\n")
    evidence = {
        "schemaVersion": 2,
        "sbom": {"path": complete.name, "sha256": complete_hash, "format": "CycloneDX JSON 1.6"},
        "gradle": {"wrapperPropertiesSha256": sha256(wrapper), "releaseLockSha256": sha256(lockfile),
                   "verificationMetadataSha256": sha256(verification), "verification": signature_baseline},
        "provenance": {"pinsSha256": sha256(pins_path), "tdlibArchiveSha256": sha256(td_archive),
                       "opensslArchiveSha256": sha256(openssl_archive), "sqliteSourceSha256": pins["sqlite.source.sha256"]},
        "native": {"manifestSha256": sha256(runtime / "BUILD-MANIFEST.txt"), "tdlibSourceSha256": manifest_values["tdlib.source.sha256"],
                   "opensslSourceSha256": manifest_values["openssl.source.sha256"], "sqliteVersion": pins["sqlite.version"],
                   "ndkSourcePropertiesSha256": sha256(ndk_source), "ndkNoticeSha256": sha256(ndk_notice),
                   "artifacts": sorted(native_evidence, key=lambda item: item["abi"])},
        "licenses": {
            "tdlibSha256": sha256(td_license),
            "opensslSha256": sha256(openssl_license),
            "libcxxSha256": sha256(libcxx_license),
        },
    }
    (output / "supply-chain-evidence.json").write_text(json.dumps(evidence, ensure_ascii=False, sort_keys=True, separators=(",", ":")) + "\n")
    print(f"Supply-chain evidence verified: {complete_hash}")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except (RuntimeError, subprocess.CalledProcessError) as exc:
        print(f"supply-chain verification failed: {exc}", file=sys.stderr)
        raise SystemExit(1)
