"""Memory access primitives - AOB scanning, reads, writes.

Two backends behind one API, chosen at runtime:

  * **in-process** - direct ctypes access to our own address space. Never
    used in the game: the client's CPython 2.7 is a trimmed build with no
    `_ctypes`, so this module loads inert there (AVAILABLE is False and every
    call is a no-op) rather than taking the trainer down with an ImportError.

  * **remote** - ReadProcessMemory / WriteProcessMemory against a handle to
    theHunter.exe, used by the external helper. Nothing is injected; no module
    is loaded into the client, so the `suspicious_dll` field it reports to the
    backend stays honest.

Features call the module-level functions and never know which is active. That
is the point of the split - `attach()` swaps the backend and the same feature
code works from outside the process.

Addresses are never hardcoded. Everything resolves through an AOB pattern
scan of the image's .text, so a different build resolves to its own addresses
instead of reading whatever happens to live at a stale constant.
"""

import struct

import log

AVAILABLE = False
UNAVAILABLE_REASON = ""

try:
    import ctypes
    import ctypes.wintypes as wt
    k32 = ctypes.windll.kernel32
    AVAILABLE = True
except Exception as exc:          # ImportError here, but do not gamble on it
    ctypes = None
    wt = None
    k32 = None
    UNAVAILABLE_REASON = (
        "ctypes is not available in this interpreter (%s). The game's "
        "python27.dll has no _ctypes built in, so nothing in-process can "
        "read or write memory." % exc)

PAGE_EXECUTE_READWRITE = 0x40
MEM_COMMIT = 0x1000
PAGE_GUARD = 0x100
PAGE_NOACCESS = 0x01

MEMORY_BASIC_INFORMATION = None

if AVAILABLE:
    class MEMORY_BASIC_INFORMATION(ctypes.Structure):
        _fields_ = [("BaseAddress", ctypes.c_void_p),
                    ("AllocationBase", ctypes.c_void_p),
                    ("AllocationProtect", wt.DWORD),
                    ("RegionSize", ctypes.c_size_t),
                    ("State", wt.DWORD),
                    ("Protect", wt.DWORD),
                    ("Type", wt.DWORD)]

    k32.VirtualQuery.argtypes = [ctypes.c_void_p,
                                 ctypes.POINTER(MEMORY_BASIC_INFORMATION),
                                 ctypes.c_size_t]
    k32.VirtualQuery.restype = ctypes.c_size_t
    k32.VirtualProtect.argtypes = [ctypes.c_void_p, ctypes.c_size_t,
                                   wt.DWORD, ctypes.POINTER(wt.DWORD)]
    k32.VirtualProtect.restype = wt.BOOL
    k32.GetModuleHandleW.argtypes = [wt.LPCWSTR]
    k32.GetModuleHandleW.restype = wt.HMODULE
    k32.ReadProcessMemory.argtypes = [wt.HANDLE, ctypes.c_void_p,
                                      ctypes.c_void_p, ctypes.c_size_t,
                                      ctypes.POINTER(ctypes.c_size_t)]
    k32.ReadProcessMemory.restype = wt.BOOL
    k32.WriteProcessMemory.argtypes = [wt.HANDLE, ctypes.c_void_p,
                                       ctypes.c_void_p, ctypes.c_size_t,
                                       ctypes.POINTER(ctypes.c_size_t)]
    k32.WriteProcessMemory.restype = wt.BOOL
    k32.VirtualProtectEx.argtypes = [wt.HANDLE, ctypes.c_void_p,
                                     ctypes.c_size_t, wt.DWORD,
                                     ctypes.POINTER(wt.DWORD)]
    k32.VirtualProtectEx.restype = wt.BOOL
    k32.VirtualQueryEx.argtypes = [wt.HANDLE, ctypes.c_void_p,
                                   ctypes.POINTER(MEMORY_BASIC_INFORMATION),
                                   ctypes.c_size_t]
    k32.VirtualQueryEx.restype = ctypes.c_size_t


# ---------------------------------------------------------------------------
# backends
# ---------------------------------------------------------------------------

class _NullTarget(object):
    """What the in-game trainer gets. Every call fails quietly."""

    name = "none"
    base = 0

    def readable(self, addr, size=1):
        return False

    def read(self, addr, size):
        return None

    def write(self, addr, data):
        return False


