#!/usr/bin/env python3
"""Atomically bind every distributable Release evidence artifact by SHA-256."""

from __future__ import annotations

import argparse
import base64
import hashlib
import json
import os
import re
import shutil
import subprocess
import tempfile
import zipfile
from pathlib import Path, PurePosixPath


REQUIRED_ROLES = {
    "apk",
    "release-metadata",
    "complete-sbom",
    "complete-sbom-sha256",
    "supply-chain-evidence",
    "packaged-native-inventory",
    "r8-mapping",
    "r8-configuration",
    "r8-usage",
}
SIGNED_ENTRY = "release-bundle-manifest.json"


def java_tool(name: str) -> str | None:
    candidates = []
    if os.environ.get("JAVA_HOME"):
        candidates.append(Path(os.environ["JAVA_HOME"]) / "bin" / name)
    candidates.append(Path("/Applications/Android Studio.app/Contents/jbr/Contents/Home/bin") / name)
    candidates.extend(Path(value) for value in ([shutil.which(name)] if shutil.which(name) else []))
    return next((str(path) for path in candidates if path.is_file() and os.access(path, os.X_OK)), None)


def fail(message: str) -> None:
    raise RuntimeError(message)


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        before = os.fstat(stream.fileno())
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
        after = os.fstat(stream.fileno())
    if (before.st_dev, before.st_ino, before.st_size, before.st_mtime_ns) != \
            (after.st_dev, after.st_ino, after.st_size, after.st_mtime_ns):
        fail(f"Release bundle artifact changed while it was hashed: {path}")
    return digest.hexdigest()


def inside_root(root: Path, candidate: Path, label: str) -> tuple[Path, str]:
    """Resolve every existing component and reject symlink traversal outside root."""
    try:
        resolved = candidate.resolve(strict=True)
        relative = resolved.relative_to(root).as_posix()
    except (FileNotFoundError, RuntimeError, ValueError) as exc:
        fail(f"{label} must resolve to a regular file inside the project root: {candidate}: {exc}")
    if not resolved.is_file():
        fail(f"{label} is not a regular file: {resolved}")
    return resolved, relative


def release_output_path(root: Path, candidate: Path, label: str) -> Path:
    release_root = (root / "app/build/outputs/release").resolve()
    resolved = candidate.resolve()
    try:
        resolved.relative_to(release_root)
    except ValueError:
        fail(f"{label} must stay inside {release_root}: {resolved}")
    return resolved


def password_file(path: Path, label: str) -> Path:
    resolved = path.resolve(strict=True)
    if not resolved.is_file() or resolved.stat().st_mode & 0o077:
        fail(f"{label} must be a regular 0600 password file")
    return resolved


def parse_artifacts(values: list[str], root: Path) -> list[dict]:
    artifacts = []
    roles = set()
    for value in values:
        try:
            role, raw_path = value.split("=", 1)
        except ValueError:
            fail(f"Artifact must use role=path syntax: {value}")
        if role in roles:
            fail(f"Duplicate Release bundle role: {role}")
        roles.add(role)
        path, relative = inside_root(root, Path(raw_path), "Release evidence")
        if path.stat().st_size <= 0:
            fail(f"Release bundle artifact is missing or empty: {role}: {path}")
        artifacts.append({
            "role": role,
            "path": relative,
            "size": path.stat().st_size,
            "sha256": sha256(path),
        })
    if roles != REQUIRED_ROLES:
        fail(f"Release bundle roles differ; missing={sorted(REQUIRED_ROLES - roles)}, extra={sorted(roles - REQUIRED_ROLES)}")
    return sorted(artifacts, key=lambda item: item["role"])


def write_atomic(path: Path, document: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    descriptor, temporary = tempfile.mkstemp(prefix=f".{path.name}.", dir=path.parent)
    try:
        with os.fdopen(descriptor, "w", encoding="utf-8", newline="\n") as stream:
            json.dump(document, stream, ensure_ascii=False, indent=2, sort_keys=True)
            stream.write("\n")
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temporary, path)
        directory = os.open(path.parent, os.O_RDONLY)
        try:
            os.fsync(directory)
        finally:
            os.close(directory)
    finally:
        try:
            os.unlink(temporary)
        except FileNotFoundError:
            pass


