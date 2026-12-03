# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Stefan Gangefors
"""Tests for check_bundle.py (python3 -m unittest discover -s .github/scripts)."""

import contextlib
import io
import os
import struct
import subprocess
import sys
import tempfile
import unittest
import zipfile

import check_bundle as cb

HERE = os.path.dirname(os.path.abspath(__file__))
PT_LOAD = 1
PT_DYNAMIC = 2


def elf(aligns, bits=64, little=True, dynamic_align=8):
    """A minimal ELF shared object whose PT_LOAD segments have `aligns`,
    plus one PT_DYNAMIC segment (whose alignment must not matter)."""
    e = "<" if little else ">"
    headers = [(PT_LOAD, a) for a in aligns] + [(PT_DYNAMIC, dynamic_align)]
    if bits == 64:
        ehsize, phentsize = 64, 56
        ident = b"\x7fELF" + bytes([2, 1 if little else 2, 1]) + bytes(9)
        head = ident + struct.pack(
            e + "HHIQQQIHHHHHH", 3, 183, 1, 0, ehsize, 0, 0, ehsize, phentsize, len(headers), 0, 0, 0
        )
        ph = b"".join(
            struct.pack(e + "IIQQQQQQ", t, 5, 0, 0, 0, 0x1000, 0x1000, a) for t, a in headers
        )
    else:
        ehsize, phentsize = 52, 32
        ident = b"\x7fELF" + bytes([1, 1 if little else 2, 1]) + bytes(9)
        head = ident + struct.pack(
            e + "HHIIIIIHHHHHH", 3, 40, 1, 0, ehsize, 0, 0, ehsize, phentsize, len(headers), 0, 0, 0
        )
        ph = b"".join(
            struct.pack(e + "IIIIIIII", t, 0, 0, 0, 0x1000, 0x1000, 5, a) for t, a in headers
        )
    assert len(head) == ehsize
    return head + ph + b"\0" * 64


ALIGNED = elf([0x4000, 0x4000])
SMALL = elf([0x1000, 0x1000])


