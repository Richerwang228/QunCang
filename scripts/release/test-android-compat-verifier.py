#!/usr/bin/env python3
"""Negative contracts for the final APK Android compatibility verifier."""

from __future__ import annotations

import struct
import subprocess
import sys
import tempfile
import warnings
import zipfile
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
VERIFIER = ROOT / "scripts/release/verify-android-compat.py"
BADGING = """package: name='com.wangzexiang.quncang' versionCode='1' versionName='0.1.0'
sdkVersion:'29'
targetSdkVersion:'35'
"""
XMLTREE = """N: android=http://schemas.android.com/apk/res/android
  E: manifest (line=2)
    E: uses-permission (line=3)
      A: android:name(0x01010003)=\"android.permission.FOREGROUND_SERVICE\" (Raw: \"android.permission.FOREGROUND_SERVICE\")
    E: uses-permission (line=4)
      A: android:name(0x01010003)=\"android.permission.FOREGROUND_SERVICE_DATA_SYNC\" (Raw: \"android.permission.FOREGROUND_SERVICE_DATA_SYNC\")
    E: uses-permission (line=5)
      A: android:name(0x01010003)=\"android.permission.RUN_USER_INITIATED_JOBS\" (Raw: \"android.permission.RUN_USER_INITIATED_JOBS\")
    E: uses-permission (line=6)
      A: android:name(0x01010003)=\"android.permission.POST_NOTIFICATIONS\" (Raw: \"android.permission.POST_NOTIFICATIONS\")
    E: application (line=7)
      E: service (line=8)
        A: android:name(0x01010003)=\"com.wangzexiang.quncang.background.ExportUserInitiatedJobService\" (Raw: \"com.wangzexiang.quncang.background.ExportUserInitiatedJobService\")
        A: android:permission(0x01010006)=\"android.permission.BIND_JOB_SERVICE\" (Raw: \"android.permission.BIND_JOB_SERVICE\")
        A: android:exported(0x01010010)=(type 0x12)0x0
      E: service (line=12)
        A: android:name(0x01010003)=\"com.wangzexiang.quncang.background.ExportForegroundService\" (Raw: \"com.wangzexiang.quncang.background.ExportForegroundService\")
        A: android:exported(0x01010010)=(type 0x12)0x0
        A: android:foregroundServiceType(0x01010599)=(type 0x11)0x1
"""


def elf64(
    alignment: int,
    *,
    elf_type: int = 3,
    machine: int = 183,
    file_offset: int = 0,
    virtual_address: int = 0,
    file_size: int | None = None,
    memory_size: int | None = None,
    phoff: int = 64,
    phentsize: int = 56,
    phnum: int = 1,
    data_encoding: int = 1,
) -> bytes:
    payload_size = 64 + 56
    actual_file_size = payload_size if file_size is None else file_size
    actual_memory_size = actual_file_size if memory_size is None else memory_size
    ident = b"\x7fELF" + bytes((2, data_encoding, 1, 0)) + bytes(8)
    header = ident + struct.pack(
        "<HHIQQQIHHHHHH",
        elf_type, machine, 1, 0, phoff, 0, 0, 64, phentsize, phnum, 0, 0, 0,
    )
    program = struct.pack(
        "<IIQQQQQQ", 1, 5, file_offset, virtual_address, 0,
        actual_file_size, actual_memory_size, alignment,
    )
    return header + program


def elf64_multiple(alignments: tuple[int, ...]) -> bytes:
    total_size = 64 + 56 * len(alignments)
    ident = b"\x7fELF" + bytes((2, 1, 1, 0)) + bytes(8)
    header = ident + struct.pack(
        "<HHIQQQIHHHHHH",
        3, 183, 1, 0, 64, 0, 0, 64, 56, len(alignments), 0, 0, 0,
    )
    programs = b"".join(
        struct.pack("<IIQQQQQQ", 1, 5, 0, 0, 0, total_size, total_size, alignment)
        for alignment in alignments
    )
    return header + programs


def elf32(alignment: int) -> bytes:
    payload_size = 52 + 32
    ident = b"\x7fELF" + bytes((1, 1, 1, 0)) + bytes(8)
    header = ident + struct.pack(
        "<HHIIIIIHHHHHH",
        3, 40, 1, 0, 52, 0, 0, 52, 32, 1, 0, 0, 0,
    )
    program = struct.pack(
        "<IIIIIIII", 1, 0, 0, 0, payload_size, payload_size, 5, alignment,
    )
    return header + program


