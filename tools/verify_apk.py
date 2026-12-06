#!/usr/bin/env python3
"""APK and clean-room artifact validator for SadaTV."""

from __future__ import annotations

import argparse
import os
from pathlib import Path
import re
import shutil
import struct
import subprocess
import sys
import zipfile


ELF_MAGIC = b"\x7fELF"
ELFCLASS64 = 2
ELFDATA2LSB = 1
EM_AARCH64 = 183
PT_LOAD = 1
MIN_PAGE_ALIGN = 16384

RES_XML_TYPE = 0x0003
RES_STRING_POOL_TYPE = 0x0001
RES_XML_RESOURCE_MAP_TYPE = 0x0180
RES_XML_START_ELEMENT_TYPE = 0x0102
UTF8_FLAG = 0x00000100

ATTR_MIN_SDK_RES_ID = 0x0101020C
ATTR_TARGET_SDK_RES_ID = 0x01010270

TYPE_STRING = 0x03
TYPE_INT_DEC = 0x10
TYPE_INT_HEX = 0x11

FORBIDDEN_PREFIXES = (
    "reference/",
    "vendor/",
    ".git/",
)

FORBIDDEN_SUFFIXES = (
    ".xapk",
    ".apk",
    ".apks",
    ".aab",
    ".jks",
    ".keystore",
    ".pass",
    ".p12",
    ".pem",
    ".key",
)

FORBIDDEN_BASENAMES = {
    "keystore.properties",
    "local.properties",
    ".env",
}

REQUIRED_GITIGNORE_ENTRIES = (
    "reference/",
    "*.apk",
    "*.xapk",
    "*.so",
    "Vendor/",
    "*.jks",
    "*.pass",
    "keystore.properties",
)


class ApkValidationError(ValueError):
    """Raised when an APK fails structural, ABI, alignment, SDK, or leak checks."""


def inspect_elf64_aarch64(data: bytes, *, require_16k_align: bool = True) -> dict:
    """Validate an ELF64 little-endian AArch64 shared object and its PT_LOAD alignment."""
    if len(data) < 64:
        raise ApkValidationError("ELF file truncated before ELF64 header")
    if data[:4] != ELF_MAGIC:
        raise ApkValidationError("Invalid ELF magic bytes")
    if data[4] != ELFCLASS64:
        raise ApkValidationError(f"Expected ELF64 (class 2), got class {data[4]}")
    if data[5] != ELFDATA2LSB:
        raise ApkValidationError(f"Expected little-endian ELF (data 1), got {data[5]}")

    (
        _e_type,
        e_machine,
        _e_version,
        _e_entry,
        e_phoff,
        _e_shoff,
        _e_flags,
        _e_ehsize,
        e_phentsize,
        e_phnum,
    ) = struct.unpack_from("<HHIQQQIHHH", data, 16)

    if e_machine != EM_AARCH64:
        raise ApkValidationError(
            f"Expected EM_AARCH64 ({EM_AARCH64}), got e_machine={e_machine}"
        )
    if e_phnum == 0 or e_phoff == 0:
        raise ApkValidationError("ELF has no program headers")
    if e_phentsize < 56:
        raise ApkValidationError(f"Unexpected ELF64 Phdr size: {e_phentsize}")
    if e_phoff + e_phnum * e_phentsize > len(data):
        raise ApkValidationError("ELF program headers extend past end of file")

    pt_load_alignments: list[int] = []
    for idx in range(e_phnum):
        offset = e_phoff + idx * e_phentsize
        p_type, _p_flags, _p_offset, _p_vaddr, _p_paddr, _p_filesz, _p_memsz, p_align = (
            struct.unpack_from("<IIQQQQQQ", data, offset)
        )
        if p_type == PT_LOAD:
            pt_load_alignments.append(p_align)
            if require_16k_align and p_align < MIN_PAGE_ALIGN:
                raise ApkValidationError(
                    f"PT_LOAD segment {idx} has p_align={p_align} (< {MIN_PAGE_ALIGN})"
                )

    if not pt_load_alignments:
        raise ApkValidationError("ELF has no PT_LOAD segments")

    return {
        "machine": e_machine,
        "pt_load_alignments": pt_load_alignments,
    }


