"""Recover a symbol map from theHunter.exe and generate AOB patterns from it.

Why this exists
---------------
A trainer needs addresses, and there are two ways to get them: copy constants
from somewhere and hope the build matches, or derive them from the binary in
front of you. This does the second.

The lever is that the client was shipped with its debug logging intact. 365
`CClass::Method` strings survive in .rdata, and each one is referenced by the
function that logs it - so a string cross-reference walks straight back to a
named function. That turns an unnamed 9 MB .text into a map with hundreds of
labelled entry points, which is the difference between "scan for a float that
changes when I walk" and "look inside CPlayer::Update".

What it produces
----------------
  --symbols     name -> address for every function reachable from a retained
                debug string, written to symbols.json
  --pattern A   a unique AOB pattern for an address, ready to paste into
                signatures.json
  --find TEXT   search the symbol map
  --strings RE  search the retained strings themselves

What it does not do
-------------------
It does not invent struct offsets. Field offsets inside CPlayer/CWeapon are
not recoverable from strings; they come from watching the running process, and
the trainer reports the features that need them as unavailable until they are
filled in. `--disasm` prints the `this+offset` accesses a named function makes,
which is the starting point for that.

Runs on ordinary Python 3, offline, against the file on disk.

    python find_signatures.py --symbols
    python find_signatures.py --find CPlayer
    python find_signatures.py --disasm CPlayer::Update
    python find_signatures.py --pattern 0x0054B4E0
"""

import argparse
import json
import os
import re
import struct
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
DEFAULT_EXE = os.path.abspath(
    os.path.join(HERE, "..", "..", "..", "game", "theHunter.exe"))


# ---------------------------------------------------------------------------
# PE parsing
# ---------------------------------------------------------------------------

class Image(object):
    def __init__(self, path):
        with open(path, "rb") as fh:
            self.data = fh.read()
        d = self.data
        if d[:2] != b"MZ":
            raise ValueError("%s is not a PE image" % path)
        pe = struct.unpack_from("<I", d, 0x3C)[0]
        if d[pe:pe + 4] != b"PE\0\0":
            raise ValueError("bad PE header in %s" % path)
        self.machine = struct.unpack_from("<H", d, pe + 4)[0]
        nsec = struct.unpack_from("<H", d, pe + 6)[0]
        optsz = struct.unpack_from("<H", d, pe + 20)[0]
        self.base = struct.unpack_from("<I", d, pe + 24 + 28)[0]
        self.sections = []
        off = pe + 24 + optsz
        for i in range(nsec):
            o = off + 40 * i
            name = d[o:o + 8].rstrip(b"\0").decode("latin1")
            vsz, va, rsz, ra = struct.unpack_from("<IIII", d, o + 8)
            chars = struct.unpack_from("<I", d, o + 36)[0]
            self.sections.append((name, va, vsz, ra, rsz, chars))
        self.text = next(
            (s for s in self.sections
             if s[0] == ".text" or (s[5] & 0x20000000)), None)
        if self.text is None:
            raise ValueError("no executable section")

    # -- address conversion ------------------------------------------------

    def v2f(self, va):
        for _n, sva, vsz, ra, rsz, _c in self.sections:
            lo = self.base + sva
            if lo <= va < lo + min(vsz, rsz):
                return ra + (va - lo)
        return None

    def f2v(self, off):
        for _n, sva, _vsz, ra, rsz, _c in self.sections:
            if ra <= off < ra + rsz:
                return self.base + sva + (off - ra)
        return None

    @property
    def text_bounds(self):
        _n, sva, vsz, ra, rsz, _c = self.text
        return self.base + sva, min(vsz, rsz), ra

    def cstring(self, va, limit=300):
        off = self.v2f(va)
        if off is None:
            return None
        end = self.data.find(b"\0", off)
        if end < 0 or end - off > limit:
            return None
        try:
            return self.data[off:end].decode("ascii")
        except UnicodeDecodeError:
            return None


# ---------------------------------------------------------------------------
# symbol recovery
# ---------------------------------------------------------------------------

SYMBOL_RE = re.compile(rb"[A-Za-z_][A-Za-z0-9_]{2,60}::[A-Za-z_~][A-Za-z0-9_]{0,60}")