class CheckBundle(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)

    def bundle(self, files, name="app.aab"):
        path = os.path.join(self.tmp.name, name)
        with zipfile.ZipFile(path, "w") as z:
            for n, data in files.items():
                z.writestr(n, data)
        return path

    def run_check(self, *args):
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            code = cb.main(list(args))
        return code, out.getvalue() + err.getvalue()

    def test_16k_aligned_libraries_pass(self):
        path = self.bundle({"base/lib/arm64-v8a/libmoto_ffi.so": ALIGNED, "base/dex/classes.dex": b"dex"})
        code, out = self.run_check(path)
        self.assertEqual(code, 0, out)

    def test_a_4k_library_fails_and_is_named(self):
        path = self.bundle(
            {
                "base/lib/arm64-v8a/libgood.so": ALIGNED,
                "base/lib/arm64-v8a/libbad.so": SMALL,
            }
        )
        code, out = self.run_check(path)
        self.assertEqual(code, 1)
        self.assertIn("base/lib/arm64-v8a/libbad.so", out)
        self.assertNotIn("libgood.so", out)

    def test_one_small_segment_among_aligned_ones_fails(self):
        path = self.bundle({"lib/x86_64/libmixed.so": elf([0x4000, 0x1000, 0x10000])}, "app.apk")
        code, out = self.run_check(path)
        self.assertEqual(code, 1)
        self.assertIn("lib/x86_64/libmixed.so", out)

    def test_larger_alignment_and_non_load_segments_pass(self):
        path = self.bundle({"lib/arm64-v8a/libbig.so": elf([0x10000], dynamic_align=8)}, "app.apk")
        self.assertEqual(self.run_check(path)[0], 0)

    def test_mixed_abis_are_each_checked(self):
        path = self.bundle(
            {
                "base/lib/arm64-v8a/libmoto_ffi.so": ALIGNED,
                "base/lib/x86_64/libmoto_ffi.so": SMALL,
                "base/lib/armeabi-v7a/libmoto_ffi.so": elf([0x4000], bits=32),
                "base/lib/x86/libmoto_ffi.so": elf([0x1000], bits=32),
            }
        )
        code, out = self.run_check(path)
        self.assertEqual(code, 1)
        self.assertIn("base/lib/x86_64/libmoto_ffi.so", out)
        self.assertIn("base/lib/x86/libmoto_ffi.so", out)
        self.assertNotIn("arm64-v8a", out)
        self.assertNotIn("armeabi-v7a", out)

    def test_elf32_and_elf64_both_byte_orders(self):
        for bits in (32, 64):
            for little in (True, False):
                with self.subTest(bits=bits, little=little):
                    ok = self.bundle({"lib/a/libok.so": elf([0x4000], bits, little)}, f"ok{bits}{little}.apk")
                    self.assertEqual(self.run_check(ok)[0], 0)
                    bad = self.bundle({"lib/a/libbad.so": elf([0x1000], bits, little)}, f"bad{bits}{little}.apk")
                    self.assertEqual(self.run_check(bad)[0], 1)

    def test_a_zip_without_native_libraries_passes(self):
        path = self.bundle({"base/dex/classes.dex": b"dex", "base/manifest/AndroidManifest.xml": b"x"})
        code, out = self.run_check(path)
        self.assertEqual(code, 0, out)

    def test_so_files_outside_a_lib_folder_are_ignored(self):
        path = self.bundle({"assets/libnot_native.so": b"not an elf", "base/libx.so": SMALL})
        self.assertEqual(self.run_check(path)[0], 0)

    def corrupt_cases(self):
        no_load = elf([])
        too_many_headers = bytearray(ALIGNED)
        struct.pack_into("<H", too_many_headers, 56, 0xFFFF)
        far_headers = bytearray(ALIGNED)
        struct.pack_into("<Q", far_headers, 32, 1 << 62)
        short_entries = bytearray(ALIGNED)
        struct.pack_into("<H", short_entries, 54, 8)
        bad_class = bytearray(ALIGNED)
        bad_class[4] = 9
        bad_order = bytearray(ALIGNED)
        bad_order[5] = 0
        return {
            "empty": b"",
            "not elf": b"this is not an ELF file at all, just text",
            "truncated header": ALIGNED[:20],
            "truncated program headers": ALIGNED[:64 + 30],
            "no load segment": no_load,
            "too many headers": bytes(too_many_headers),
            "headers past the end": bytes(far_headers),
            "short header entries": bytes(short_entries),
            "bad class": bytes(bad_class),
            "bad byte order": bytes(bad_order),
        }

    def test_broken_libraries_fail_with_one_line(self):
        for label, data in self.corrupt_cases().items():
            with self.subTest(label):
                path = self.bundle({"lib/arm64-v8a/libbroken.so": data}, "broken.apk")
                code, out = self.run_check(path)
                self.assertEqual(code, 1)
                self.assertEqual(len(out.strip().splitlines()), 1, out)
                self.assertIn("libbroken.so", out)
                self.assertNotIn("Traceback", out)

    def test_every_prefix_of_a_library_is_handled(self):
        for n in range(len(ALIGNED)):
            path = self.bundle({"lib/a/libcut.so": ALIGNED[:n]}, "cut.apk")
            code, out = self.run_check(path)
            self.assertIn(code, (0, 1), n)
            self.assertNotIn("Traceback", out)

    def test_command_line_never_prints_a_traceback(self):
        empty = self.bundle({"lib/arm64-v8a/libempty.so": b""}, "empty.apk")
        junk = os.path.join(self.tmp.name, "junk.aab")
        with open(junk, "wb") as f:
            f.write(b"not a zip")
        missing = os.path.join(self.tmp.name, "missing.aab")
        script = os.path.join(HERE, "check_bundle.py")
        for path in (empty, junk, missing):
            with self.subTest(path=os.path.basename(path)):
                r = subprocess.run(
                    [sys.executable, "-I", script, path], capture_output=True, text=True, check=False
                )
                self.assertEqual(r.returncode, 1)
                self.assertNotIn("Traceback", r.stderr + r.stdout)
                self.assertEqual(len((r.stdout + r.stderr).strip().splitlines()), 1, r.stdout + r.stderr)

    def test_names_are_printed_escaped_on_one_line(self):
        # A hostile entry name must not break the one-line output or start
        # a GitHub workflow command on a line of its own.
        names = {
            "lib/a\n::error::forged/libx.so": SMALL,
            "lib/a/liby\r \x1b[31m\\.so": SMALL,
            "META-INF/A\n::warning::x.RSA": b"sig",
        }
        path = self.bundle(names, "hostile.aab")
        code, out = self.run_check(path, "--unsigned")
        self.assertEqual(code, 1)
        lines = out.strip().splitlines()
        self.assertEqual(len(lines), 3, out)
        for line in lines:
            self.assertTrue(line.startswith("check_bundle: "), line)
        self.assertIn("lib/a\\n::error::forged/libx.so", out)
        self.assertIn("liby\\r\\u2028\\x1b[31m\\\\.so", out)
        self.assertNotIn("\x1b", out)

    def test_shown_keeps_ordinary_names(self):
        self.assertEqual(cb.shown("base/lib/arm64-v8a/libmoto ffi.so"), "base/lib/arm64-v8a/libmoto ffi.so")
        self.assertEqual(cb.shown("lib/å/libä.so"), "lib/å/libä.so")

    def test_usage_errors_exit_2(self):
        with contextlib.redirect_stderr(io.StringIO()):
            self.assertEqual(cb.main([]), 2)
            self.assertEqual(cb.main(["a", "b"]), 2)
            self.assertEqual(cb.main(["--signed", "a"]), 2)

    def test_unsigned_fails_on_each_signature_file_kind(self):
        for ext in ("SF", "RSA", "EC", "DSA", "rsa"):
            with self.subTest(ext):
                path = self.bundle(
                    {"base/lib/arm64-v8a/libmoto_ffi.so": ALIGNED, f"META-INF/UPLOAD.{ext}": b"sig"},
                    f"signed-{ext}.aab",
                )
                code, out = self.run_check(path, "--unsigned")
                self.assertEqual(code, 1)
                self.assertIn(f"META-INF/UPLOAD.{ext}", out)
                # Without --unsigned, a signature is fine.
                self.assertEqual(self.run_check(path)[0], 0)

    def test_unsigned_passes_without_signature_files(self):
        path = self.bundle(
            {
                "base/lib/arm64-v8a/libmoto_ffi.so": ALIGNED,
                "META-INF/MANIFEST.MF": b"Manifest-Version: 1.0\n",
                "META-INF/com/android/build/gradle/app-metadata.properties": b"x",
                "base/root/META-INF/kotlin.SF.txt": b"not a signature",
            }
        )
        code, out = self.run_check(path, "--unsigned")
        self.assertEqual(code, 0, out)
        self.assertEqual(self.run_check("--unsigned", path)[0], 0)


if __name__ == "__main__":
    unittest.main()