def invoke(
    directory: Path,
    name: str,
    badging: str = BADGING,
    xmltree: str = XMLTREE,
    elf: bytes | None = None,
    second_elf: bytes | None = None,
    extra_entries: tuple[tuple[str, bytes], ...] = (),
) -> subprocess.CompletedProcess[str]:
    case = directory / name
    case.mkdir()
    badging_file = case / "badging.txt"
    xmltree_file = case / "xmltree.txt"
    apk = case / "fixture.apk"
    badging_file.write_text(badging, encoding="utf-8")
    xmltree_file.write_text(xmltree, encoding="utf-8")
    with zipfile.ZipFile(apk, "w", compression=zipfile.ZIP_STORED) as archive:
        archive.writestr("lib/arm64-v8a/libfixture.so", elf if elf is not None else elf64(16 * 1024))
        archive.writestr(
            "lib/arm64-v8a/libsecond.so",
            second_elf if second_elf is not None else elf64(64 * 1024),
        )
        for entry_name, entry_payload in extra_entries:
            with warnings.catch_warnings():
                warnings.filterwarnings("ignore", message="Duplicate name:")
                archive.writestr(entry_name, entry_payload)
    return subprocess.run(
        [
            sys.executable, str(VERIFIER), "--badging", str(badging_file),
            "--xmltree", str(xmltree_file), "--apk", str(apk),
            "--expected-min-sdk", "29", "--expected-target-sdk", "35",
        ],
        text=True,
        capture_output=True,
        check=False,
    )


def expect_failure(result: subprocess.CompletedProcess[str], message: str, case: str) -> None:
    if result.returncode == 0 or message not in result.stderr:
        raise RuntimeError(
            f"negative contract failed: {case}\nstdout={result.stdout}\nstderr={result.stderr}"
        )
    print(f"PASS negative: {case}")


