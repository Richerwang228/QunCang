#!/usr/bin/env python3
"""Fail-closed Android compatibility checks for the final Release APK."""

from __future__ import annotations

import argparse
import collections
import re
import struct
import sys
import zipfile
from pathlib import Path


REQUIRED_PERMISSIONS = {
    "android.permission.FOREGROUND_SERVICE",
    "android.permission.FOREGROUND_SERVICE_DATA_SYNC",
    "android.permission.RUN_USER_INITIATED_JOBS",
    "android.permission.POST_NOTIFICATIONS",
}
UIDT_SERVICE = "com.wangzexiang.quncang.background.ExportUserInitiatedJobService"
FGS_SERVICE = "com.wangzexiang.quncang.background.ExportForegroundService"
MIN_ELF_LOAD_ALIGNMENT = 16 * 1024
ET_DYN = 3
SUPPORTED_ABI_ELF_IDENTITIES = {
    "arm64-v8a": (2, 183),  # ELFCLASS64, EM_AARCH64
}


def fail(message: str) -> "NoReturn":
    raise ValueError(message)


def parse_single_sdk(badging: str, label: str) -> int:
    matches = re.findall(rf"(?m)^{re.escape(label)}:'([0-9]+)'\s*$", badging)
    if len(matches) != 1:
        fail(f"APK {label} 必须恰好声明一次")
    return int(matches[0])


def element_blocks(xmltree: str, element_name: str) -> list[str]:
    lines = xmltree.splitlines()
    blocks: list[str] = []
    for index, line in enumerate(lines):
        match = re.match(r"^(\s*)E:\s+([^\s(]+)", line)
        if not match or match.group(2) != element_name:
            continue
        indent = len(match.group(1))
        end = index + 1
        while end < len(lines):
            next_element = re.match(r"^(\s*)E:\s+", lines[end])
            if next_element and len(next_element.group(1)) <= indent:
                break
            end += 1
        blocks.append("\n".join(lines[index:end]))
    return blocks


def quoted_attribute(block: str, name: str) -> str | None:
    match = re.search(
        rf"(?m)^\s*A:\s+android:{re.escape(name)}[^=]*=\"([^\"]*)\"",
        direct_attributes(block),
    )
    return match.group(1) if match else None


def raw_attribute(block: str, name: str) -> str | None:
    match = re.search(
        rf"(?m)^\s*A:\s+android:{re.escape(name)}[^=]*=(.*)$",
        direct_attributes(block),
    )
    return match.group(1).strip() if match else None


def direct_attributes(block: str) -> str:
    result: list[str] = []
    for line in block.splitlines()[1:]:
        if re.match(r"^\s*E:\s+", line):
            break
        if re.match(r"^\s*A:\s+", line):
            result.append(line)
    return "\n".join(result)


def is_false_attribute(value: str | None) -> bool:
    return value is not None and re.search(r"(?:^|\))0x0(?:\s|$)", value) is not None


def require_effectively_enabled(block: str, label: str) -> None:
    value = raw_attribute(block, "enabled")
    if value is None:
        return  # Android's manifest default is true.
    if re.fullmatch(r"(?:\(type 0x12\))?0x(?:1|ffffffff)", value, re.IGNORECASE) is None:
        fail(f"{label} 的 android:enabled 必须缺省或为明确 literal true")