# Prologues that start a function in this compiler's output.
PROLOGUES = (
    b"\x55\x8b\xec",          # push ebp; mov ebp, esp
    b"\x55\x8b\xec\x83",      # ... sub esp, imm8
    b"\x53\x8b\xdc",          # push ebx; mov ebx, esp
)
# Bytes the linker pads between functions with.
PADDING = (0xCC, 0x90)


def retained_strings(img):
    """Every `Class::Method` literal still in the image, with its address.

    Matched against whole NUL-terminated strings rather than against raw
    bytes. The distinction matters: the logged names come in several shapes -
    a bare `CPlayer::Update`, a `CGameStateRun::Update()` with parentheses,
    and format strings like `CItemManager::CreateItem: index: %d, ...`. Keying
    on the symbol prefix of a complete string catches all three, where
    requiring the match itself to be NUL-terminated only caught the first.
    """
    out = {}
    data = img.data
    for m in SYMBOL_RE.finditer(data):
        start = m.start()
        # The symbol must begin a string: the byte before it is a terminator
        # or padding, never another printable character. Without this, a
        # substring inside a longer message is picked up as its own symbol.
        if start and 0x20 <= data[start - 1] <= 0x7E:
            continue
        # ...and the string it begins has to actually end somewhere sane.
        end = data.find(b"\0", m.end(), m.end() + 400)
        if end < 0:
            continue
        va = img.f2v(start)
        if va is None:
            continue
        # Key on the symbol, not the whole format string, so the same function
        # logging several messages collapses to one entry.
        out.setdefault(m.group().decode("latin1"), []).append(va)
    return out


def xrefs(img, va):
    """Instruction addresses that load `va` as an immediate.

    The compiler passes a string literal to the logger in four different
    encodings depending on register pressure and calling convention, and
    covering only `push` misses roughly two thirds of them:

        68 imm32              push imm32
        B8+r imm32            mov r32, imm32
        C7 04 24 imm32        mov [esp], imm32
        C7 44 24 disp8 imm32  mov [esp+disp8], imm32
    """
    lo, size, raw = img.text_bounds
    body = img.data[raw:raw + size]
    needle = struct.pack("<I", va)
    hits = []
    pos = 0
    while True:
        i = body.find(needle, pos)
        if i < 0:
            break
        pos = i + 1
        if i >= 1 and body[i - 1] == 0x68:
            hits.append(lo + i - 1)
        elif i >= 1 and 0xB8 <= body[i - 1] <= 0xBF:
            hits.append(lo + i - 1)
        elif i >= 4 and body[i - 4] == 0xC7 and body[i - 3] == 0x44 \
                and body[i - 2] == 0x24:
            hits.append(lo + i - 4)
        elif i >= 3 and body[i - 3] == 0xC7 and body[i - 2] == 0x04 \
                and body[i - 1] == 0x24:
            hits.append(lo + i - 3)
    return hits


def function_start(img, addr, max_back=0x3000):
    """Walk back from an address to the start of its function.

    Two signals, and the padding one is the more reliable: the linker fills
    between functions with 0xCC (or 0x90), so the first byte after a run of
    padding is a function start. The prologue check catches functions that
    happen to sit flush against the previous one.
    """
    lo, size, raw = img.text_bounds
    off = raw + (addr - lo)
    limit = max(raw, off - max_back)
    d = img.data

    i = off
    while i > limit:
        i -= 1
        if d[i] in PADDING:
            # Skip the whole padding run, then take what follows.
            j = i
            while j > limit and d[j - 1] in PADDING:
                j -= 1
            start = i + 1
            # A single 0x90 mid-function is a real instruction, not padding;
            # require a run of at least two, or an explicit 0xCC.
            if d[i] == 0xCC or (i - j) >= 1:
                if start <= off:
                    return lo + (start - raw)
        for p in PROLOGUES:
            if d[i:i + len(p)] == p:
                return lo + (i - raw)
    return 0


