import os
from pathlib import Path
import struct
import tempfile
import unittest
from unittest import mock
import zipfile

from verify_apk import (
    ATTR_MIN_SDK_RES_ID,
    ATTR_TARGET_SDK_RES_ID,
    ApkValidationError,
    EM_AARCH64,
    PT_LOAD,
    RES_STRING_POOL_TYPE,
    RES_XML_RESOURCE_MAP_TYPE,
    RES_XML_START_ELEMENT_TYPE,
    RES_XML_TYPE,
    TYPE_INT_DEC,
    TYPE_STRING,
    UTF8_FLAG,
    check_gitignore,
    main,
    verify_apk,
)


def make_elf64_so(
    *,
    machine: int = EM_AARCH64,
    elf_class: int = 2,
    p_align: int = 16384,
    p_type: int = PT_LOAD,
) -> bytes:
    e_ident = bytearray(16)
    e_ident[0:4] = b"\x7fELF"
    e_ident[4] = elf_class
    e_ident[5] = 1  # little-endian
    e_ident[6] = 1  # EV_CURRENT

    ehdr_rest = struct.pack(
        "<HHIQQQIHHHHHH",
        3,       # e_type = ET_DYN
        machine,
        1,       # e_version
        0,       # e_entry
        64,      # e_phoff
        0,       # e_shoff
        0,       # e_flags
        64,      # e_ehsize
        56,      # e_phentsize
        1,       # e_phnum
        64,      # e_shentsize
        0,       # e_shnum
        0,       # e_shstrndx
    )
    phdr = struct.pack(
        "<IIQQQQQQ",
        p_type,
        5,       # PF_R | PF_X
        0,       # p_offset
        0,       # p_vaddr
        0,       # p_paddr
        4096,    # p_filesz
        4096,    # p_memsz
        p_align,
    )
    return bytes(e_ident) + ehdr_rest + phdr


def make_axml_manifest(
    *,
    min_sdk: int | str | None = 31,
    target_sdk: int | str | None = 36,
    utf8: bool = False,
) -> bytes:
    strings = ["uses-sdk", "minSdkVersion", "targetSdkVersion"]
    res_ids = [0, ATTR_MIN_SDK_RES_ID, ATTR_TARGET_SDK_RES_ID]

    attrs: list[tuple[int, int, int]] = []
    if min_sdk is not None:
        if isinstance(min_sdk, int):
            attrs.append((1, TYPE_INT_DEC, min_sdk))
        else:
            idx = len(strings)
            strings.append(min_sdk)
            res_ids.append(0)
            attrs.append((1, TYPE_STRING, idx))

    if target_sdk is not None:
        if isinstance(target_sdk, int):
            attrs.append((2, TYPE_INT_DEC, target_sdk))
        else:
            idx = len(strings)
            strings.append(target_sdk)
            res_ids.append(0)
            attrs.append((2, TYPE_STRING, idx))

    encoded_strings = bytearray()
    offsets: list[int] = []
    for s in strings:
        offsets.append(len(encoded_strings))
        if utf8:
            raw = s.encode("utf-8")
            encoded_strings.append(len(s))
            encoded_strings.append(len(raw))
            encoded_strings.extend(raw)
            encoded_strings.append(0)
        else:
            raw = s.encode("utf-16-le")
            encoded_strings.extend(struct.pack("<H", len(s)))
            encoded_strings.extend(raw)
            encoded_strings.extend(b"\x00\x00")

    while len(encoded_strings) % 4 != 0:
        encoded_strings.append(0)

    sp_header_size = 28
    strings_start = sp_header_size + len(strings) * 4
    sp_chunk_size = strings_start + len(encoded_strings)
    sp_flags = UTF8_FLAG if utf8 else 0
    sp_chunk = (
        struct.pack(
            "<HHIIIIII",
            RES_STRING_POOL_TYPE,
            sp_header_size,
            sp_chunk_size,
            len(strings),
            0,
            sp_flags,
            strings_start,
            0,
        )
        + struct.pack(f"<{len(strings)}I", *offsets)
        + bytes(encoded_strings)
    )

    res_map_size = 8 + len(res_ids) * 4
    res_map_chunk = struct.pack("<HHI", RES_XML_RESOURCE_MAP_TYPE, 8, res_map_size) + struct.pack(
        f"<{len(res_ids)}I", *res_ids
    )

    attr_bytes = bytearray()
    for name_idx, data_type, data in attrs:
        attr_bytes.extend(
            struct.pack(
                "<iiiHBBI",
                -1,         # ns
                name_idx,
                -1,         # rawValue
                8,          # typedValue size
                0,          # res0
                data_type,
                data,
            )
        )

    elem_ext = struct.pack("<iiHHHHHH", -1, 0, 20, 20, len(attrs), 0, 0, 0) + bytes(
        attr_bytes
    )
    elem_chunk = struct.pack("<HHIii", RES_XML_START_ELEMENT_TYPE, 16, 16 + len(elem_ext), 1, -1) + elem_ext

    body = sp_chunk + res_map_chunk + elem_chunk
    return struct.pack("<HHI", RES_XML_TYPE, 8, 8 + len(body)) + body


def write_apk(path: Path, entries: dict[str, bytes]) -> Path:
    with zipfile.ZipFile(path, "w") as zf:
        for name, data in entries.items():
            zf.writestr(name, data)
    return path


