#!/usr/bin/env python3
"""Destructive-input contract tests run only inside disposable temporary trees."""

from __future__ import annotations

import json
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
import zipfile
import hashlib
import os
from pathlib import Path


SOURCE = Path(__file__).resolve().parents[2]
GENERATOR = SOURCE / "scripts/release/generate-supply-chain-evidence.py"
PACKAGED_VERIFIER = SOURCE / "scripts/release/verify-packaged-supply-chain.py"
SDK = Path.home() / "Library/Android/sdk"
APKSIGNER = SDK / "build-tools/35.0.0/apksigner"
AAPT2 = SDK / "build-tools/35.0.0/aapt2"


def fixture(destination: Path) -> tuple[Path, Path]:
    for relative in ("app/gradle.lockfile", "gradle/verification-metadata.xml", "gradle/wrapper/gradle-wrapper.properties", "tdlib-runtime/BUILD-MANIFEST.txt", "config/supply-chain-provenance.properties"):
        target = destination / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(SOURCE / relative, target)
    shutil.copytree(SOURCE / "tdlib-runtime/generated", destination / "tdlib-runtime/generated")
    shutil.copytree(SOURCE / "tdlib-runtime/src/main/resources", destination / "tdlib-runtime/src/main/resources")
    cache = destination / ".tdlib-build/cache"
    cache.mkdir(parents=True)
    for archive in (SOURCE / ".tdlib-build/cache").glob("*.tar.gz"):
        (cache / archive.name).symlink_to(archive)
    sbom = destination / "application-jvm.cdx.json"
    shutil.copy2(SOURCE / "app/build/reports/sbom/application-jvm.cdx.json", sbom)
    return destination, sbom


def run(root: Path, sbom: Path) -> subprocess.CompletedProcess[str]:
    return subprocess.run([sys.executable, str(GENERATOR), "--project-root", str(root), "--jvm-sbom", str(sbom),
        "--output-dir", str(root / "out"), "--android-sdk", str(SDK),
        "--application-id", "com.wangzexiang.quncang", "--version-name", "0.1.0", "--version-code", "1"], text=True, capture_output=True)


def expect_failure(label: str, mutate) -> None:
    with tempfile.TemporaryDirectory(prefix="tla-supply-chain-") as temporary:
        root, sbom = fixture(Path(temporary))
        mutate(root, sbom)
        result = run(root, sbom)
        if result.returncode == 0:
            raise RuntimeError(f"negative contract unexpectedly passed: {label}")
        print(f"PASS negative: {label}")


def remove_lock(root: Path, _: Path) -> None:
    (root / "app/gradle.lockfile").unlink()


def tamper_native(root: Path, _: Path) -> None:
    with (root / "tdlib-runtime/generated/jniLibs/arm64-v8a/libtdjni.so").open("ab") as stream:
        stream.write(b"tamper")


def tamper_license(root: Path, _: Path) -> None:
    (root / "tdlib-runtime/src/main/resources/META-INF/LICENSE-TDLIB.txt").write_text("tampered\n")


def remove_metadata_dependency(root: Path, sbom: Path) -> None:
    document = json.loads(sbom.read_text())
    candidate = next(item for item in document["components"] if item.get("purl", "").startswith("pkg:maven/") and "project_path=" not in item.get("purl", ""))
    import re
    match = re.match(r"pkg:maven/([^/]+)/([^@]+)@([^?]+)", candidate["purl"])
    assert match
    tree = ET.parse(root / "gradle/verification-metadata.xml")
    parent = next(node for node in tree.iter() if node.tag.rsplit("}", 1)[-1] == "components")
    victim = next(node for node in list(parent) if (node.attrib.get("group"), node.attrib.get("name"), node.attrib.get("version")) == match.groups())
    parent.remove(victim)
    tree.write(root / "gradle/verification-metadata.xml", encoding="utf-8", xml_declaration=True)