def _decode_utf8_len(buf: bytes, offset: int) -> tuple[int, int]:
    first = buf[offset]
    if first & 0x80:
        second = buf[offset + 1]
        return ((first & 0x7F) << 8) | second, offset + 2
    return first, offset + 1


def _decode_utf16_len(buf: bytes, offset: int) -> tuple[int, int]:
    first = struct.unpack_from("<H", buf, offset)[0]
    if first & 0x8000:
        second = struct.unpack_from("<H", buf, offset + 2)[0]
        return ((first & 0x7FFF) << 16) | second, offset + 4
    return first, offset + 2


def _parse_string_pool(chunk: bytes) -> list[str]:
    if len(chunk) < 28:
        raise ApkValidationError("Truncated AXML string pool")
    (
        _chunk_type,
        _header_size,
        _chunk_size,
        string_count,
        _style_count,
        flags,
        strings_start,
        _styles_start,
    ) = struct.unpack_from("<HHIIIIII", chunk, 0)

    is_utf8 = bool(flags & UTF8_FLAG)
    offsets_base = 28
    if offsets_base + string_count * 4 > len(chunk):
        raise ApkValidationError("AXML string offset table out of bounds")

    strings: list[str] = []
    for i in range(string_count):
        str_off = struct.unpack_from("<I", chunk, offsets_base + i * 4)[0]
        pos = strings_start + str_off
        if pos >= len(chunk):
            raise ApkValidationError("AXML string offset past chunk end")
        if is_utf8:
            _char_len, pos = _decode_utf8_len(chunk, pos)
            byte_len, pos = _decode_utf8_len(chunk, pos)
            raw = chunk[pos : pos + byte_len]
            strings.append(raw.decode("utf-8", errors="replace"))
        else:
            char_len, pos = _decode_utf16_len(chunk, pos)
            raw = chunk[pos : pos + char_len * 2]
            strings.append(raw.decode("utf-16-le", errors="replace"))
    return strings


def parse_axml_sdk_versions(axml: bytes) -> tuple[int | None, int | None]:
    """Parse Android binary XML AndroidManifest.xml for (minSdkVersion, targetSdkVersion)."""
    if len(axml) < 8:
        raise ApkValidationError("AndroidManifest.xml is truncated")
    chunk_type, header_size, total_size = struct.unpack_from("<HHI", axml, 0)
    if chunk_type != RES_XML_TYPE:
        raise ApkValidationError(
            f"AndroidManifest.xml is not binary AXML (type=0x{chunk_type:04x})"
        )

    pos = header_size
    limit = min(total_size, len(axml))
    strings: list[str] = []
    res_map: list[int] = []
    min_sdk: int | None = None
    target_sdk: int | None = None

    while pos + 8 <= limit:
        c_type, c_header_size, c_size = struct.unpack_from("<HHI", axml, pos)
        if c_size < 8 or pos + c_size > limit:
            raise ApkValidationError("Malformed AXML chunk size")
        chunk = axml[pos : pos + c_size]

        if c_type == RES_STRING_POOL_TYPE:
            strings = _parse_string_pool(chunk)
        elif c_type == RES_XML_RESOURCE_MAP_TYPE:
            count = (c_size - c_header_size) // 4
            res_map = list(struct.unpack_from(f"<{count}I", chunk, c_header_size))
        elif c_type == RES_XML_START_ELEMENT_TYPE:
            if len(chunk) < 36:
                raise ApkValidationError("Truncated AXML start element")
            _ns, name_idx, attr_start, attr_size, attr_count = struct.unpack_from(
                "<iiHHH", chunk, 16
            )
            elem_name = strings[name_idx] if 0 <= name_idx < len(strings) else ""
            if elem_name == "uses-sdk":
                attr_offset = 16 + attr_start
                for _ in range(attr_count):
                    if attr_offset + 20 > len(chunk):
                        raise ApkValidationError("Truncated AXML attribute")
                    _a_ns, a_name_idx, _a_raw, _t_size, _t_res0, t_type, t_data = (
                        struct.unpack_from("<iiiHBBI", chunk, attr_offset)
                    )
                    attr_name = (
                        strings[a_name_idx] if 0 <= a_name_idx < len(strings) else ""
                    )
                    attr_res_id = (
                        res_map[a_name_idx] if 0 <= a_name_idx < len(res_map) else 0
                    )

                    val: int | None = None
                    if t_type in (TYPE_INT_DEC, TYPE_INT_HEX):
                        val = t_data
                    elif t_type == TYPE_STRING and 0 <= t_data < len(strings):
                        if strings[t_data].isdigit():
                            val = int(strings[t_data])

                    if val is not None:
                        if (
                            attr_res_id == ATTR_MIN_SDK_RES_ID
                            or attr_name == "minSdkVersion"
                        ):
                            min_sdk = val
                        elif (
                            attr_res_id == ATTR_TARGET_SDK_RES_ID
                            or attr_name == "targetSdkVersion"
                        ):
                            target_sdk = val

                    attr_offset += attr_size

        pos += c_size

    return min_sdk, target_sdk