def verify(root: Path, manifest: Path) -> dict:
    try:
        document = json.loads(manifest.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        fail(f"Release bundle manifest cannot be read: {exc}")
    if document.get("schemaVersion") != 1 or document.get("hashAlgorithm") != "SHA-256":
        fail("Release bundle manifest schema is unsupported")
    artifacts = document.get("artifacts")
    if not isinstance(artifacts, list):
        fail("Release bundle manifest artifacts must be an array")
    roles = [item.get("role") for item in artifacts if isinstance(item, dict)]
    if len(roles) != len(artifacts) or set(roles) != REQUIRED_ROLES or len(roles) != len(set(roles)):
        fail("Release bundle manifest does not contain each required role exactly once")
    for item in artifacts:
        relative = PurePosixPath(item.get("path", ""))
        if relative.is_absolute() or ".." in relative.parts or str(relative) in {"", "."}:
            fail(f"Unsafe Release bundle artifact path: {relative}")
        path, resolved_relative = inside_root(
            root, root / Path(*relative.parts), f"Release bundle artifact {item['role']}"
        )
        if resolved_relative != relative.as_posix():
            fail(f"Release bundle artifact path resolves through a symlink: {item['role']}")
        if item.get("size") != path.stat().st_size:
            fail(f"Release bundle artifact size changed: {item['role']}")
        recorded = item.get("sha256", "")
        if not isinstance(recorded, str) or len(recorded) != 64 or sha256(path) != recorded:
            fail(f"Release bundle artifact SHA-256 changed: {item['role']}")
    by_role = {item["role"]: item for item in artifacts}
    sbom_path = root / by_role["complete-sbom"]["path"]
    checksum_path = root / by_role["complete-sbom-sha256"]["path"]
    checksum_text = checksum_path.read_text(encoding="utf-8")
    match = re.fullmatch(r"([0-9a-f]{64})  ([^/\\\r\n]+)\n?", checksum_text)
    if not match:
        fail("complete-sbom-sha256 must contain one canonical '<sha256>  <filename>' line")
    if match.group(1) != sha256(sbom_path) or match.group(2) != sbom_path.name:
        fail("complete-sbom-sha256 does not describe the actual complete SBOM hash and filename")
    return document


def certificate_fingerprint(signed_jar: Path) -> str:
    keytool = java_tool("keytool")
    if not keytool:
        fail("keytool is required to verify the signed manifest anchor")
    result = subprocess.run(
        [keytool, "-J-Duser.language=en", "-J-Duser.country=US", "-printcert", "-jarfile", str(signed_jar)],
        text=True, capture_output=True,
    )
    if result.returncode != 0:
        fail(f"Signed manifest certificate cannot be read: {result.stderr.strip()}")
    matches = re.findall(r"SHA256:\s*([0-9A-F:]{95})", result.stdout)
    if len(matches) != 1:
        fail("Signed manifest must expose exactly one SHA-256 signing certificate")
    return matches[0].replace(":", "").lower()


def verify_signed_jar_layout(signed_jar: Path) -> None:
    """Reject duplicate, unsigned, or unrelated JAR payload entries."""
    try:
        with zipfile.ZipFile(signed_jar) as archive:
            names = archive.namelist()
            if len(names) != len(set(names)):
                fail("Signed manifest anchor contains duplicate ZIP entries")
            if names.count(SIGNED_ENTRY) != 1 or names.count("META-INF/MANIFEST.MF") != 1:
                fail("Signed manifest anchor must contain one manifest payload and one JAR manifest")
            signature_files = [name for name in names if re.fullmatch(r"META-INF/[A-Z0-9_-]{1,8}\.SF", name)]
            signature_blocks = [name for name in names if re.fullmatch(r"META-INF/[A-Z0-9_-]{1,8}\.(?:RSA|DSA|EC)", name)]
            if len(signature_files) != 1 or len(signature_blocks) != 1:
                fail("Signed manifest anchor must contain exactly one signature file and block")
            if signature_files[0].rsplit(".", 1)[0] != signature_blocks[0].rsplit(".", 1)[0]:
                fail("Signed manifest anchor signature metadata aliases disagree")
            allowed = {
                SIGNED_ENTRY, "META-INF/MANIFEST.MF",
                signature_files[0], signature_blocks[0],
            }
            if set(names) != allowed:
                fail("Signed manifest anchor contains an unsigned or unexpected entry")
            jar_manifest = archive.read("META-INF/MANIFEST.MF")
            payload = archive.read(SIGNED_ENTRY)
    except zipfile.BadZipFile as exc:
        fail(f"Signed manifest anchor is not a valid JAR: {exc}")

    # JAR manifest continuation lines begin with one space.  Unfold them before
    # requiring the exact SHA-256 digest of the sole payload entry.
    unfolded = jar_manifest.replace(b"\r\n", b"\n").replace(b"\n ", b"").decode("utf-8", "strict")
    sections = [section for section in unfolded.split("\n\n") if section]
    payload_sections = [section for section in sections if f"Name: {SIGNED_ENTRY}\n" in section + "\n"]
    expected_digest = base64.b64encode(hashlib.sha256(payload).digest()).decode("ascii")
    if len(payload_sections) != 1 or f"SHA-256-Digest: {expected_digest}" not in payload_sections[0].splitlines():
        fail("Signed manifest payload is not uniquely bound by the JAR manifest SHA-256 digest")


def keystore_certificate_fingerprint(keystore: Path, alias: str, store_pass_file: Path) -> str:
    keytool = java_tool("keytool")
    if not keytool:
        fail("keytool is required to derive the permanent keystore anchor")
    result = subprocess.run([
        keytool, "-exportcert", "-keystore", str(keystore), "-alias", alias,
        "-storepass:file", str(store_pass_file),
    ], capture_output=True)
    if result.returncode != 0:
        fail("Permanent Release keystore certificate cannot be exported")
    return hashlib.sha256(result.stdout).hexdigest()


def verify_signature(
        manifest: Path, signed_jar: Path, expected_certificate: str,
        keystore: Path, store_pass_file: Path,
) -> None:
    jarsigner = java_tool("jarsigner")
    if not jarsigner:
        fail("jarsigner is required to verify the signed manifest anchor")
    verify_signed_jar_layout(signed_jar)
    result = subprocess.run(
        [jarsigner, "-J-Duser.language=en", "-J-Duser.country=US", "-verify", "-strict",
         "-keystore", str(keystore), "-storepass:file", str(store_pass_file), str(signed_jar)],
        text=True, capture_output=True,
    )
    if result.returncode != 0:
        fail("Release bundle manifest strict signature verification failed")
    if certificate_fingerprint(signed_jar) != expected_certificate:
        fail("Release bundle manifest signing certificate does not match release-certificate.sha256")
    try:
        with zipfile.ZipFile(signed_jar) as archive:
            embedded = archive.read(SIGNED_ENTRY)
    except (KeyError, zipfile.BadZipFile) as exc:
        fail(f"Signed manifest anchor has no valid embedded manifest: {exc}")
    if embedded != manifest.read_bytes():
        fail("Signed manifest anchor does not bind the external release-bundle-manifest.json")


def sign_manifest(
        manifest: Path, signed_jar: Path, keystore: Path, alias: str,
        store_pass_file: Path, key_pass_file: Path,
) -> None:
    jarsigner = java_tool("jarsigner")
    if not jarsigner:
        fail("jarsigner is required to sign the manifest anchor")
    signed_jar.parent.mkdir(parents=True, exist_ok=True)
    descriptor, temporary_name = tempfile.mkstemp(prefix=f".{signed_jar.name}.", suffix=".jar", dir=signed_jar.parent)
    os.close(descriptor)
    temporary = Path(temporary_name)
    try:
        with zipfile.ZipFile(temporary, "w", compression=zipfile.ZIP_DEFLATED) as archive:
            archive.writestr(SIGNED_ENTRY, manifest.read_bytes())
        result = subprocess.run([
            jarsigner, "-J-Duser.language=en", "-J-Duser.country=US",
            "-keystore", str(keystore), "-storepass:file", str(store_pass_file),
            "-keypass:file", str(key_pass_file), "-digestalg", "SHA-256",
            str(temporary), alias,
        ], text=True, capture_output=True)
        if result.returncode != 0:
            fail(f"Release bundle manifest signing failed: {result.stderr.strip()}")
        os.replace(temporary, signed_jar)
    finally:
        temporary.unlink(missing_ok=True)


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--project-root", type=Path, required=True)
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--artifact", action="append", default=[])
    parser.add_argument("--verify", action="store_true")
    parser.add_argument("--signature", type=Path, required=True)
    parser.add_argument("--certificate-sha256", type=Path, required=True)
    parser.add_argument("--sign", action="store_true")
    parser.add_argument("--keystore", type=Path)
    parser.add_argument("--key-alias")
    parser.add_argument("--store-pass-file", type=Path)
    parser.add_argument("--key-pass-file", type=Path)
    parser.add_argument("--verify-keystore-anchor", action="store_true")
    args = parser.parse_args()
    root = args.project_root.resolve(strict=True)
    manifest = release_output_path(root, args.manifest, "Release bundle manifest")
    signed_jar = release_output_path(root, args.signature, "Signed manifest anchor")
    certificate_file, _ = inside_root(root, args.certificate_sha256, "Release certificate pin")
    expected_certificate = certificate_file.read_text(encoding="utf-8").strip().lower()
    if not re.fullmatch(r"[0-9a-f]{64}", expected_certificate):
        fail("release-certificate.sha256 must contain exactly one SHA-256 fingerprint")
    if args.verify:
        if args.artifact or args.sign or args.key_pass_file:
            fail("generation/signing arguments cannot be combined with --verify")
        if not args.verify_keystore_anchor or args.keystore is None or not args.key_alias or args.store_pass_file is None:
            fail("Formal verification requires the permanent keystore anchor, key alias, and 0600 store password file")
        keystore = args.keystore.resolve(strict=True)
        store_pass = password_file(args.store_pass_file, "Store password")
        if keystore_certificate_fingerprint(keystore, args.key_alias, store_pass) != expected_certificate:
            fail("Permanent Release keystore certificate does not match release-certificate.sha256")
        document = verify(root, manifest)
        verify_signature(manifest, signed_jar, expected_certificate, keystore, store_pass)
        print(f"Release bundle manifest verified: {len(document['artifacts'])}/{len(REQUIRED_ROLES)} artifacts")
        return 0
    artifacts = parse_artifacts(args.artifact, root)
    document = {"schemaVersion": 1, "hashAlgorithm": "SHA-256", "artifacts": artifacts}
    # Detect a source changing while hashes are being collected, before publish.
    for item in artifacts:
        path = root / item["path"]
        if path.stat().st_size != item["size"] or sha256(path) != item["sha256"]:
            fail(f"Release bundle artifact changed during manifest generation: {item['role']}")
    write_atomic(manifest, document)
    if verify(root, manifest) != document:
        fail("Release bundle manifest JSON round-trip failed")
    if (not args.sign or args.keystore is None or not args.key_alias or
            args.store_pass_file is None or args.key_pass_file is None):
        fail("Manifest generation requires signing keystore, alias, and 0600 password files")
    keystore = args.keystore.resolve(strict=True)
    store_pass = password_file(args.store_pass_file, "Store password")
    key_pass = password_file(args.key_pass_file, "Key password")
    if keystore_certificate_fingerprint(keystore, args.key_alias, store_pass) != expected_certificate:
        fail("Permanent Release keystore certificate does not match release-certificate.sha256")
    sign_manifest(manifest, signed_jar, keystore, args.key_alias, store_pass, key_pass)
    verify_signature(manifest, signed_jar, expected_certificate, keystore, store_pass)
    print(
        "Release bundle manifest and signed anchor written: "
        f"{manifest.relative_to(root)}, {signed_jar.relative_to(root)}"
    )
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except (RuntimeError, KeyError, TypeError, ValueError) as exc:
        print(f"release bundle verification failed: {exc}", file=os.sys.stderr)
        raise SystemExit(1)