def pollute_sbom(_: Path, sbom: Path) -> None:
    document = json.loads(sbom.read_text())
    ref = "pkg:maven/example/debug-helper@1.0"
    document["components"].append({"type": "library", "bom-ref": ref, "name": "debug-helper", "version": "1.0", "purl": ref})
    document["dependencies"][0].setdefault("dependsOn", []).append(ref)
    document["dependencies"].append({"ref": ref, "dependsOn": []})
    sbom.write_text(json.dumps(document))


def self_report_double_change(root: Path, _: Path) -> None:
    manifest = root / "tdlib-runtime/BUILD-MANIFEST.txt"
    manifest.write_text(manifest.read_text().replace("tdlib.source.sha256=c2ce562d15055a2f21be91392d096352f89c17b3dfafe6a9085a89905784ea3f", "tdlib.source.sha256=" + "0" * 64))
    pins = root / "config/supply-chain-provenance.properties"
    pins.write_text(pins.read_text().replace("tdlib.source.sha256=c2ce562d15055a2f21be91392d096352f89c17b3dfafe6a9085a89905784ea3f", "tdlib.source.sha256=" + "0" * 64))


def tamper_sqlite_pin(root: Path, _: Path) -> None:
    pins = root / "config/supply-chain-provenance.properties"
    pins.write_text(pins.read_text().replace("sqlite.source.sha256=5a7920630b14e0ac98738124e973b1ee44fda6a5f8e220e155f9c642cff8c225", "sqlite.source.sha256=" + "0" * 64))


def remove_artifact_checksum(root: Path, _: Path) -> None:
    metadata = root / "gradle/verification-metadata.xml"
    tree = ET.parse(metadata)
    artifact = next(node for node in tree.iter() if node.tag.rsplit("}", 1)[-1] == "artifact")
    checksum = next(node for node in list(artifact) if node.tag.rsplit("}", 1)[-1] == "sha256")
    artifact.remove(checksum)
    tree.write(metadata, encoding="utf-8", xml_declaration=True)


def disable_metadata_verification(root: Path, _: Path) -> None:
    metadata = root / "gradle/verification-metadata.xml"
    metadata.write_text(metadata.read_text().replace(
        "<verify-metadata>true</verify-metadata>",
        "<verify-metadata>false</verify-metadata>",
    ))


def malformed_artifact_checksum(root: Path, _: Path) -> None:
    metadata = root / "gradle/verification-metadata.xml"
    tree = ET.parse(metadata)
    checksum = next(node for node in tree.iter() if node.tag.rsplit("}", 1)[-1] == "sha256")
    checksum.set("value", "f" * 63)
    tree.write(metadata, encoding="utf-8", xml_declaration=True)


def unspecified_application(_: Path, sbom: Path) -> None:
    document = json.loads(sbom.read_text())
    document["metadata"]["component"]["name"] = "app"
    document["metadata"]["component"]["version"] = "unspecified"
    sbom.write_text(json.dumps(document))


def drift_lock(root: Path, _: Path) -> None:
    lock = root / "app/gradle.lockfile"
    lines = lock.read_text().splitlines()
    victim = next(index for index, line in enumerate(lines) if line and not line.startswith("#") and line.count(":") >= 2)
    del lines[victim]
    lock.write_text("\n".join(lines) + "\n")


def wrong_wrapper(root: Path, _: Path) -> None:
    wrapper = root / "gradle/wrapper/gradle-wrapper.properties"
    wrapper.write_text(wrapper.read_text().replace("f397b287023acdba1e9f6fc5ea72d22dd63669d59ed4a289a29b1a76eee151c6", "0" * 64))