def _find_build_tool(name: str) -> str | None:
    on_path = shutil.which(name)
    if on_path:
        return on_path
    repo_root = Path(__file__).resolve().parent.parent
    candidate = repo_root / "Vendor" / "android-sdk" / "build-tools" / "36.0.0" / name
    if candidate.is_file() and os.access(candidate, os.X_OK):
        return str(candidate)
    return None


def _read_sdk_versions_with_aapt2(apk_path: Path, aapt2_path: str) -> tuple[int | None, int | None]:
    proc = subprocess.run(
        [aapt2_path, "dump", "badging", str(apk_path)],
        capture_output=True,
        text=True,
        check=False,
    )
    if proc.returncode != 0:
        raise ApkValidationError(
            f"aapt2 dump badging failed ({proc.returncode}): {proc.stderr.strip()}"
        )
    min_match = re.search(r"sdkVersion:'(\d+)'", proc.stdout)
    target_match = re.search(r"targetSdkVersion:'(\d+)'", proc.stdout)
    return (
        int(min_match.group(1)) if min_match else None,
        int(target_match.group(1)) if target_match else None,
    )


def _check_leak_path(entry_name: str) -> str | None:
    normalized = entry_name.replace("\\", "/").lstrip("./")
    lower = normalized.lower()

    for prefix in FORBIDDEN_PREFIXES:
        if lower.startswith(prefix) or f"/{prefix}" in lower:
            return f"Forbidden archive path leaked into APK: {entry_name}"

    basename = normalized.rsplit("/", 1)[-1].lower()
    if basename in FORBIDDEN_BASENAMES or basename.startswith(".env."):
        return f"Forbidden secret/config file leaked into APK: {entry_name}"

    for suffix in FORBIDDEN_SUFFIXES:
        if lower.endswith(suffix):
            return f"Forbidden artifact extension ({suffix}) leaked into APK: {entry_name}"

    return None