class _InProcess(object):
    """Our own address space."""

    name = "in-process"

    @property
    def base(self):
        return int(k32.GetModuleHandleW(None) or 0)

    def readable(self, addr, size=1):
        if not addr:
            return False
        mbi = MEMORY_BASIC_INFORMATION()
        if not k32.VirtualQuery(ctypes.c_void_p(addr), ctypes.byref(mbi),
                                ctypes.sizeof(mbi)):
            return False
        if mbi.State != MEM_COMMIT:
            return False
        if mbi.Protect & (PAGE_GUARD | PAGE_NOACCESS):
            return False
        return addr + size <= int(mbi.BaseAddress or 0) + mbi.RegionSize

    def read(self, addr, size):
        if not self.readable(addr, size):
            return None
        try:
            return ctypes.string_at(addr, size)
        except Exception:
            return None

    def write(self, addr, data):
        if not self.readable(addr, len(data)):
            return False
        old = wt.DWORD(0)
        if not k32.VirtualProtect(ctypes.c_void_p(addr), len(data),
                                  PAGE_EXECUTE_READWRITE, ctypes.byref(old)):
            return False
        try:
            ctypes.memmove(addr, data, len(data))
        except Exception:
            return False
        finally:
            k32.VirtualProtect(ctypes.c_void_p(addr), len(data), old,
                               ctypes.byref(old))
        return True


class _Remote(object):
    """Another process, through an open handle."""

    name = "remote"

    def __init__(self, proc):
        self.proc = proc

    @property
    def base(self):
        return self.proc.base

    def readable(self, addr, size=1):
        if not addr:
            return False
        mbi = MEMORY_BASIC_INFORMATION()
        if not k32.VirtualQueryEx(self.proc.handle, ctypes.c_void_p(addr),
                                  ctypes.byref(mbi), ctypes.sizeof(mbi)):
            return False
        if mbi.State != MEM_COMMIT:
            return False
        if mbi.Protect & (PAGE_GUARD | PAGE_NOACCESS):
            return False
        return addr + size <= int(mbi.BaseAddress or 0) + mbi.RegionSize

    def read(self, addr, size):
        if not addr or size <= 0:
            return None
        buf = ctypes.create_string_buffer(size)
        got = ctypes.c_size_t(0)
        ok = k32.ReadProcessMemory(self.proc.handle, ctypes.c_void_p(addr),
                                   buf, size, ctypes.byref(got))
        # A partial read is a failure here. Callers slice structures out of
        # what comes back, and a short buffer would be silently misparsed.
        if not ok or got.value != size:
            return None
        return buf.raw

    def write(self, addr, data):
        if not self.readable(addr, len(data)):
            return False
        old = wt.DWORD(0)
        if not k32.VirtualProtectEx(self.proc.handle, ctypes.c_void_p(addr),
                                    len(data), PAGE_EXECUTE_READWRITE,
                                    ctypes.byref(old)):
            return False
        try:
            put = ctypes.c_size_t(0)
            buf = ctypes.create_string_buffer(data, len(data))
            ok = k32.WriteProcessMemory(self.proc.handle,
                                        ctypes.c_void_p(addr), buf,
                                        len(data), ctypes.byref(put))
            return bool(ok) and put.value == len(data)
        finally:
            k32.VirtualProtectEx(self.proc.handle, ctypes.c_void_p(addr),
                                 len(data), old, ctypes.byref(old))


_target = _InProcess() if AVAILABLE else _NullTarget()


def attach(proc):
    """Point every read and write at another process."""
    global _target
    if not AVAILABLE:
        raise RuntimeError(UNAVAILABLE_REASON)
    _target = _Remote(proc)
    log.info("memory backend: remote, pid %d" % proc.pid)
    return _target


def detach():
    global _target
    _target = _InProcess() if AVAILABLE else _NullTarget()


def backend():
    return _target.name


def attached():
    return isinstance(_target, _Remote)


# ---------------------------------------------------------------------------
# module layout
# ---------------------------------------------------------------------------

def module_base(name=None):
    """Base address of the game image in whichever process is active."""
    if not AVAILABLE:
        return 0
    return _target.base


def text_section(base):
    """(start, size) of the image's executable section, parsed from its PE
    headers. Scanning only .text keeps a sweep to ~9 MB rather than the whole
    address space.

    Reads go through the active backend, so this works identically on our own
    image and on a remote one.
    """
    if not AVAILABLE or not base:
        raise RuntimeError(UNAVAILABLE_REASON or "no module base")
    head = read(base + 0x3C, 4)
    if head is None:
        raise RuntimeError("could not read the PE header at 0x%08X" % base)
    pe = base + struct.unpack("<I", head)[0]
    hdr = read(pe, 24)
    if hdr is None:
        raise RuntimeError("could not read the COFF header at 0x%08X" % pe)
    nsec = struct.unpack_from("<H", hdr, 6)[0]
    optsz = struct.unpack_from("<H", hdr, 20)[0]
    sectab = pe + 24 + optsz
    for i in range(nsec):
        raw = read(sectab + 40 * i, 40)
        if raw is None:
            break
        name = raw[:8].rstrip(b"\0" if isinstance(raw, bytes) else "\0")
        if isinstance(name, bytes):
            name = name.decode("latin1")
        vsz, va = struct.unpack_from("<II", raw, 8)
        chars = struct.unpack_from("<I", raw, 36)[0]
        if name == ".text" or (chars & 0x20000000):  # IMAGE_SCN_MEM_EXECUTE
            return base + va, vsz
    raise RuntimeError("no executable section in image at 0x%08X" % base)