def packaged_native_mismatch(root: Path) -> None:
    out = root / "out"
    apk_dir = root / "apk"
    apk_dir.mkdir()
    apk = apk_dir / "contract.apk"
    bundled = Path("/Applications/Android Studio.app/Contents/jbr/Contents/Home/bin/keytool")
    keytool = str(bundled) if bundled.is_file() else shutil.which("keytool")
    if not keytool or not APKSIGNER.is_file() or not AAPT2.is_file():
        raise RuntimeError("keytool and pinned Android build-tools are required for packaged verifier contracts")
    keystore = root / "packaged-verifier-contract.p12"
    password = "packaged-verifier-contract"
    subprocess.run([
        keytool, "-genkeypair", "-alias", "release", "-keyalg", "RSA", "-keysize", "2048",
        "-validity", "2", "-dname", "CN=Packaged Verifier Contract", "-storetype", "PKCS12",
        "-keystore", str(keystore), "-storepass", password, "-keypass", password,
    ], check=True, capture_output=True)
    certificate = subprocess.run([
        keytool, "-exportcert", "-alias", "release", "-keystore", str(keystore),
        "-storepass", password,
    ], check=True, capture_output=True).stdout
    certificate_sha256 = hashlib.sha256(certificate).hexdigest()
    graphics_aar = next((Path.home() / ".gradle/caches/modules-2/files-2.1/androidx.graphics/graphics-path/1.0.1").glob(
        "*/graphics-path-1.0.1.aar"))
    def graphics_library(abi: str) -> bytes:
        with zipfile.ZipFile(graphics_aar) as archive:
            return archive.read(f"jni/{abi}/libandroidx.graphics.path.so")
    def sign_apk() -> None:
        result = subprocess.run([
            str(APKSIGNER), "sign", "--ks", str(keystore), "--ks-key-alias", "release",
            "--ks-pass", f"pass:{password}", "--key-pass", f"pass:{password}",
            "--min-sdk-version", "29", str(apk),
        ], text=True, capture_output=True, env={**os.environ, "JAVA_HOME": str(bundled.parents[1])})
        if result.returncode != 0:
            raise RuntimeError(f"unable to sign packaged verifier fixture: {result.stderr}")

    def write_apk(tamper_tdlib: bool = False, tamper_graphics: bool = False, signed: bool = True) -> None:
        manifest_xml = root / "AndroidManifest.xml"
        manifest_xml.write_text(
            '<manifest xmlns:android="http://schemas.android.com/apk/res/android" '
            'package="com.wangzexiang.quncang"><uses-sdk android:minSdkVersion="29"/>'
            '<application android:label="Contract"/></manifest>\n'
        )
        apk.unlink(missing_ok=True)
        subprocess.run([
            str(AAPT2), "link", "-o", str(apk), "--manifest", str(manifest_xml),
            "-I", str(SDK / "platforms/android-35/android.jar"), "--min-sdk-version", "29",
            "--target-sdk-version", "35",
        ], check=True, capture_output=True)
        with zipfile.ZipFile(apk, "a", compression=zipfile.ZIP_STORED) as archive:
            for abi in ("arm64-v8a", "x86_64"):
                data = (root / f"tdlib-runtime/generated/jniLibs/{abi}/libtdjni.so").read_bytes()
                if tamper_tdlib and abi == "arm64-v8a":
                    data += b"tamper"
                archive.writestr(f"lib/{abi}/libtdjni.so", data)
                graphics = graphics_library(abi)
                if tamper_graphics and abi == "arm64-v8a":
                    graphics += b"tamper"
                archive.writestr(f"lib/{abi}/libandroidx.graphics.path.so", graphics)
            for name in ("LICENSE-TDLIB.txt", "LICENSE-OPENSSL-3.5.txt", "LICENSE-LLVM-LIBCXX.txt"):
                archive.write(root / f"tdlib-runtime/src/main/resources/META-INF/{name}", f"META-INF/{name}")
        if signed:
            sign_apk()
    write_apk()
    metadata = {"artifact": apk.name, "packageName": "com.wangzexiang.quncang", "versionName": "0.1.0",
        "versionCode": 1, "abis": ["arm64-v8a", "x86_64"], "certificateSha256": certificate_sha256,
        "apkSha256": hashlib.sha256(apk.read_bytes()).hexdigest()}
    metadata_file = root / "release-metadata.json"
    metadata_file.write_text(json.dumps(metadata))
    command = [sys.executable, str(PACKAGED_VERIFIER), "--apk-dir", str(apk_dir),
        "--release-metadata", str(metadata_file), "--sbom", str(out / "application-complete.cdx.json"),
        "--evidence", str(out / "supply-chain-evidence.json"),
        "--verification-metadata", str(root / "gradle/verification-metadata.xml"),
        "--gradle-cache", str(Path.home() / ".gradle/caches/modules-2/files-2.1"),
        "--release-output-dir", str(out),
        "--apksigner", str(APKSIGNER), "--expected-certificate-sha256", certificate_sha256,
        "--java-home", str(bundled.parents[1]),
        "--native-inventory-output", str(out / "packaged-native-libraries.json")]
    positive = subprocess.run(command, text=True, capture_output=True)
    if positive.returncode != 0 or "Cryptographically verified Release APK supply-chain cross-check passed" not in positive.stdout:
        raise RuntimeError(f"consistent packaged verifier fixture failed: {positive.stderr}")
    print("PASS baseline: consistent packaged APK")
    outside_output = root / "must-not-be-overwritten.json"
    outside_output.write_text("sentinel\n")
    bad_output_command = list(command)
    bad_output_command[bad_output_command.index("--native-inventory-output") + 1] = str(outside_output)
    bad_output = subprocess.run(bad_output_command, text=True, capture_output=True)
    if bad_output.returncode == 0 or outside_output.read_text() != "sentinel\n":
        raise RuntimeError("packaged verifier accepted or modified an output outside Release output directory")
    print("PASS negative: arbitrary output path is rejected before unlink")
    write_apk(signed=False)
    metadata["apkSha256"] = hashlib.sha256(apk.read_bytes()).hexdigest()
    metadata_file.write_text(json.dumps(metadata))
    unsigned = subprocess.run(command, text=True, capture_output=True)
    if unsigned.returncode == 0 or "does not trust release metadata alone" not in unsigned.stderr:
        raise RuntimeError(f"unsigned ZIP was incorrectly endorsed as a signed APK: {unsigned.stderr}")
    print("PASS negative: unsigned ZIP cannot be endorsed by metadata")
    # The complete SBOM records every reproducibly built native artifact, while
    # the phone distribution intentionally packages only arm64-v8a.
    apk.unlink(missing_ok=True)
    subprocess.run([
        str(AAPT2), "link", "-o", str(apk), "--manifest", str(root / "AndroidManifest.xml"),
        "-I", str(SDK / "platforms/android-35/android.jar"), "--min-sdk-version", "29",
        "--target-sdk-version", "35",
    ], check=True, capture_output=True)
    with zipfile.ZipFile(apk, "a", compression=zipfile.ZIP_STORED) as archive:
        data = (root / "tdlib-runtime/generated/jniLibs/arm64-v8a/libtdjni.so").read_bytes()
        archive.writestr("lib/arm64-v8a/libtdjni.so", data)
        archive.writestr("lib/arm64-v8a/libandroidx.graphics.path.so", graphics_library("arm64-v8a"))
        for name in ("LICENSE-TDLIB.txt", "LICENSE-OPENSSL-3.5.txt", "LICENSE-LLVM-LIBCXX.txt"):
            archive.write(root / f"tdlib-runtime/src/main/resources/META-INF/{name}", f"META-INF/{name}")
    sign_apk()
    metadata["abis"] = ["arm64-v8a"]
    metadata["apkSha256"] = hashlib.sha256(apk.read_bytes()).hexdigest()
    metadata_file.write_text(json.dumps(metadata))
    arm_positive = subprocess.run(command, text=True, capture_output=True)
    if arm_positive.returncode != 0 or "Cryptographically verified Release APK supply-chain cross-check passed" not in arm_positive.stdout:
        raise RuntimeError(f"arm64 distribution verifier fixture failed: {arm_positive.stderr}")
    print("PASS baseline: arm64 distribution APK")
    write_apk()
    metadata["apkSha256"] = hashlib.sha256(apk.read_bytes()).hexdigest()
    metadata_file.write_text(json.dumps(metadata))
    extra_abi = subprocess.run(command, text=True, capture_output=True)
    expected_extra_reason = "Release metadata ABI inventory does not match the signed APK"
    if extra_abi.returncode == 0 or expected_extra_reason not in extra_abi.stderr:
        raise RuntimeError(f"unreported packaged ABI did not fail as expected: {extra_abi.stderr}")
    print("PASS negative: unreported packaged ABI")
    metadata["abis"] = ["arm64-v8a", "x86_64"]
    write_apk(signed=False)
    with zipfile.ZipFile(apk, "a", compression=zipfile.ZIP_STORED) as archive:
        archive.writestr("lib/arm64-v8a/libunlisted-contract.so", b"not from a pinned Release source")
    sign_apk()
    metadata["apkSha256"] = hashlib.sha256(apk.read_bytes()).hexdigest()
    metadata_file.write_text(json.dumps(metadata))
    extra_so = subprocess.run(command, text=True, capture_output=True)
    expected_extra_so_reason = "Verified Release APK native library has no unique pinned Release source"
    if extra_so.returncode == 0 or expected_extra_so_reason not in extra_so.stderr:
        raise RuntimeError(f"unlisted packaged native library did not fail as expected: {extra_so.stderr}")
    print("PASS negative: unlisted packaged native library")
    write_apk(tamper_graphics=True)
    metadata["apkSha256"] = hashlib.sha256(apk.read_bytes()).hexdigest()
    metadata_file.write_text(json.dumps(metadata))
    tampered_graphics = subprocess.run(command, text=True, capture_output=True)
    if tampered_graphics.returncode == 0 or expected_extra_so_reason not in tampered_graphics.stderr:
        raise RuntimeError(f"tampered Maven native library did not fail as expected: {tampered_graphics.stderr}")
    print("PASS negative: tampered pinned Maven native library")
    metadata["abis"] = ["arm64-v8a", "x86_64"]
    write_apk(tamper_tdlib=True)
    metadata["apkSha256"] = hashlib.sha256(apk.read_bytes()).hexdigest()
    metadata_file.write_text(json.dumps(metadata))
    result = subprocess.run(command, text=True, capture_output=True)
    expected_reason = "Verified Release APK native hash disagrees with SBOM for arm64-v8a"
    if result.returncode == 0 or expected_reason not in result.stderr:
        raise RuntimeError(f"APK mismatch did not fail for the expected reason: {result.stderr}")
    print("PASS negative: APK native mismatch")