def main() -> int:
    with tempfile.TemporaryDirectory(prefix="android-compat-contract-") as temporary:
        directory = Path(temporary)
        baseline = invoke(directory, "baseline")
        if baseline.returncode != 0:
            raise RuntimeError(f"baseline failed:\n{baseline.stdout}\n{baseline.stderr}")
        print("PASS baseline: SDK, Manifest and 16 KiB ELF")

        explicit_true = XMLTREE.replace(
            "    E: application (line=7)",
            "    E: application (line=7)\n      A: android:enabled(0x0101000e)=(type 0x12)0xffffffff",
        ).replace(
            "A: android:exported(0x01010010)=(type 0x12)0x0",
            "A: android:exported(0x01010010)=(type 0x12)0x0\n"
            "        A: android:enabled(0x0101000e)=(type 0x12)0x1",
            1,
        ).replace(
            "A: android:exported(0x01010010)=(type 0x12)0x0\n        A: android:foregroundServiceType",
            "A: android:exported(0x01010010)=(type 0x12)0x0\n"
            "        A: android:enabled(0x0101000e)=(type 0x12)0xffffffff\n"
            "        A: android:foregroundServiceType",
        )
        explicit_true_baseline = invoke(directory, "enabled-true-baseline", xmltree=explicit_true)
        if explicit_true_baseline.returncode != 0:
            raise RuntimeError(
                f"literal true enabled baseline failed:\n"
                f"{explicit_true_baseline.stdout}\n{explicit_true_baseline.stderr}"
            )
        print("PASS baseline: explicit literal true enabled attributes")

        expect_failure(
            invoke(directory, "min-sdk", badging=BADGING.replace("sdkVersion:'29'", "sdkVersion:'28'")),
            "minSdkVersion 不匹配", "minSdk drift",
        )
        expect_failure(
            invoke(directory, "target-sdk", badging=BADGING.replace("targetSdkVersion:'35'", "targetSdkVersion:'34'")),
            "targetSdkVersion 不匹配", "targetSdk drift",
        )
        for permission in (
            "android.permission.FOREGROUND_SERVICE",
            "android.permission.FOREGROUND_SERVICE_DATA_SYNC",
            "android.permission.RUN_USER_INITIATED_JOBS",
            "android.permission.POST_NOTIFICATIONS",
        ):
            lines = [line for line in XMLTREE.splitlines() if permission not in line]
            expect_failure(
                invoke(directory, "permission-" + permission.rsplit(".", 1)[-1], xmltree="\n".join(lines)),
                "缺少无 maxSdkVersion 限制的必要权限", f"missing {permission}",
            )
        expect_failure(
            invoke(directory, "permission-max-sdk", xmltree=XMLTREE.replace(
                '      A: android:name(0x01010003)="android.permission.POST_NOTIFICATIONS" '
                '(Raw: "android.permission.POST_NOTIFICATIONS")',
                '      A: android:name(0x01010003)="android.permission.POST_NOTIFICATIONS" '
                '(Raw: "android.permission.POST_NOTIFICATIONS")\n'
                '      A: android:maxSdkVersion(0x01010271)=(type 0x10)0x1c',
            )),
            "缺少无 maxSdkVersion 限制的必要权限", "maxSdkVersion-limited permission",
        )
        expect_failure(
            invoke(directory, "application-disabled", xmltree=XMLTREE.replace(
                "    E: application (line=7)",
                "    E: application (line=7)\n      A: android:enabled(0x0101000e)=(type 0x12)0x0",
            )),
            "android:enabled 必须缺省或为明确 literal true", "disabled application",
        )
        expect_failure(
            invoke(directory, "application-enabled-resource", xmltree=XMLTREE.replace(
                "    E: application (line=7)",
                "    E: application (line=7)\n"
                "      A: android:enabled(0x0101000e)=@0x7f020000",
            )),
            "android:enabled 必须缺省或为明确 literal true", "resource-valued application enabled",
        )

        expect_failure(
            invoke(directory, "uidt-missing", xmltree=XMLTREE.replace(
                "      E: service (line=8)\n"
                "        A: android:name(0x01010003)=\"com.wangzexiang.quncang.background.ExportUserInitiatedJobService\" (Raw: \"com.wangzexiang.quncang.background.ExportUserInitiatedJobService\")\n"
                "        A: android:permission(0x01010006)=\"android.permission.BIND_JOB_SERVICE\" (Raw: \"android.permission.BIND_JOB_SERVICE\")\n"
                "        A: android:exported(0x01010010)=(type 0x12)0x0\n",
                "",
            )),
            "必须恰好声明一个 UIDT JobService", "missing UIDT service",
        )
        expect_failure(
            invoke(directory, "uidt-exported", xmltree=XMLTREE.replace(
                "A: android:exported(0x01010010)=(type 0x12)0x0",
                "A: android:exported(0x01010010)=(type 0x12)0xffffffff", 1,
            )),
            "UIDT JobService 必须 android:exported=false", "exported UIDT service",
        )
        expect_failure(
            invoke(directory, "uidt-permission", xmltree=XMLTREE.replace(
                "android.permission.BIND_JOB_SERVICE", "android.permission.INTERNET",
            )),
            "UIDT JobService 必须受 android.permission.BIND_JOB_SERVICE 保护", "unprotected UIDT service",
        )
        expect_failure(
            invoke(directory, "uidt-disabled", xmltree=XMLTREE.replace(
                "A: android:exported(0x01010010)=(type 0x12)0x0",
                "A: android:exported(0x01010010)=(type 0x12)0x0\n"
                "        A: android:enabled(0x0101000e)=(type 0x12)0x0",
                1,
            )),
            "android:enabled 必须缺省或为明确 literal true", "disabled UIDT service",
        )
        expect_failure(
            invoke(directory, "uidt-enabled-resource", xmltree=XMLTREE.replace(
                "A: android:exported(0x01010010)=(type 0x12)0x0",
                "A: android:exported(0x01010010)=(type 0x12)0x0\n"
                "        A: android:enabled(0x0101000e)=@0x7f020000",
                1,
            )),
            "android:enabled 必须缺省或为明确 literal true", "resource-valued UIDT enabled",
        )
        expect_failure(
            invoke(directory, "fgs-missing", xmltree=XMLTREE.replace(
                "      E: service (line=12)\n"
                "        A: android:name(0x01010003)=\"com.wangzexiang.quncang.background.ExportForegroundService\" (Raw: \"com.wangzexiang.quncang.background.ExportForegroundService\")\n"
                "        A: android:exported(0x01010010)=(type 0x12)0x0\n"
                "        A: android:foregroundServiceType(0x01010599)=(type 0x11)0x1\n",
                "",
            )),
            "必须恰好声明一个 dataSync 前台服务", "missing dataSync service",
        )
        expect_failure(
            invoke(directory, "fgs-exported", xmltree=XMLTREE.replace(
                "A: android:exported(0x01010010)=(type 0x12)0x0\n        A: android:foregroundServiceType",
                "A: android:exported(0x01010010)=(type 0x12)0xffffffff\n        A: android:foregroundServiceType",
            )),
            "dataSync 前台服务必须 android:exported=false", "exported dataSync service",
        )
        expect_failure(
            invoke(directory, "fgs-type", xmltree=XMLTREE.replace(
                "android:foregroundServiceType(0x01010599)=(type 0x11)0x1",
                "android:foregroundServiceType(0x01010599)=(type 0x11)0x2",
            )),
            "foregroundServiceType 必须精确为 dataSync", "wrong FGS type",
        )
        expect_failure(
            invoke(directory, "fgs-disabled", xmltree=XMLTREE.replace(
                "A: android:exported(0x01010010)=(type 0x12)0x0\n        A: android:foregroundServiceType",
                "A: android:exported(0x01010010)=(type 0x12)0x0\n"
                "        A: android:enabled(0x0101000e)=(type 0x12)0x0\n"
                "        A: android:foregroundServiceType",
            )),
            "android:enabled 必须缺省或为明确 literal true", "disabled dataSync service",
        )
        expect_failure(
            invoke(directory, "fgs-enabled-resource", xmltree=XMLTREE.replace(
                "A: android:exported(0x01010010)=(type 0x12)0x0\n        A: android:foregroundServiceType",
                "A: android:exported(0x01010010)=(type 0x12)0x0\n"
                "        A: android:enabled(0x0101000e)=@0x7f020000\n"
                "        A: android:foregroundServiceType",
            )),
            "android:enabled 必须缺省或为明确 literal true", "resource-valued dataSync enabled",
        )
        expect_failure(
            invoke(directory, "elf-4k", elf=elf64(4 * 1024)),
            "PT_LOAD 对齐不足 16 KiB", "4 KiB ELF",
        )
        expect_failure(
            invoke(directory, "elf-malformed", elf=b"not-an-elf"),
            "原生库不是有效 ELF", "malformed ELF",
        )
        expect_failure(
            invoke(directory, "elf-class32", elf=elf32(16 * 1024)),
            "ABI/ELF identity 不匹配", "ELFCLASS32 under arm64-v8a",
        )
        expect_failure(
            invoke(directory, "elf-em-arm", elf=elf64(16 * 1024, machine=40)),
            "e_machine=40", "EM_ARM under arm64-v8a",
        )
        expect_failure(
            invoke(directory, "elf-em-x86-64", elf=elf64(16 * 1024, machine=62)),
            "e_machine=62", "EM_X86_64 under arm64-v8a",
        )
        expect_failure(
            invoke(directory, "elf-et-exec", elf=elf64(16 * 1024, elf_type=2)),
            "e_type 必须是 ET_DYN", "ET_EXEC native library",
        )
        expect_failure(
            invoke(directory, "elf-big-endian", elf=elf64(16 * 1024, data_encoding=2)),
            "必须使用小端字节序", "big-endian ELF",
        )
        expect_failure(
            invoke(directory, "elf-phdr-size", elf=elf64(16 * 1024, phentsize=48)),
            "program header 表无效", "wrong program-header size",
        )
        expect_failure(
            invoke(directory, "elf-phdr-range", elf=elf64(16 * 1024, phnum=2)),
            "program header 表越界", "truncated program-header table",
        )
        expect_failure(
            invoke(directory, "elf-non-power", elf=elf64(24 * 1024)),
            "p_align 必须是 2 的幂", "non-power-of-two alignment",
        )
        expect_failure(
            invoke(directory, "elf-filesz-memsz", elf=elf64(
                16 * 1024, file_size=120, memory_size=119,
            )),
            "p_filesz 不能大于 p_memsz", "p_filesz exceeds p_memsz",
        )
        expect_failure(
            invoke(directory, "elf-segment-range", elf=elf64(
                16 * 1024, file_offset=120, virtual_address=120, file_size=1, memory_size=1,
            )),
            "PT_LOAD 文件范围越界", "PT_LOAD range exceeds ELF",
        )
        expect_failure(
            invoke(directory, "elf-incongruent", elf=elf64(
                16 * 1024, file_offset=0, virtual_address=1, file_size=0, memory_size=0,
            )),
            "PT_LOAD 地址/文件偏移不一致", "incongruent PT_LOAD",
        )
        expect_failure(
            invoke(directory, "elf-multiple", elf=elf64_multiple((64 * 1024, 4 * 1024))),
            "PT_LOAD 对齐不足 16 KiB", "bad second PT_LOAD",
        )
        expect_failure(
            invoke(directory, "elf-second-library", second_elf=elf64(4 * 1024)),
            "libsecond.so", "bad second native library",
        )
        expect_failure(
            invoke(directory, "elf-second-library-machine", second_elf=elf64(
                16 * 1024, machine=62,
            )),
            "libsecond.so", "wrong-machine second native library",
        )
        expect_failure(
            invoke(directory, "elf-unknown-abi", extra_entries=((
                "lib/x86_64/libunknown.so", elf64(16 * 1024, machine=62),
            ),)),
            "不受支持的原生 ABI：x86_64", "unknown Release ABI",
        )
        expect_failure(
            invoke(directory, "zip-duplicate", extra_entries=((
                "lib/arm64-v8a/libfixture.so", elf64(16 * 1024),
            ),)),
            "APK ZIP 包含重复条目", "duplicate ZIP entry",
        )
        expect_failure(
            invoke(directory, "zip-unsafe-path", extra_entries=((
                "lib/arm64-v8a/../libescape.so", elf64(16 * 1024),
            ),)),
            "APK ZIP 包含非安全路径", "unsafe ZIP path",
        )
    print("Android 兼容性验证器合同全部通过。")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