def validate_manifest(badging: str, xmltree: str, expected_min_sdk: int, expected_target_sdk: int) -> None:
    actual_min_sdk = parse_single_sdk(badging, "sdkVersion")
    actual_target_sdk = parse_single_sdk(badging, "targetSdkVersion")
    if actual_min_sdk != expected_min_sdk:
        fail(f"minSdkVersion 不匹配：预期 {expected_min_sdk}，实际 {actual_min_sdk}")
    if actual_target_sdk != expected_target_sdk:
        fail(f"targetSdkVersion 不匹配：预期 {expected_target_sdk}，实际 {actual_target_sdk}")

    permissions = {
        name
        for block in element_blocks(xmltree, "uses-permission")
        if (name := quoted_attribute(block, "name")) is not None
        and raw_attribute(block, "maxSdkVersion") is None
    }
    missing = sorted(REQUIRED_PERMISSIONS - permissions)
    if missing:
        fail("APK Manifest 缺少无 maxSdkVersion 限制的必要权限：" + ", ".join(missing))

    applications = element_blocks(xmltree, "application")
    if len(applications) != 1:
        fail("APK Manifest 必须恰好声明一个 application")
    require_effectively_enabled(applications[0], "APK application")

    services = element_blocks(xmltree, "service")
    by_name: dict[str, list[str]] = {}
    for block in services:
        name = quoted_attribute(block, "name")
        if name is not None:
            by_name.setdefault(name, []).append(block)

    uidt = by_name.get(UIDT_SERVICE, [])
    if len(uidt) != 1:
        fail("APK Manifest 必须恰好声明一个 UIDT JobService")
    if not is_false_attribute(raw_attribute(uidt[0], "exported")):
        fail("UIDT JobService 必须 android:exported=false")
    require_effectively_enabled(uidt[0], "UIDT JobService")
    if quoted_attribute(uidt[0], "permission") != "android.permission.BIND_JOB_SERVICE":
        fail("UIDT JobService 必须受 android.permission.BIND_JOB_SERVICE 保护")

    foreground = by_name.get(FGS_SERVICE, [])
    if len(foreground) != 1:
        fail("APK Manifest 必须恰好声明一个 dataSync 前台服务")
    if not is_false_attribute(raw_attribute(foreground[0], "exported")):
        fail("dataSync 前台服务必须 android:exported=false")
    require_effectively_enabled(foreground[0], "dataSync 前台服务")
    fgs_type = raw_attribute(foreground[0], "foregroundServiceType")
    if fgs_type is None or re.search(r"(?:^|\))0x1(?:\s|$)", fgs_type) is None:
        fail("前台服务 foregroundServiceType 必须精确为 dataSync")


def elf_identity_and_loads(
    payload: bytes,
    entry_name: str,
) -> tuple[int, int, int, list[tuple[int, int, int]]]:
    if len(payload) < 16 or payload[:4] != b"\x7fELF":
        fail(f"原生库不是有效 ELF：{entry_name}")
    elf_class, data_encoding, ident_version = payload[4], payload[5], payload[6]
    if data_encoding != 1:
        fail(f"Android 原生库 ELF 必须使用小端字节序：{entry_name}")
    if ident_version != 1:
        fail(f"ELF identification version 无效：{entry_name}")
    endian = "<"

    if elf_class == 1:
        header_size, phoff_offset, ehsize_offset, phentsize_offset, phnum_offset = 52, 28, 40, 42, 44
        phoff_format, minimum_phentsize, align_offset, value_format = "I", 32, 28, "I"
        offset_offset, vaddr_offset = 4, 8
        filesz_offset, memsz_offset = 16, 20
    elif elf_class == 2:
        header_size, phoff_offset, ehsize_offset, phentsize_offset, phnum_offset = 64, 32, 52, 54, 56
        phoff_format, minimum_phentsize, align_offset, value_format = "Q", 56, 48, "Q"
        offset_offset, vaddr_offset = 8, 16
        filesz_offset, memsz_offset = 32, 40
    else:
        fail(f"ELF class 无效：{entry_name}")
    if len(payload) < header_size:
        fail(f"ELF header 被截断：{entry_name}")

    elf_type = struct.unpack_from(endian + "H", payload, 16)[0]
    elf_machine = struct.unpack_from(endian + "H", payload, 18)[0]
    elf_version = struct.unpack_from(endian + "I", payload, 20)[0]
    ehsize = struct.unpack_from(endian + "H", payload, ehsize_offset)[0]
    if elf_version != 1 or ehsize != header_size:
        fail(f"ELF header 版本或长度无效：{entry_name}")

    phoff = struct.unpack_from(endian + phoff_format, payload, phoff_offset)[0]
    phentsize = struct.unpack_from(endian + "H", payload, phentsize_offset)[0]
    phnum = struct.unpack_from(endian + "H", payload, phnum_offset)[0]
    if phnum == 0 or phnum == 0xFFFF or phentsize != minimum_phentsize:
        fail(f"ELF program header 表无效：{entry_name}")
    if phoff < header_size or phoff > len(payload) or phnum > (len(payload) - phoff) // phentsize:
        fail(f"ELF program header 表越界：{entry_name}")

    loads: list[tuple[int, int, int]] = []
    for index in range(phnum):
        base = phoff + index * phentsize
        program_type = struct.unpack_from(endian + "I", payload, base)[0]
        if program_type != 1:  # PT_LOAD
            continue
        file_offset = struct.unpack_from(endian + value_format, payload, base + offset_offset)[0]
        virtual_address = struct.unpack_from(endian + value_format, payload, base + vaddr_offset)[0]
        file_size = struct.unpack_from(endian + value_format, payload, base + filesz_offset)[0]
        memory_size = struct.unpack_from(endian + value_format, payload, base + memsz_offset)[0]
        alignment = struct.unpack_from(endian + value_format, payload, base + align_offset)[0]
        if alignment not in (0, 1) and alignment & (alignment - 1):
            fail(f"原生库 PT_LOAD p_align 必须是 2 的幂：{entry_name} p_align={alignment}")
        if file_size > memory_size:
            fail(f"原生库 PT_LOAD p_filesz 不能大于 p_memsz：{entry_name}")
        if file_offset > len(payload) or file_size > len(payload) - file_offset:
            fail(f"原生库 PT_LOAD 文件范围越界：{entry_name}")
        loads.append((alignment, file_offset, virtual_address))
    if not loads:
        fail(f"ELF 不包含 PT_LOAD：{entry_name}")
    return elf_class, elf_type, elf_machine, loads