def main() -> int:
    with tempfile.TemporaryDirectory(prefix="tla-supply-chain-") as temporary:
        root, sbom = fixture(Path(temporary))
        result = run(root, sbom)
        if result.returncode != 0:
            print(result.stderr, file=sys.stderr)
            raise RuntimeError("untampered supply-chain fixture failed")
        evidence = json.loads((root / "out/supply-chain-evidence.json").read_text())
        verification = evidence["gradle"]["verification"]
        tree = ET.parse(root / "gradle/verification-metadata.xml")
        artifact_count = sum(1 for node in tree.iter() if node.tag.rsplit("}", 1)[-1] == "artifact")
        assert verification["configuredVerifyMetadata"] is True
        assert verification["configuredVerifySignatures"] is False
        assert verification["checksumOnlyMode"] is True
        assert verification["sha256PinnedArtifactCount"] == artifact_count
        assert verification["independentPgpTrustEstablished"] is False
        print("PASS baseline fixture")
    for label, mutation in (("missing lock", remove_lock), ("lock drift", drift_lock),
        ("tampered native", tamper_native), ("tampered license body", tamper_license),
        ("manifest and pin self-report double change", self_report_double_change),
        ("SQLite source pin tamper", tamper_sqlite_pin),
        ("metadata verification disabled", disable_metadata_verification),
        ("artifact checksum absent", remove_artifact_checksum),
        ("artifact checksum malformed", malformed_artifact_checksum),
        ("unspecified application identity", unspecified_application), ("wrong wrapper checksum", wrong_wrapper),
        ("dependency absent from metadata", remove_metadata_dependency), ("SBOM release-scope pollution", pollute_sbom)):
        expect_failure(label, mutation)
    with tempfile.TemporaryDirectory(prefix="tla-supply-chain-") as temporary:
        root, sbom = fixture(Path(temporary))
        result = run(root, sbom)
        if result.returncode != 0:
            raise RuntimeError("unable to generate packaged verifier fixture")
        packaged_native_mismatch(root)
    print("Supply-chain contract: 18/18 passed")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
