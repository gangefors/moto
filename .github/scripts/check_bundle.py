# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Stefan Gangefors
"""Checks an Android App Bundle or APK before it ships (ADR-0021).

Every native library (a `.so` under a `lib/` folder) must have all its
loadable (PT_LOAD) segments aligned to at least 16 KB, so the app runs on
phones with 16 KB memory pages, as Play requires. With `--unsigned`, the
bundle must also carry no JAR signature (`.SF`, `.RSA`, `.EC` or `.DSA`
under `META-INF/`): the ordinary CI build proves that nothing signed it,
least of all the debug key.

    python3 check_bundle.py <aab|apk> [--unsigned]

The bundle is untrusted input: only the ELF and program headers of each
library are read, every offset is bounds-checked, and a broken file gives
exit 1 with a one-line reason, never a traceback. Prints one line per
problem. Exit 0: all good; 1: a problem; 2: usage.
"""

import struct
import sys
import unicodedata
import zipfile

MIN_ALIGN = 16384
PT_LOAD = 1
PN_XNUM = 0xFFFF
# The program headers sit right after the ELF header in every real
# library; refuse to read further into a file than this.
MAX_HEADER_BYTES = 1 << 20
SIGNATURE_EXTS = (".sf", ".rsa", ".ec", ".dsa")

USAGE = "usage: check_bundle.py <aab|apk> [--unsigned]"


class BadElf(Exception):
    """A library that isn't a well-formed ELF file."""


def shown(text):
    """`text` safe to print on one line: control and other invisible
    characters (a newline, which could start a workflow command, among
    them) and backslashes are escaped; anything else is kept as is."""
    out = []
    for ch in text:
        if ch == "\\":
            out.append("\\\\")
        elif unicodedata.category(ch)[0] in ("C", "Z") and ch != " ":
            # The same \x, \u and \U escapes as Python's repr.
            out.append(ascii(ch)[1:-1])
        else:
            out.append(ch)
    return "".join(out)


def is_native_library(name):
    parts = name.split("/")
    return name.endswith(".so") and "lib" in parts[:-1]


def is_signature_file(name):
    return name.startswith("META-INF/") and name.lower().endswith(SIGNATURE_EXTS)


def read_prefix(z, info, n):
    """The first n bytes of an entry, or fewer if it is shorter."""
    with z.open(info) as f:
        return f.read(n)


def load_alignments(z, info):
    """p_align of every PT_LOAD segment of the library `info`."""
    head = read_prefix(z, info, 64)
    if len(head) < 16 or head[:4] != b"\x7fELF":
        raise BadElf("not an ELF file")
    cls, data = head[4], head[5]
    if data == 1:
        e = "<"
    elif data == 2:
        e = ">"
    else:
        raise BadElf(f"unknown ELF byte order {data}")
    if cls == 1:
        ehsize, header, min_entry = 52, e + "16xHHIIIIIHHH", 32
    elif cls == 2:
        ehsize, header, min_entry = 64, e + "16xHHIQQQIHHH", 56
    else:
        raise BadElf(f"unknown ELF class {cls}")
    if len(head) < ehsize:
        raise BadElf("truncated ELF header")
    fields = struct.unpack_from(header, head)
    phoff, phentsize, phnum = fields[4], fields[8], fields[9]
    if phnum == PN_XNUM:
        raise BadElf("too many program headers")
    if phnum == 0:
        raise BadElf("no program headers")
    if phentsize < min_entry:
        raise BadElf(f"program header entry of {phentsize} bytes is too small")
    end = phoff + phnum * phentsize
    if phoff < ehsize or end > MAX_HEADER_BYTES:
        raise BadElf("program headers out of range")
    table = read_prefix(z, info, end)
    if len(table) < end:
        raise BadElf("truncated program headers")
    aligns = []
    for i in range(phnum):
        at = phoff + i * phentsize
        if cls == 1:
            p_type, p_align = struct.unpack_from(e + "I24xI", table, at)
        else:
            p_type, p_align = struct.unpack_from(e + "I44xQ", table, at)
        if p_type == PT_LOAD:
            aligns.append(p_align)
    if not aligns:
        raise BadElf("no loadable segment")
    return aligns


def check(path, unsigned):
    """Problems found in the bundle at `path`, one line each."""
    problems = []
    libraries = 0
    with zipfile.ZipFile(path) as z:
        for info in z.infolist():
            name = info.filename
            label = shown(name)
            if unsigned and is_signature_file(name):
                problems.append(f"{label}: signature file in a bundle that must be unsigned")
            if info.is_dir() or not is_native_library(name):
                continue
            libraries += 1
            try:
                aligns = load_alignments(z, info)
            except BadElf as err:
                problems.append(f"{label}: {err}")
                continue
            except Exception as err:  # noqa: BLE001 - any zip error is one line
                problems.append(f"{label}: unreadable ({type(err).__name__})")
                continue
            small = min(aligns)
            if small < MIN_ALIGN:
                problems.append(f"{label}: PT_LOAD segment aligned to {small} bytes, below {MIN_ALIGN}")
    return problems, libraries


def main(argv):
    unsigned = "--unsigned" in argv
    rest = [a for a in argv if a != "--unsigned"]
    if len(rest) != 1 or rest[0].startswith("-"):
        print(USAGE, file=sys.stderr)
        return 2
    path = rest[0]
    try:
        problems, libraries = check(path, unsigned)
    except Exception as err:  # noqa: BLE001 - untrusted input: one line, no traceback
        reason = shown(str(err)) if str(err) else type(err).__name__
        print(f"check_bundle: {shown(path)}: cannot read ({reason})", file=sys.stderr)
        return 1
    for p in problems:
        print(f"check_bundle: {p}", file=sys.stderr)
    if problems:
        return 1
    signed = ", no signature" if unsigned else ""
    print(f"check_bundle: {shown(path)}: {libraries} native libraries 16 KB aligned{signed}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
