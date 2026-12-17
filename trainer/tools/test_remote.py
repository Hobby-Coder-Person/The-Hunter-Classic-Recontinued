"""Exercise the helper's remote-memory backend without needing the game.

The helper's risky surface is the cross-process layer: OpenProcess, module
enumeration, VirtualQueryEx, ReadProcessMemory, WriteProcessMemory, and the
PE parsing and AOB scanning that run on top of them. All of that can be
proven against *this* interpreter - the helper attaches to Python's own pid
and does the same work it would do on theHunter.exe.

The one thing this cannot cover is whether a given signature is correct for
the game; that needs the game. It does cover whether a correct signature
would be found, patched and restored properly.

    python test_remote.py
"""

from __future__ import print_function

import os
import struct
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "py"))
sys.path.insert(0, os.path.join(HERE, "..", "py", "trainer"))

import mem        # noqa: E402
import patch      # noqa: E402
import process    # noqa: E402

failures = []


def check(label, ok, detail=""):
    print("  [%s] %s%s" % ("ok" if ok else "FAIL", label,
                           ("  - " + detail) if detail else ""))
    if not ok:
        failures.append(label)


def main():
    if not mem.AVAILABLE:
        print("this Python has no ctypes; nothing to test")
        return 2

    image = os.path.basename(sys.executable)
    pid = os.getpid()
    print("attaching to self: pid %d, image %s\n" % (pid, image))

    check("enumerate processes", any(
        p == pid for p, _ in process.find_processes(image)),
        "own pid found by name")

    try:
        proc = process.Process(pid, image=image)
    except Exception as exc:
        check("OpenProcess", False, repr(exc))
        return 1
    check("OpenProcess", True, "base 0x%08X" % proc.base)
    check("process reports alive", proc.alive)

    try:
        mem.attach(proc)
        check("backend switched", mem.attached() and mem.backend() == "remote")

        # PE parsing over ReadProcessMemory.
        try:
            start, size = mem.text_section(proc.base)
            ok = start > proc.base and 0 < size < 0x8000000
        except Exception as exc:
            start = size = 0
            ok = False
            check("text_section", False, repr(exc))
        if ok:
            check("text_section", True,
                  "0x%08X + 0x%X" % (start, size))

        # The DOS header is a known-good read at a known address.
        head = mem.read(proc.base, 2)
        check("remote read", head == b"MZ", repr(head))

        # A round-trip through a buffer we own, so a failed restore cannot
        # damage anything that matters.
        buf = (mem.ctypes.c_char * 16)()
        buf.raw = b"\xAA" * 16
        addr = mem.ctypes.addressof(buf)
        check("remote read of own buffer", mem.read(addr, 4) == b"\xAA" * 4)
        check("remote write", mem.write(addr, b"\xBB\xBB\xBB\xBB"))
        check("write landed", mem.read(addr, 4) == b"\xBB" * 4,
              repr(mem.read(addr, 4)))

        # Typed accessors.
        mem.write_f32(addr, 1.5)
        check("write_f32 / read_f32", abs(mem.read_f32(addr) - 1.5) < 1e-6)
        mem.write_i32(addr, -12345)
        check("write_i32 / read_i32", mem.read_i32(addr) == -12345)
        mem.write_vec3(addr, (1.0, 2.0, 3.0))
        check("vec3 round trip", mem.read_vec3(addr) == (1.0, 2.0, 3.0))

        # readable() should reject an address that is not mapped.
        check("readable rejects unmapped", not mem.readable(0x10, 4))
        check("readable accepts mapped", mem.readable(proc.base, 4))

        # Patch apply/restore on our own buffer.
        mem.write(addr, b"\x11\x22\x33\x44")
        p = patch.Patch("test", addr, b"\x90\x90\x90\x90")
        check("patch applies", p.apply())
        check("patch bytes present", mem.read(addr, 4) == b"\x90" * 4)
        check("second patch refused",
              not patch.Patch("other", addr, b"\xCC").apply())
        check("patch restores", p.restore())
        check("original bytes back", mem.read(addr, 4) == b"\x11\x22\x33\x44",
              repr(mem.read(addr, 4)))
        check("registry empty", patch.active_count() == 0)

        # AOB scan over the real .text of this image.
        if size:
            probe = mem.read(start + 0x40, 8)
            if probe:
                pattern = " ".join("%02X" % b for b in bytearray(probe))
                hits = mem.scan(pattern, limit=4)
                check("AOB scan finds a known sequence",
                      (start + 0x40) in hits,
                      "%d hit(s)" % len(hits))
                wild = pattern.split()
                wild[2] = "??"
                hits2 = mem.scan(" ".join(wild), limit=4)
                check("wildcards still match",
                      (start + 0x40) in hits2, "%d hit(s)" % len(hits2))
            check("absent pattern finds nothing",
                  mem.scan("DE AD BE EF DE AD BE EF DE AD BE EF", limit=2) == [])
    finally:
        mem.detach()
        proc.close()

    check("detached cleanly", not mem.attached())

    print("\n%s" % ("%d check(s) failed" % len(failures) if failures
                    else "all checks passed"))
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