def build_symbols(img, verbose=False):
    """name -> {"string": va, "functions": [addresses]}"""
    strings = retained_strings(img)
    symbols = {}
    for name, addrs in sorted(strings.items()):
        funcs = []
        for sva in addrs:
            for ref in xrefs(img, sva):
                start = function_start(img, ref)
                if start and start not in funcs:
                    funcs.append(start)
        if funcs:
            symbols[name] = {"string": addrs[0], "functions": sorted(funcs)}
            if verbose:
                print("  %-52s %s" % (name, ", ".join("0x%08X" % f
                                                      for f in funcs)))
    return symbols


# ---------------------------------------------------------------------------
# pattern generation
# ---------------------------------------------------------------------------

# Opcodes whose trailing 4 bytes are a relative displacement or an absolute
# address - both move between builds, so they are wildcarded.
def wildcard_spans(code):
    """Byte indices within `code` that should become wildcards.

    Deliberately conservative: it only recognises the encodings where the
    operand is unambiguously an address, so a pattern is never over-wildcarded
    into uselessness.
    """
    spans = set()
    i = 0
    n = len(code)
    while i < n:
        op = code[i]
        if op in (0xE8, 0xE9):            # call/jmp rel32
            spans.update(range(i + 1, min(i + 5, n)))
            i += 5
            continue
        if op == 0x0F and i + 1 < n and 0x80 <= code[i + 1] <= 0x8F:
            spans.update(range(i + 2, min(i + 6, n)))   # jcc rel32
            i += 6
            continue
        if op == 0x68:                    # push imm32
            spans.update(range(i + 1, min(i + 5, n)))
            i += 5
            continue
        if 0xB8 <= op <= 0xBF:            # mov r32, imm32
            spans.update(range(i + 1, min(i + 5, n)))
            i += 5
            continue
        if op in (0xA1, 0xA3):            # mov eax, [moffs32] / reverse
            spans.update(range(i + 1, min(i + 5, n)))
            i += 5
            continue
        i += 1
    return spans


def make_pattern(img, addr, length=24):
    off = img.v2f(addr)
    if off is None:
        raise ValueError("0x%08X is not in a mapped section" % addr)
    code = img.data[off:off + length]
    spans = wildcard_spans(code)
    return " ".join("??" if i in spans else "%02X" % b
                    for i, b in enumerate(code))


def count_matches(img, pattern):
    lo, size, raw = img.text_bounds
    body = img.data[raw:raw + size]
    toks = pattern.split()
    pat = [None if t in ("?", "??") else int(t, 16) for t in toks]
    fixed = [i for i, v in enumerate(pat) if v is not None]
    if not fixed:
        return -1
    first = fixed[0]
    anchor = bytes([pat[first]])
    hits, pos, end = 0, 0, len(body) - len(pat)
    while pos <= end:
        i = body.find(anchor, pos + first)
        if i < 0 or i - first > end:
            break
        s = i - first
        if all(pat[k] is None or body[s + k] == pat[k] for k in range(len(pat))):
            hits += 1
        pos = s + 1
    return hits


def function_end(img, addr, limit=0x4000):
    """End of the function starting at `addr`, found by the linker padding
    that follows it."""
    off = img.v2f(addr)
    if off is None:
        return 0
    d = img.data
    i = off
    stop = off + limit
    while i < stop - 1:
        if d[i] == 0xCC and d[i + 1] == 0xCC:
            return img.f2v(i)
        i += 1
    return 0


def return_encoding(img, addr):
    """Work out how to make a function return immediately, without guessing
    its calling convention.

    The function already knows: its own epilogue ends in either `C3` (the
    caller cleans the stack) or `C2 imm16` (the callee pops imm16 bytes of
    arguments). Copying that exact encoding to the entry point produces an
    early return that unwinds the stack the same way the real return would.

    Patching an entry to a bare `C3` without checking is how a trainer
    corrupts the stack on a __stdcall function and crashes several frames
    later somewhere unrelated.
    """
    start_off = img.v2f(addr)
    end_va = function_end(img, addr)
    if start_off is None or not end_va:
        return None, "could not find the end of the function"
    end_off = img.v2f(end_va)
    d = img.data

    # Walk back from the padding to the last return instruction.
    for i in range(end_off - 1, max(start_off, end_off - 64) - 1, -1):
        if d[i] == 0xC3:
            return b"\xC3", "ret (caller cleans)"
        if d[i] == 0xC2 and i + 2 < end_off:
            imm = struct.unpack_from("<H", d, i + 1)[0]
            if imm <= 256 and imm % 4 == 0:
                return bytes([0xC2]) + struct.pack("<H", imm), \
                    "ret %d (callee pops %d bytes)" % (imm, imm)
    return None, "no recognisable return instruction in the epilogue"