def verify_apk(
    apk_path: str | Path,
    *,
    expected_min_sdk: int = 31,
    expected_target_sdk: int = 36,
    verify_signature: bool | None = None,
    apksigner_path: str | None = None,
    aapt2_path: str | None = None,
) -> dict:
    """Validate APK ABI, 16KB ELF alignment, clean-room leaks, SDK versions, and signature."""
    apk = Path(apk_path)
    if not apk.is_file():
        raise ApkValidationError(f"APK file not found: {apk}")

    try:
        zf_ctx = zipfile.ZipFile(apk, "r")
    except zipfile.BadZipFile as exc:
        raise ApkValidationError(f"Invalid APK/ZIP archive: {exc}") from exc

    with zf_ctx as zf:
        names = zf.namelist()
        so_files: list[str] = []

        for name in names:
            leak_err = _check_leak_path(name)
            if leak_err:
                raise ApkValidationError(leak_err)

            if name.lower().endswith(".so"):
                if not re.fullmatch(r"lib/arm64-v8a/[^/]+\.so", name):
                    raise ApkValidationError(
                        f"Non-arm64-v8a native library bundled in APK: {name}"
                    )
                so_files.append(name)

        target_so = "lib/arm64-v8a/libtivi_core.so"
        if target_so not in names:
            raise ApkValidationError(f"Missing required Rust core library: {target_so}")

        elf_info: dict[str, dict] = {}
        for so_name in so_files:
            so_bytes = zf.read(so_name)
            elf_info[so_name] = inspect_elf64_aarch64(
                so_bytes, require_16k_align=(so_name == target_so)
            )

        if "AndroidManifest.xml" not in names:
            raise ApkValidationError("Missing AndroidManifest.xml in APK")
        manifest_bytes = zf.read("AndroidManifest.xml")

    resolved_aapt2 = (
        _find_build_tool("aapt2")
        if aapt2_path is None
        else (aapt2_path or None)
    )
    min_sdk, target_sdk = parse_axml_sdk_versions(manifest_bytes)
    if resolved_aapt2 and (min_sdk is None or target_sdk is None or aapt2_path):
        aapt_min, aapt_target = _read_sdk_versions_with_aapt2(apk, resolved_aapt2)
        if min_sdk is None:
            min_sdk = aapt_min
        if target_sdk is None:
            target_sdk = aapt_target

    if min_sdk is None or min_sdk < expected_min_sdk:
        raise ApkValidationError(
            f"Expected minSdk >= {expected_min_sdk}, got {min_sdk}"
        )
    if target_sdk != expected_target_sdk:
        raise ApkValidationError(
            f"Expected targetSdk == {expected_target_sdk}, got {target_sdk}"
        )

    signature_checked = False
    if verify_signature is not False:
        resolved_apksigner = apksigner_path or _find_build_tool("apksigner")
        if resolved_apksigner:
            run_env = os.environ.copy()
            vendor_jdk = Path(__file__).resolve().parent.parent / "Vendor" / "jdk-21"
            if (vendor_jdk / "bin" / "java").is_file():
                run_env.setdefault("JAVA_HOME", str(vendor_jdk))
                run_env["PATH"] = f"{vendor_jdk / 'bin'}:{run_env.get('PATH', '')}"
            proc = subprocess.run(
                [resolved_apksigner, "verify", "--verbose", str(apk)],
                capture_output=True,
                text=True,
                env=run_env,
                check=False,
            )
            if proc.returncode != 0:
                details = proc.stderr.strip() or proc.stdout.strip()
                raise ApkValidationError(
                    f"apksigner verify failed ({proc.returncode}): {details}"
                )
            signature_checked = True
        elif verify_signature is True:
            raise ApkValidationError(
                "apksigner requested for signature verification, but binary was not found"
            )

    return {
        "apk": str(apk),
        "so_files": so_files,
        "tivi_core_elf": elf_info[target_so],
        "min_sdk": min_sdk,
        "target_sdk": target_sdk,
        "signature_verified": signature_checked,
    }


def check_gitignore(gitignore_path: str | Path) -> list[str]:
    """Return missing required ignore patterns from .gitignore."""
    path = Path(gitignore_path)
    if not path.is_file():
        return list(REQUIRED_GITIGNORE_ENTRIES)
    lines = {
        line.strip()
        for line in path.read_text(encoding="utf-8").splitlines()
        if line.strip() and not line.strip().startswith("#")
    }
    return [entry for entry in REQUIRED_GITIGNORE_ENTRIES if entry not in lines]


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Verify SadaTV APK ABI, 16KB ELF alignment, SDK versions, and clean-room hygiene."
    )
    parser.add_argument("apk", help="Path to the APK file to verify")
    sig_group = parser.add_mutually_exclusive_group()
    sig_group.add_argument(
        "--verify-signature",
        action="store_true",
        help="Require apksigner verify to run and succeed",
    )
    sig_group.add_argument(
        "--skip-signature",
        action="store_true",
        help="Skip apksigner signature verification",
    )
    parser.add_argument(
        "--apksigner",
        default=None,
        help="Explicit path to apksigner executable",
    )
    parser.add_argument(
        "--aapt2",
        default=None,
        help="Explicit path to aapt2 executable",
    )
    args = parser.parse_args(argv)

    verify_sig: bool | None
    if args.verify_signature:
        verify_sig = True
    elif args.skip_signature:
        verify_sig = False
    else:
        verify_sig = None

    try:
        result = verify_apk(
            args.apk,
            verify_signature=verify_sig,
            apksigner_path=args.apksigner,
            aapt2_path=args.aapt2,
        )
    except ApkValidationError as exc:
        print(f"APK verification failed: {exc}", file=sys.stderr)
        return 1

    print(
        f"APK verified: {result['apk']} "
        f"(minSdk={result['min_sdk']}, targetSdk={result['target_sdk']}, "
        f"so={result['so_files']}, p_align={result['tivi_core_elf']['pt_load_alignments']}, "
        f"signature_verified={result['signature_verified']})"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