# ---------------------------------------------------------------------------
# reading / writing
# ---------------------------------------------------------------------------

def readable(addr, size=1):
    return _target.readable(addr, size)


def read(addr, size):
    return _target.read(addr, size)


def write(addr, data):
    return _target.write(addr, data)


def _reader(fmt, size):
    def fn(addr, default=None):
        raw = read(addr, size)
        if raw is None:
            return default
        return struct.unpack("<" + fmt, raw)[0]
    return fn


def _writer(fmt):
    def fn(addr, value):
        return write(addr, struct.pack("<" + fmt, value))
    return fn


read_u8 = _reader("B", 1)
read_i32 = _reader("i", 4)
read_u32 = _reader("I", 4)
read_f32 = _reader("f", 4)
read_f64 = _reader("d", 8)
write_u8 = _writer("B")
write_i32 = _writer("i")
write_u32 = _writer("I")
write_f32 = _writer("f")


def read_ptr(addr):
    """32-bit pointer read. The client is PE32, so pointers are 4 bytes."""
    return read_u32(addr, 0)


def chain(base, offsets):
    """Walk a pointer chain, bailing out on the first unreadable link."""
    addr = base
    for off in offsets[:-1]:
        addr = read_ptr(addr + off)
        if not addr:
            return 0
    return addr + offsets[-1]


def read_vec3(addr):
    raw = read(addr, 12)
    if raw is None:
        return None
    return struct.unpack("<fff", raw)


def write_vec3(addr, xyz):
    return write(addr, struct.pack("<fff", xyz[0], xyz[1], xyz[2]))


# ---------------------------------------------------------------------------
# AOB pattern scanning
# ---------------------------------------------------------------------------

def parse_pattern(pattern):
    """'8B 0D ?? ?? ?? ?? 85 C9' -> (bytes, mask). '?' and '??' are wildcards."""
    out, mask = [], []
    for tok in pattern.split():
        if tok in ("?", "??"):
            out.append(0)
            mask.append(False)
        else:
            out.append(int(tok, 16))
            mask.append(True)
    if not out:
        raise ValueError("empty pattern")
    return out, mask


def _byte_at(body, index):
    """Byte value at an index, on either Python 2 str or Python 3 bytes."""
    value = body[index]
    return value if isinstance(value, int) else ord(value)


def scan(pattern, start=None, size=None, limit=8, chunk=0x100000):
    """Find up to `limit` matches of an AOB pattern in the image's .text.

    Read in chunks rather than one slab: a remote read of 9 MB in a single
    ReadProcessMemory is fine, but any page that has been unmapped in the
    meantime fails the whole call, where a chunked read only loses that chunk.
    Chunks overlap by the pattern length so a match spanning a boundary is
    still found.
    """
    if not AVAILABLE:
        return []
    base = module_base()
    if start is None:
        start, size = text_section(base)

    pat, mask = parse_pattern(pattern)
    n = len(pat)
    first = 0
    for i, m in enumerate(mask):
        if m:
            first = i
            break
    anchor = bytes(bytearray([pat[first]]))

    hits = []
    offset = 0
    while offset < size:
        length = min(chunk, size - offset)
        body = read(start + offset, length)
        if body is None:
            offset += length
            continue
        if not isinstance(body, bytes):
            body = bytes(body)
        pos, end = 0, len(body) - n
        while pos <= end:
            idx = body.find(anchor, pos + first)
            if idx < 0 or idx - first > end:
                break
            s = idx - first
            ok = True
            for i in range(n):
                if mask[i] and _byte_at(body, s + i) != pat[i]:
                    ok = False
                    break
            if ok:
                hit = start + offset + s
                if hit not in hits:
                    hits.append(hit)
                if len(hits) >= limit:
                    return hits
            pos = s + 1
        # Overlap so a match straddling the boundary is not lost.
        offset += max(1, length - n)
    return hits


def scan_one(pattern, name=""):
    """Resolve a pattern that must be unique.

    A pattern matching several sites is a failure, not "take the first".
    Picking arbitrarily among candidates is how a trainer ends up patching an
    unrelated function.
    """
    hits = scan(pattern, limit=4)
    if not hits:
        log.warn("signature %r not found" % (name or pattern))
        return 0
    if len(hits) > 1:
        log.warn("signature %r is ambiguous (%d matches: %s)"
                 % (name or pattern, len(hits),
                    ", ".join("0x%08X" % h for h in hits)))
        return 0
    return hits[0]


def rel_target(addr, opcode_len=1):
    """Resolve the destination of a rel32 call/jmp at `addr`."""
    disp = read_i32(addr + opcode_len)
    if disp is None:
        return 0
    return addr + opcode_len + 4 + disp