def unique_pattern(img, addr, start=16, limit=64):
    """Grow a pattern until it matches exactly once."""
    for length in range(start, limit + 1, 4):
        pattern = make_pattern(img, addr, length)
        n = count_matches(img, pattern)
        if n == 1:
            return pattern, length
    return None, 0


# ---------------------------------------------------------------------------
# light disassembly: this+offset accesses
# ---------------------------------------------------------------------------

def field_accesses(img, addr, length=0x400):
    """Report `mov reg, [ecx+disp]` style accesses in a function.

    Not a disassembler - it recognises the handful of ModRM forms used for
    member access off the `this` pointer, which is enough to turn "somewhere
    in CPlayer" into a shortlist of candidate field offsets.
    """
    off = img.v2f(addr)
    if off is None:
        return []
    code = img.data[off:off + length]
    out = []
    i = 0
    while i < len(code) - 3:
        op = code[i]
        # 8B /r  mov r32, r/m32   |  89 /r  mov r/m32, r32
        # D9 /r  fld m32          |  D9 /2  fst  m32
        if op in (0x8B, 0x89, 0xD9, 0xF3):
            modrm = code[i + 1] if op != 0xF3 else code[i + 2]
            base = i + 2 if op != 0xF3 else i + 3
            mod = modrm >> 6
            rm = modrm & 7
            if rm != 4 and mod in (1, 2):      # no SIB, has displacement
                if mod == 1:
                    disp = struct.unpack_from("<b", code, base)[0]
                    size = base + 1
                else:
                    disp = struct.unpack_from("<i", code, base)[0]
                    size = base + 4
                if 0 < disp < 0x4000:
                    out.append((addr + i, disp, code[i:size].hex()))
                i = size
                continue
        i += 1
    return out


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------

def cmd_symbols(img, args):
    print("recovering symbols from %s" % args.exe)
    symbols = build_symbols(img, verbose=args.verbose)
    path = args.out or os.path.join(HERE, "symbols.json")
    with open(path, "w") as fh:
        json.dump({k: {"string": "0x%08X" % v["string"],
                       "functions": ["0x%08X" % f for f in v["functions"]]}
                   for k, v in symbols.items()}, fh, indent=2, sort_keys=True)
    print("%d symbols resolved to %d distinct functions"
          % (len(symbols),
             len(set(f for v in symbols.values() for f in v["functions"]))))
    print("written to %s" % path)
    return 0


def cmd_find(img, args):
    symbols = build_symbols(img)
    needle = args.find.lower()
    hits = [(k, v) for k, v in sorted(symbols.items()) if needle in k.lower()]
    if not hits:
        print("no symbol matching %r" % args.find)
        return 1
    for name, v in hits:
        print("%-54s %s" % (name, ", ".join("0x%08X" % f
                                            for f in v["functions"])))
    return 0


def cmd_strings(img, args):
    rx = re.compile(args.strings, re.I)
    seen = set()
    for m in re.finditer(rb"[\x20-\x7e]{4,}", img.data):
        s = m.group().decode("latin1")
        if s in seen or not rx.search(s):
            continue
        seen.add(s)
        va = img.f2v(m.start())
        print("0x%08X  %s" % (va or 0, s[:110]))
        if len(seen) >= args.limit:
            print("... (%d shown, use --limit for more)" % args.limit)
            break
    return 0


