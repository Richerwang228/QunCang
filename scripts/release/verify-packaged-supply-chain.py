#!/usr/bin/env python3
"""Cross-check the signed APK, release metadata, SBOM, and native evidence."""

import argparse
import hashlib
import json
import os
import re
import subprocess
import sys
import tempfile
import zipfile
import xml.etree.ElementTree as ET
from pathlib import Path
from urllib.parse import unquote


def digest(value: bytes) -> str:
    return hashlib.sha256(value).hexdigest()


def file_digest(path: Path) -> str:
    return digest(path.read_bytes())


def fail(message: str) -> None:
    raise RuntimeError(message)


def verify_apk_signature(
        apksigner: Path, apk: Path, expected_certificate: str, java_home: Path,
        min_sdk_version,
) -> None:
    if not apksigner.is_file() or not os.access(apksigner, os.X_OK):
        fail(f"Pinned apksigner is missing or not executable: {apksigner}")
    command = [str(apksigner), "verify", "--Werr", "--verbose", "--print-certs"]
    if min_sdk_version is not None:
        command += ["--min-sdk-version", str(min_sdk_version)]
    command.append(str(apk))
    result = subprocess.run(
        command,
        text=True, capture_output=True, env={**os.environ, "JAVA_HOME": str(java_home)},
    )
    if result.returncode != 0:
        detail = (result.stderr or result.stdout).strip()
        fail(f"APK signature verification failed; this verifier does not trust release metadata alone: {detail}")
    fingerprints = re.findall(r"Signer #\d+ certificate SHA-256 digest: ([0-9a-fA-F]{64})", result.stdout)
    if len(fingerprints) != 1:
        fail("APK must expose exactly one signing certificate")
    if fingerprints[0].lower() != expected_certificate:
        fail("APK signing certificate does not match the pinned Release certificate")


def atomic_json(path: Path, document: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    descriptor, temporary = tempfile.mkstemp(prefix=f".{path.name}.", dir=path.parent)
    try:
        with os.fdopen(descriptor, "w", encoding="utf-8", newline="\n") as stream:
            json.dump(document, stream, ensure_ascii=False, indent=2, sort_keys=True)
            stream.write("\n")
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temporary, path)
    finally:
        try:
            os.unlink(temporary)
        except FileNotFoundError:
            pass


def maven_components(sbom: dict) -> dict[tuple[str, str, str], dict]:
    result = {}
    for component in sbom.get("components", []):
        purl = component.get("purl", "")
        if not purl.startswith("pkg:maven/") or "project_path=" in purl:
            continue
        identity = purl.removeprefix("pkg:maven/").split("?", 1)[0]
        try:
            group, artifact_version = identity.split("/", 1)
            artifact, version = artifact_version.rsplit("@", 1)
        except ValueError:
            fail(f"Malformed Maven purl in complete SBOM: {purl}")
        result[(unquote(group), unquote(artifact), unquote(version))] = component
    return result


def sha256_hash(component: dict) -> str:
    values = [item.get("content", "").lower() for item in component.get("hashes", []) if item.get("alg") == "SHA-256"]
    if len(values) != 1 or len(values[0]) != 64:
        fail(f"Maven component has no unique SHA-256 in complete SBOM: {component.get('purl')}")
    return values[0]


