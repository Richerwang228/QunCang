#!/usr/bin/env python3
"""Negative contracts for the final Release evidence bundle."""

from __future__ import annotations

import json
import hashlib
import os
import shutil
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path


SOURCE = Path(__file__).resolve().parents[2]
TOOL = SOURCE / "scripts/release/release-bundle-manifest.py"
ROLES = {
    "apk": "app/build/outputs/apk/release/app-release.apk",
    "release-metadata": "app/build/outputs/release/release-metadata.json",
    "complete-sbom": "app/build/outputs/release/sbom/application-complete.cdx.json",
    "complete-sbom-sha256": "app/build/outputs/release/sbom/application-complete.cdx.json.sha256",
    "supply-chain-evidence": "app/build/outputs/release/sbom/supply-chain-evidence.json",
    "packaged-native-inventory": "app/build/outputs/release/sbom/packaged-native-libraries.json",
    "r8-mapping": "app/build/outputs/mapping/release/mapping.txt",
    "r8-configuration": "app/build/outputs/mapping/release/configuration.txt",
    "r8-usage": "app/build/outputs/mapping/release/usage.txt",
}


def signing_fixture(root: Path, stem: str = "release-test") -> tuple[Path, Path, Path, Path]:
    bundled = Path("/Applications/Android Studio.app/Contents/jbr/Contents/Home/bin/keytool")
    keytool = str(bundled) if bundled.is_file() else shutil.which("keytool")
    if not keytool:
        raise RuntimeError("keytool is required for the manifest signing contract")
    keystore = root / f"{stem}.p12"
    password = "manifest-contract-password"
    subprocess.run([
        keytool, "-genkeypair", "-alias", "release", "-keyalg", "RSA", "-keysize", "2048",
        "-validity", "2", "-dname", "CN=Release Manifest Contract", "-storetype", "PKCS12",
        "-keystore", str(keystore), "-storepass", password, "-keypass", password,
    ], check=True, capture_output=True)
    certificate = subprocess.run([
        keytool, "-exportcert", "-alias", "release", "-keystore", str(keystore),
        "-storepass", password,
    ], check=True, capture_output=True).stdout
    pin = root / f"{stem}-certificate.sha256"
    pin.write_text(hashlib.sha256(certificate).hexdigest() + "\n")
    store_pass = root / f".{stem}-store-pass"
    key_pass = root / f".{stem}-key-pass"
    for target in (store_pass, key_pass):
        target.write_text(password)
        target.chmod(0o600)
    return keystore, pin, store_pass, key_pass


def prepare(root: Path) -> tuple[Path, Path, Path, list[str], dict[str, str]]:
    arguments = []
    for index, (role, relative) in enumerate(ROLES.items()):
        artifact = root / relative
        artifact.parent.mkdir(parents=True, exist_ok=True)
        artifact.write_bytes(f"contract artifact {index}: {role}\n".encode())
        arguments += ["--artifact", f"{role}={artifact}"]
    sbom = root / ROLES["complete-sbom"]
    sbom.write_text('{"bomFormat":"CycloneDX","specVersion":"1.6"}\n')
    (root / ROLES["complete-sbom-sha256"]).write_text(
        f"{hashlib.sha256(sbom.read_bytes()).hexdigest()}  {sbom.name}\n"
    )
    manifest = root / "app/build/outputs/release/release-bundle-manifest.json"
    signature = root / "app/build/outputs/release/release-bundle-manifest.signed.jar"
    keystore, pin, store_pass, key_pass = signing_fixture(root)
    write = subprocess.run(
        [sys.executable, str(TOOL), "--project-root", str(root), "--manifest", str(manifest),
         "--signature", str(signature), "--certificate-sha256", str(pin), "--sign",
         "--keystore", str(keystore), "--key-alias", "release",
         "--store-pass-file", str(store_pass), "--key-pass-file", str(key_pass), *arguments],
        text=True, capture_output=True,
    )
    if write.returncode != 0:
        raise RuntimeError(f"unable to create baseline Release bundle manifest: {write.stderr}")
    return manifest, signature, pin, arguments, (keystore, store_pass, key_pass)


def verify(
        root: Path, manifest: Path, signature: Path, pin: Path,
        anchor: tuple[Path, Path, Path],
) -> subprocess.CompletedProcess[str]:
    keystore, store_pass, _ = anchor
    return subprocess.run(
        [sys.executable, str(TOOL), "--project-root", str(root), "--manifest", str(manifest),
         "--signature", str(signature), "--certificate-sha256", str(pin), "--verify",
         "--verify-keystore-anchor", "--keystore", str(keystore), "--key-alias", "release",
         "--store-pass-file", str(store_pass)],
        text=True, capture_output=True,
    )