def cmd_pattern(img, args):
    addr = int(args.pattern, 0)
    pattern, length = unique_pattern(img, addr)
    if not pattern:
        print("could not make a unique pattern for 0x%08X within 64 bytes"
              % addr)
        print("nearest attempt (%d bytes, %d matches):"
              % (24, count_matches(img, make_pattern(img, addr, 24))))
        print("  " + make_pattern(img, addr, 24))
        return 1
    print("unique at %d bytes:" % length)
    print("  %s" % pattern)
    print("")
    print("signatures.json entry:")
    print(json.dumps({"kind": "site", "pattern": pattern, "nop": 0}, indent=2))
    return 0


def cmd_skip(img, args):
    """Emit a signatures.json entry that makes a whole function a no-op."""
    target = args.skip
    try:
        addr = int(target, 0)
        name = "0x%08X" % addr
    except ValueError:
        symbols = build_symbols(img)
        matches = [k for k in symbols if target.lower() in k.lower()]
        if len(matches) != 1:
            print("no single symbol matching %r%s" % (
                target, (" (%d candidates)" % len(matches)) if matches else ""))
            for k in matches[:20]:
                print("   " + k)
            return 1
        name = matches[0]
        addr = symbols[name]["functions"][0]

    payload, how = return_encoding(img, addr)
    if payload is None:
        print("%s @ 0x%08X: %s" % (name, addr, how))
        return 1

    pattern, length = unique_pattern(img, addr)
    if not pattern:
        print("%s @ 0x%08X: no unique pattern within 64 bytes" % (name, addr))
        return 1

    end = function_end(img, addr)
    print("%s @ 0x%08X" % (name, addr))
    print("  size          : %d bytes" % (end - addr if end else 0))
    print("  early return  : %s -> %s"
          % (" ".join("%02X" % b for b in payload), how))
    print("  unique pattern: %s  (%d bytes)" % (pattern, length))
    print("")
    print("signatures.json entry:")
    print(json.dumps({
        "kind": "site",
        "pattern": pattern,
        "payload": " ".join("%02X" % b for b in payload),
        "note": "early return from %s" % name,
    }, indent=2))
    return 0


def cmd_disasm(img, args):
    symbols = build_symbols(img)
    name = args.disasm
    entry = symbols.get(name)
    if entry is None:
        matches = [k for k in symbols if name.lower() in k.lower()]
        if len(matches) != 1:
            print("no single symbol matching %r%s" % (
                name, (" (%d candidates)" % len(matches)) if matches else ""))
            for k in matches[:20]:
                print("   " + k)
            return 1
        entry = symbols[matches[0]]
        name = matches[0]
    for func in entry["functions"]:
        print("=== %s @ 0x%08X ===" % (name, func))
        accesses = field_accesses(img, func)
        if not accesses:
            print("   no simple field accesses found")
            continue
        counts = {}
        for _addr, disp, _raw in accesses:
            counts[disp] = counts.get(disp, 0) + 1
        for disp in sorted(counts):
            print("   this+0x%-5X  %d access(es)" % (disp, counts[disp]))
    return 0


def main(argv=None):
    parser = argparse.ArgumentParser(
        description="Recover symbols and AOB patterns from theHunter.exe.")
    parser.add_argument("--exe", default=DEFAULT_EXE)
    parser.add_argument("--out")
    parser.add_argument("--verbose", action="store_true")
    parser.add_argument("--limit", type=int, default=200)
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument("--symbols", action="store_true")
    group.add_argument("--find")
    group.add_argument("--strings")
    group.add_argument("--pattern")
    group.add_argument("--disasm")
    group.add_argument("--skip",
                       help="emit an early-return patch for a function")
    args = parser.parse_args(argv)

    if not os.path.isfile(args.exe):
        print("error: %s not found (pass --exe)" % args.exe, file=sys.stderr)
        return 1
    img = Image(args.exe)
    if img.machine != 0x14C:
        print("warning: expected a 32-bit image, got machine 0x%04X"
              % img.machine, file=sys.stderr)

    if args.symbols:
        return cmd_symbols(img, args)
    if args.find:
        return cmd_find(img, args)
    if args.strings:
        return cmd_strings(img, args)
    if args.pattern:
        return cmd_pattern(img, args)
    if args.disasm:
        return cmd_disasm(img, args)
    if args.skip:
        return cmd_skip(img, args)
    return 1


if __name__ == "__main__":
    sys.exit(main())