def validate_native_libraries(apk: Path) -> None:
    try:
        with zipfile.ZipFile(apk) as archive:
            names = [info.filename for info in archive.infolist()]
            duplicates = sorted(name for name, count in collections.Counter(names).items() if count > 1)
            if duplicates:
                fail("APK ZIP 包含重复条目：" + ", ".join(duplicates))
            unsafe = sorted(
                name for name in names
                if name.startswith("/")
                or "\\" in name
                or any(part in ("", ".", "..") for part in name.split("/")[:-1])
            )
            if unsafe:
                fail("APK ZIP 包含非安全路径：" + ", ".join(unsafe))
            entries = sorted(
                (
                    info for info in archive.infolist()
                    if re.fullmatch(r"lib/[^/]+/[^/]+\.so", info.filename)
                ),
                key=lambda info: info.filename,
            )
            if not entries:
                fail("APK 不包含可验证的原生库")
            for info in entries:
                abi = info.filename.split("/", 2)[1]
                expected_identity = SUPPORTED_ABI_ELF_IDENTITIES.get(abi)
                if expected_identity is None:
                    fail(f"APK 包含不受支持的原生 ABI：{abi}")
                elf_class, elf_type, elf_machine, loads = elf_identity_and_loads(
                    archive.read(info), info.filename,
                )
                if elf_type != ET_DYN:
                    fail(f"Android 原生库 ELF e_type 必须是 ET_DYN：{info.filename}")
                if (elf_class, elf_machine) != expected_identity:
                    fail(
                        f"ABI/ELF identity 不匹配：{info.filename} "
                        f"class={elf_class} e_machine={elf_machine}"
                    )
                for alignment, file_offset, virtual_address in loads:
                    if alignment < MIN_ELF_LOAD_ALIGNMENT:
                        fail(
                            f"原生库 PT_LOAD 对齐不足 16 KiB：{info.filename} "
                            f"p_align={alignment}"
                        )
                    if (virtual_address - file_offset) % alignment != 0:
                        fail(f"原生库 PT_LOAD 地址/文件偏移不一致：{info.filename}")
    except zipfile.BadZipFile as error:
        fail(f"APK ZIP 结构无效：{error}")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--badging", type=Path, required=True)
    parser.add_argument("--xmltree", type=Path, required=True)
    parser.add_argument("--apk", type=Path, required=True)
    parser.add_argument("--expected-min-sdk", type=int, required=True)
    parser.add_argument("--expected-target-sdk", type=int, required=True)
    args = parser.parse_args()
    try:
        validate_manifest(
            args.badging.read_text(encoding="utf-8"),
            args.xmltree.read_text(encoding="utf-8"),
            args.expected_min_sdk,
            args.expected_target_sdk,
        )
        validate_native_libraries(args.apk)
    except (OSError, UnicodeError, ValueError) as error:
        print(f"Android 兼容性验证失败：{error}", file=sys.stderr)
        return 1
    print("Android 兼容性验证通过：SDK、UIDT/FGS Manifest 与全部 ELF PT_LOAD 均符合发布策略。")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