def main() -> int:
    with tempfile.TemporaryDirectory(prefix="quncang-release-bundle-") as temporary:
        root = Path(temporary)
        manifest, signature, pin, _, anchor = prepare(root)
        baseline = verify(root, manifest, signature, pin, anchor)
        if baseline.returncode != 0:
            raise RuntimeError(f"baseline Release bundle did not verify: {baseline.stderr}")
        document = json.loads(manifest.read_text())
        if set(item["role"] for item in document["artifacts"]) != set(ROLES):
            raise RuntimeError("baseline Release bundle omitted a required role")
        print("PASS baseline: complete Release bundle")

        mapping = root / ROLES["r8-mapping"]
        mapping.write_text("replacement mapping\n")
        replaced = verify(root, manifest, signature, pin, anchor)
        if replaced.returncode == 0 or "r8-mapping" not in replaced.stderr:
            raise RuntimeError(f"replaced R8 mapping did not fail precisely: {replaced.stderr}")
        print("PASS negative: replaced R8 mapping")

    with tempfile.TemporaryDirectory(prefix="quncang-release-bundle-") as temporary:
        root = Path(temporary)
        manifest, signature, pin, _, anchor = prepare(root)
        (root / ROLES["supply-chain-evidence"]).unlink()
        missing = verify(root, manifest, signature, pin, anchor)
        if missing.returncode == 0 or "supply-chain-evidence" not in missing.stderr:
            raise RuntimeError(f"missing Release evidence did not fail precisely: {missing.stderr}")
        print("PASS negative: missing Release evidence")

    with tempfile.TemporaryDirectory(prefix="quncang-release-bundle-") as temporary, \
            tempfile.TemporaryDirectory(prefix="quncang-release-outside-") as outside:
        root = Path(temporary)
        manifest, signature, pin, _, anchor = prepare(root)
        victim = next(item for item in json.loads(manifest.read_text())["artifacts"] if item["role"] == "r8-usage")
        target = root / victim["path"]
        outside_file = Path(outside) / "usage.txt"
        outside_file.write_bytes(target.read_bytes())
        target.unlink()
        target.symlink_to(outside_file)
        escaped = verify(root, manifest, signature, pin, anchor)
        if escaped.returncode == 0 or "inside the project root" not in escaped.stderr:
            raise RuntimeError(f"symlink escape did not fail closed: {escaped.stderr}")
        print("PASS negative: artifact symlink escape")

    with tempfile.TemporaryDirectory(prefix="quncang-release-bundle-") as temporary:
        root = Path(temporary)
        manifest, signature, pin, _, anchor = prepare(root)
        checksum = root / ROLES["complete-sbom-sha256"]
        checksum.write_text("0" * 64 + "  wrong-name.json\n")
        document = json.loads(manifest.read_text())
        item = next(item for item in document["artifacts"] if item["role"] == "complete-sbom-sha256")
        item["size"] = checksum.stat().st_size
        item["sha256"] = hashlib.sha256(checksum.read_bytes()).hexdigest()
        manifest.write_text(json.dumps(document, indent=2, sort_keys=True) + "\n")
        semantic = verify(root, manifest, signature, pin, anchor)
        if semantic.returncode == 0 or "actual complete SBOM" not in semantic.stderr:
            raise RuntimeError(f"self-consistent but false SBOM checksum did not fail: {semantic.stderr}")
        print("PASS negative: false complete SBOM checksum semantics")

    with tempfile.TemporaryDirectory(prefix="quncang-release-bundle-") as temporary:
        root = Path(temporary)
        manifest, signature, pin, _, anchor = prepare(root)
        pin.write_text("0" * 64 + "\n")
        wrong_anchor = verify(root, manifest, signature, pin, anchor)
        if wrong_anchor.returncode == 0 or "Permanent Release keystore certificate" not in wrong_anchor.stderr:
            raise RuntimeError(f"wrong manifest signing anchor did not fail: {wrong_anchor.stderr}")
        print("PASS negative: wrong manifest signing certificate anchor")

    with tempfile.TemporaryDirectory(prefix="quncang-release-bundle-") as temporary:
        root = Path(temporary)
        manifest, signature, pin, _, anchor = prepare(root)
        with zipfile.ZipFile(signature, "a") as archive:
            archive.writestr("UNSIGNED-EXTRA.txt", b"untrusted extra content")
        unsigned_extra = verify(root, manifest, signature, pin, anchor)
        if unsigned_extra.returncode == 0 or "unsigned or unexpected entry" not in unsigned_extra.stderr:
            raise RuntimeError(f"unsigned extra JAR entry was accepted: {unsigned_extra.stderr}")
        print("PASS negative: unsigned extra signed-JAR entry")

    with tempfile.TemporaryDirectory(prefix="quncang-release-bundle-") as temporary:
        root = Path(temporary)
        manifest, signature, pin, arguments, original_anchor = prepare(root)
        original_keystore, original_store_pass, _ = original_anchor
        attacker_keystore, attacker_pin, attacker_store_pass, attacker_key_pass = signing_fixture(root, "attacker")
        pin.write_bytes(attacker_pin.read_bytes())
        attacker_write = subprocess.run([
            sys.executable, str(TOOL), "--project-root", str(root), "--manifest", str(manifest),
            "--signature", str(signature), "--certificate-sha256", str(pin), "--sign",
            "--keystore", str(attacker_keystore), "--key-alias", "release",
            "--store-pass-file", str(attacker_store_pass), "--key-pass-file", str(attacker_key_pass),
            *arguments,
        ], text=True, capture_output=True)
        if attacker_write.returncode != 0:
            raise RuntimeError(f"unable to create attacker self-consistent bundle: {attacker_write.stderr}")
        anchored = subprocess.run([
            sys.executable, str(TOOL), "--project-root", str(root), "--manifest", str(manifest),
            "--signature", str(signature), "--certificate-sha256", str(pin), "--verify",
            "--verify-keystore-anchor", "--keystore", str(original_keystore), "--key-alias", "release",
            "--store-pass-file", str(original_store_pass),
        ], text=True, capture_output=True)
        if anchored.returncode == 0 or "Permanent Release keystore certificate" not in anchored.stderr:
            raise RuntimeError(f"replaced signature and repository pin bypassed permanent keystore: {anchored.stderr}")
        print("PASS negative: replaced signature and repository pin cannot replace permanent keystore anchor")

    print("Release bundle manifest contract: 8/8 passed")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