def pinned_release_aars(verification_path: Path, sbom: dict, gradle_cache: Path) -> list[dict]:
    components = maven_components(sbom)
    tree = ET.parse(verification_path)
    candidates = []
    for node in tree.iter():
        if node.tag.rsplit("}", 1)[-1] != "component":
            continue
        coordinate = (node.attrib.get("group", ""), node.attrib.get("name", ""), node.attrib.get("version", ""))
        sbom_component = components.get(coordinate)
        if sbom_component is None:
            continue
        for artifact in list(node):
            if artifact.tag.rsplit("}", 1)[-1] != "artifact" or not artifact.attrib.get("name", "").endswith(".aar"):
                continue
            pins = [child.attrib.get("value", "").lower() for child in list(artifact)
                    if child.tag.rsplit("}", 1)[-1] == "sha256"]
            if len(pins) != 1 or len(pins[0]) != 64:
                fail(f"Release AAR has no unique verification SHA-256: {':'.join(coordinate)}")
            artifact_name = artifact.attrib["name"]
            paths = [path for path in
                     (gradle_cache / coordinate[0] / coordinate[1] / coordinate[2]).glob(f"*/{artifact_name}")
                     if path.is_file() and file_digest(path) == pins[0]]
            if len(paths) != 1:
                fail(f"Pinned Release AAR is absent or ambiguous in the offline Gradle cache: {':'.join(coordinate)}")
            if sha256_hash(sbom_component) != pins[0]:
                fail(f"Complete SBOM and verification metadata disagree for Release AAR: {':'.join(coordinate)}")
            candidates.append({
                "coordinate": ":".join(coordinate),
                "purl": sbom_component["purl"],
                "artifact": artifact_name,
                "artifactSha256": pins[0],
                "path": paths[0],
            })
    return candidates


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--apk-dir", type=Path, required=True)
    parser.add_argument("--release-metadata", type=Path, required=True)
    parser.add_argument("--sbom", type=Path, required=True)
    parser.add_argument("--evidence", type=Path, required=True)
    parser.add_argument("--verification-metadata", type=Path, required=True)
    parser.add_argument("--gradle-cache", type=Path, required=True)
    parser.add_argument("--native-inventory-output", type=Path, required=True)
    parser.add_argument("--release-output-dir", type=Path, required=True)
    parser.add_argument("--apksigner", type=Path, required=True)
    parser.add_argument("--expected-certificate-sha256", required=True)
    parser.add_argument("--java-home", type=Path, required=True)
    parser.add_argument("--apksigner-min-sdk-version", type=int)
    args = parser.parse_args()
    release_output_dir = args.release_output_dir.resolve(strict=True)
    inventory_output = args.native_inventory_output.resolve()
    try:
        inventory_output.relative_to(release_output_dir)
    except ValueError:
        fail("Packaged native inventory output must stay inside the declared Release output directory")
    # Validate every input and metadata basename before deleting stale output.
    metadata_path = args.release_metadata.resolve(strict=True)
    sbom_path = args.sbom.resolve(strict=True)
    evidence_path = args.evidence.resolve(strict=True)
    verification_path = args.verification_metadata.resolve(strict=True)
    metadata = json.loads(metadata_path.read_text())
    sbom = json.loads(sbom_path.read_text())
    evidence = json.loads(evidence_path.read_text())
    artifact_name = metadata["artifact"]
    if not isinstance(artifact_name, str) or Path(artifact_name).name != artifact_name:
        fail("Release metadata artifact must be a basename")
    apk = args.apk_dir.resolve(strict=True) / artifact_name
    if not apk.is_file():
        fail("Release metadata APK does not exist")
    expected_certificate = args.expected_certificate_sha256.strip().lower()
    if not re.fullmatch(r"[0-9a-f]{64}", expected_certificate):
        fail("Expected Release certificate SHA-256 is malformed")
    if not args.apksigner.resolve(strict=True).is_file():
        fail("Pinned apksigner is not a regular file")
    if not args.java_home.resolve(strict=True).is_dir():
        fail("Java home is not a directory")
    if not args.gradle_cache.resolve(strict=True).is_dir():
        fail("Offline Gradle cache is not a directory")
    # A failed content verification must not leave an older successful inventory.
    inventory_output.unlink(missing_ok=True)
    if not apk.is_file() or file_digest(apk) != metadata["apkSha256"]:
        fail("Release metadata APK hash does not match the APK")
    verify_apk_signature(
        args.apksigner, apk, expected_certificate, args.java_home, args.apksigner_min_sdk_version
    )
    if metadata.get("certificateSha256", "").lower() != expected_certificate:
        fail("Release metadata certificate does not match the pinned Release certificate")
    if file_digest(sbom_path) != evidence["sbom"]["sha256"]:
        fail("Supply-chain evidence does not bind the complete SBOM")
    if file_digest(verification_path) != evidence["gradle"]["verificationMetadataSha256"]:
        fail("Supply-chain evidence does not bind the Gradle verification metadata")
    root = sbom.get("metadata", {}).get("component", {})
    properties = {item["name"]: item["value"] for item in root.get("properties", [])}
    identity = (properties.get("com.wangzexiang.quncang.applicationId"),
                properties.get("com.wangzexiang.quncang.versionName"),
                properties.get("com.wangzexiang.quncang.versionCode"))
    expected = (metadata["packageName"], metadata["versionName"], str(metadata["versionCode"]))
    if identity != expected or root.get("name") != expected[0] or root.get("version") != f"{expected[1]}+{expected[2]}":
        fail("Release metadata and CycloneDX application identity disagree")
    sbom_native = {}
    for item in sbom.get("components", []):
        if item.get("name") != "libtdjni.so":
            continue
        props = {prop["name"]: prop["value"] for prop in item.get("properties", [])}
        hashes = [value["content"] for value in item.get("hashes", []) if value.get("alg") == "SHA-256"]
        if len(hashes) != 1 or "com.wangzexiang.quncang.abi" not in props:
            fail("Malformed libtdjni component in complete SBOM")
        sbom_native[props["com.wangzexiang.quncang.abi"]] = hashes[0]
    evidence_native = {item["abi"]: item["libtdjniSha256"] for item in evidence["native"]["artifacts"]}
    packaged_abis = sorted(metadata["abis"])
    if sbom_native != evidence_native:
        fail("SBOM and native build evidence ABI inventories disagree")
    if not packaged_abis or not set(packaged_abis).issubset(sbom_native):
        fail("Release metadata contains an ABI absent from native build evidence")
    license_entries = {
        "META-INF/LICENSE-TDLIB.txt": evidence["licenses"]["tdlibSha256"],
        "META-INF/LICENSE-OPENSSL-3.5.txt": evidence["licenses"]["opensslSha256"],
        "META-INF/LICENSE-LLVM-LIBCXX.txt": evidence["licenses"]["libcxxSha256"],
    }
    release_aars = pinned_release_aars(verification_path, sbom, args.gradle_cache)
    native_inventory = []
    with zipfile.ZipFile(apk) as archive:
        packaged_native_entries = sorted(
            name for name in archive.namelist()
            if len(name.split("/")) == 3 and name.startswith("lib/") and name.endswith(".so")
        )
        if not packaged_native_entries:
            fail("Verified Release APK contains no native libraries")
        if len(packaged_native_entries) != len(set(packaged_native_entries)):
            fail("Verified Release APK contains duplicate native library entries")
        actual_abis = sorted({
            parts[1]
            for name in archive.namelist()
            for parts in (name.split("/"),)
            if len(parts) == 3 and parts[0] == "lib" and name.endswith(".so")
        })
        if actual_abis != packaged_abis:
            fail("Release metadata ABI inventory does not match the signed APK")
        for name in packaged_native_entries:
            _, abi, library_name = name.split("/")
            actual_bytes = archive.read(name)
            actual_hash = digest(actual_bytes)
            if library_name == "libtdjni.so":
                if sbom_native.get(abi) != actual_hash:
                    fail(f"Verified Release APK native hash disagrees with SBOM for {abi}")
                tdlib_component = next(
                    (item for item in sbom["components"]
                     if item.get("name") == "libtdjni.so" and
                     {prop["name"]: prop["value"] for prop in item.get("properties", [])}.get(
                         "com.wangzexiang.quncang.abi") == abi),
                    None,
                )
                if tdlib_component is None:
                    fail(f"Complete SBOM is missing the packaged libtdjni component for {abi}")
                source = {
                    "type": "reproducible-local-build",
                    "component": tdlib_component["bom-ref"],
                    "buildManifest": "tdlib-runtime/BUILD-MANIFEST.txt",
                    "buildManifestSha256": evidence["native"]["manifestSha256"],
                }
            else:
                origins = []
                aar_entry = f"jni/{abi}/{library_name}"
                for candidate in release_aars:
                    try:
                        with zipfile.ZipFile(candidate["path"]) as aar:
                            if digest(aar.read(aar_entry)) == actual_hash:
                                origins.append(candidate)
                    except KeyError:
                        continue
                if len(origins) != 1:
                    fail(f"Verified Release APK native library has no unique pinned Release source: {name}")
                origin = origins[0]
                source = {
                    "type": "pinned-maven-aar",
                    "coordinate": origin["coordinate"],
                    "purl": origin["purl"],
                    "artifact": origin["artifact"],
                    "artifactSha256": origin["artifactSha256"],
                    "entry": aar_entry,
                }
            native_inventory.append({
                "apkEntry": name,
                "abi": abi,
                "library": library_name,
                "sha256": actual_hash,
                "size": len(actual_bytes),
                "source": source,
            })
        expected_tdlib_entries = {f"lib/{abi}/libtdjni.so" for abi in packaged_abis}
        if not expected_tdlib_entries.issubset({item["apkEntry"] for item in native_inventory}):
            fail("Verified Release APK is missing an expected libtdjni.so")
        for name, expected_hash in license_entries.items():
            try:
                actual = digest(archive.read(name))
            except KeyError:
                fail(f"Verified Release APK is missing {name}")
            if actual != expected_hash:
                fail(f"Verified Release APK license hash disagrees with evidence: {name}")
    inventory_document = {
        "schemaVersion": 1,
        "apk": metadata["artifact"],
        "apkSha256": metadata["apkSha256"],
        "libraries": native_inventory,
    }
    atomic_json(inventory_output, inventory_document)
    if json.loads(inventory_output.read_text()) != inventory_document:
        fail("Packaged native inventory JSON round-trip failed")
    if file_digest(apk) != metadata["apkSha256"]:
        fail("Verified Release APK changed while packaged native evidence was generated")
    print("Cryptographically verified Release APK supply-chain cross-check passed")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except (RuntimeError, KeyError, ValueError, zipfile.BadZipFile) as exc:
        print(f"packaged supply-chain verification failed: {exc}", file=sys.stderr)
        raise SystemExit(1)