class VerifyApkTests(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.tmp_dir = Path(self.tmp.name)

    def tearDown(self) -> None:
        self.tmp.cleanup()

    def _base_entries(self, *, utf8: bool = False) -> dict[str, bytes]:
        return {
            "AndroidManifest.xml": make_axml_manifest(min_sdk=31, target_sdk=36, utf8=utf8),
            "classes.dex": b"dex\n039\x00",
            "lib/arm64-v8a/libtivi_core.so": make_elf64_so(p_align=16384),
        }

    def test_valid_apk_passes_utf16_and_utf8(self) -> None:
        for idx, utf8 in enumerate((False, True)):
            apk = write_apk(self.tmp_dir / f"valid_{idx}.apk", self._base_entries(utf8=utf8))
            result = verify_apk(apk, verify_signature=False, aapt2_path="")
            self.assertEqual(result["min_sdk"], 31)
            self.assertEqual(result["target_sdk"], 36)
            self.assertEqual(result["so_files"], ["lib/arm64-v8a/libtivi_core.so"])
            self.assertEqual(result["tivi_core_elf"]["pt_load_alignments"], [16384])

    def test_missing_tivi_core_so_rejected(self) -> None:
        entries = self._base_entries()
        del entries["lib/arm64-v8a/libtivi_core.so"]
        apk = write_apk(self.tmp_dir / "missing_so.apk", entries)
        with self.assertRaisesRegex(ApkValidationError, "libtivi_core.so"):
            verify_apk(apk, verify_signature=False, aapt2_path="")

    def test_4k_page_alignment_rejected(self) -> None:
        entries = self._base_entries()
        entries["lib/arm64-v8a/libtivi_core.so"] = make_elf64_so(p_align=4096)
        apk = write_apk(self.tmp_dir / "align4k.apk", entries)
        with self.assertRaisesRegex(ApkValidationError, "p_align=4096"):
            verify_apk(apk, verify_signature=False, aapt2_path="")

    def test_wrong_elf_architecture_rejected(self) -> None:
        entries = self._base_entries()
        entries["lib/arm64-v8a/libtivi_core.so"] = make_elf64_so(machine=62)  # EM_X86_64
        apk = write_apk(self.tmp_dir / "x86_so.apk", entries)
        with self.assertRaisesRegex(ApkValidationError, "EM_AARCH64"):
            verify_apk(apk, verify_signature=False, aapt2_path="")

    def test_non_arm64_abi_so_rejected(self) -> None:
        for bad_so in (
            "lib/armeabi-v7a/libjnidispatch.so",
            "lib/x86/libtivi_core.so",
            "lib/x86_64/libffmpegJNI.so",
        ):
            entries = self._base_entries()
            entries[bad_so] = make_elf64_so()
            apk = write_apk(self.tmp_dir / f"{Path(bad_so).parent.name}.apk", entries)
            with self.assertRaisesRegex(ApkValidationError, "Non-arm64-v8a"):
                verify_apk(apk, verify_signature=False, aapt2_path="")

    def test_reference_and_secret_leaks_rejected(self) -> None:
        for leaked in (
            "reference/sample.xapk",
            "assets/reference/strings.xml",
            "assets/signing.jks",
            "keystore.properties",
            "res/raw/leak.xapk",
        ):
            entries = self._base_entries()
            entries[leaked] = b"secret"
            apk = write_apk(self.tmp_dir / "leak.apk", entries)
            with self.assertRaisesRegex(ApkValidationError, "leaked into APK"):
                verify_apk(apk, verify_signature=False, aapt2_path="")

    def test_sdk_version_bounds_enforced(self) -> None:
        entries = self._base_entries()
        entries["AndroidManifest.xml"] = make_axml_manifest(min_sdk=28, target_sdk=36)
        apk = write_apk(self.tmp_dir / "low_minsdk.apk", entries)
        with self.assertRaisesRegex(ApkValidationError, "minSdk"):
            verify_apk(apk, verify_signature=False, aapt2_path="")

        entries["AndroidManifest.xml"] = make_axml_manifest(min_sdk=31, target_sdk=35)
        apk = write_apk(self.tmp_dir / "wrong_target.apk", entries)
        with self.assertRaisesRegex(ApkValidationError, "targetSdk"):
            verify_apk(apk, verify_signature=False, aapt2_path="")

    def test_apksigner_invocation_failure_propagates(self) -> None:
        apk = write_apk(self.tmp_dir / "sig.apk", self._base_entries())
        fake_res = mock.Mock(returncode=1, stdout="", stderr="DOES NOT VERIFY")
        with mock.patch("verify_apk.subprocess.run", return_value=fake_res) as run_mock:
            with self.assertRaisesRegex(ApkValidationError, "apksigner verify failed"):
                verify_apk(
                    apk,
                    verify_signature=True,
                    apksigner_path="/fake/apksigner",
                    aapt2_path="",
                )
            run_mock.assert_called_once()

    def test_cli_skip_signature_exit_zero(self) -> None:
        apk = write_apk(self.tmp_dir / "cli.apk", self._base_entries())
        with mock.patch("verify_apk._find_build_tool", return_value=None):
            rc = main(["--skip-signature", str(apk)])
        self.assertEqual(rc, 0)

    def test_repo_gitignore_has_required_leak_guards(self) -> None:
        repo_root = Path(__file__).resolve().parent.parent
        missing = check_gitignore(repo_root / ".gitignore")
        self.assertEqual(missing, [], f".gitignore missing required guards: {missing}")


if __name__ == "__main__":
    unittest.main()
