"""Finding and opening theHunter.exe from another process.

Only used by the external helper. The in-game trainer never imports this -
it has no ctypes to import it with.

Everything here goes through Toolhelp32 rather than psutil or WMI, so the
helper has no dependencies beyond a stock Python.

Nothing is injected. The helper opens a handle and uses
ReadProcessMemory/WriteProcessMemory from outside; no module is loaded into
the client, so the `suspicious_dll` field the client reports to the backend
stays honest.
"""

import ctypes
import ctypes.wintypes as wt

import log

k32 = ctypes.windll.kernel32

TH32CS_SNAPPROCESS = 0x00000002
TH32CS_SNAPMODULE = 0x00000008
TH32CS_SNAPMODULE32 = 0x00000010
INVALID_HANDLE_VALUE = ctypes.c_void_p(-1).value

PROCESS_QUERY_INFORMATION = 0x0400
PROCESS_VM_READ = 0x0010
PROCESS_VM_WRITE = 0x0020
PROCESS_VM_OPERATION = 0x0008
ACCESS = (PROCESS_QUERY_INFORMATION | PROCESS_VM_READ |
          PROCESS_VM_WRITE | PROCESS_VM_OPERATION)

MAX_PATH = 260


class PROCESSENTRY32(ctypes.Structure):
    _fields_ = [("dwSize", wt.DWORD),
                ("cntUsage", wt.DWORD),
                ("th32ProcessID", wt.DWORD),
                ("th32DefaultHeapID", ctypes.POINTER(ctypes.c_ulong)),
                ("th32ModuleID", wt.DWORD),
                ("cntThreads", wt.DWORD),
                ("th32ParentProcessID", wt.DWORD),
                ("pcPriClassBase", ctypes.c_long),
                ("dwFlags", wt.DWORD),
                ("szExeFile", ctypes.c_char * MAX_PATH)]


class MODULEENTRY32(ctypes.Structure):
    _fields_ = [("dwSize", wt.DWORD),
                ("th32ModuleID", wt.DWORD),
                ("th32ProcessID", wt.DWORD),
                ("GlblcntUsage", wt.DWORD),
                ("ProccntUsage", wt.DWORD),
                ("modBaseAddr", ctypes.POINTER(ctypes.c_byte)),
                ("modBaseSize", wt.DWORD),
                ("hModule", wt.HMODULE),
                ("szModule", ctypes.c_char * 256),
                ("szExePath", ctypes.c_char * MAX_PATH)]


k32.CreateToolhelp32Snapshot.restype = wt.HANDLE
k32.OpenProcess.restype = wt.HANDLE
k32.OpenProcess.argtypes = [wt.DWORD, wt.BOOL, wt.DWORD]


def _decode(raw):
    if isinstance(raw, bytes):
        return raw.split(b"\0")[0].decode("latin1")
    return str(raw).split("\0")[0]


def find_processes(exe_name="theHunter.exe"):
    """Every pid whose image name matches, newest first.

    Returns a list rather than one pid: two clients can be running (a live
    session and an offline one), and picking silently would attach to the
    wrong game.
    """
    snapshot = k32.CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0)
    if snapshot == INVALID_HANDLE_VALUE:
        raise OSError("CreateToolhelp32Snapshot failed (%d)"
                      % k32.GetLastError())
    found = []
    try:
        entry = PROCESSENTRY32()
        entry.dwSize = ctypes.sizeof(PROCESSENTRY32)
        if not k32.Process32First(snapshot, ctypes.byref(entry)):
            return found
        while True:
            name = _decode(entry.szExeFile)
            if name.lower() == exe_name.lower():
                found.append((entry.th32ProcessID, name))
            if not k32.Process32Next(snapshot, ctypes.byref(entry)):
                break
    finally:
        k32.CloseHandle(snapshot)
    return found


def modules(pid):
    """name -> (base, size) for the modules loaded in a process.

    TH32CS_SNAPMODULE32 is included because the client is a 32-bit image and
    the helper may well be running on 64-bit Python; without it the snapshot
    of a WOW64 process comes back empty.
    """
    flags = TH32CS_SNAPMODULE | TH32CS_SNAPMODULE32
    snapshot = k32.CreateToolhelp32Snapshot(flags, pid)
    if snapshot == INVALID_HANDLE_VALUE:
        raise OSError("module snapshot failed for pid %d (%d) - if the helper "
                      "is 64-bit and the game 32-bit this usually means the "
                      "process exited" % (pid, k32.GetLastError()))
    out = {}
    try:
        entry = MODULEENTRY32()
        entry.dwSize = ctypes.sizeof(MODULEENTRY32)
        if not k32.Module32First(snapshot, ctypes.byref(entry)):
            return out
        while True:
            name = _decode(entry.szModule)
            base = ctypes.cast(entry.modBaseAddr, ctypes.c_void_p).value or 0
            out[name.lower()] = (base, entry.modBaseSize)
            if not k32.Module32Next(snapshot, ctypes.byref(entry)):
                break
    finally:
        k32.CloseHandle(snapshot)
    return out


class Process(object):
    """An open handle to the game, with the module map it was opened with."""

    def __init__(self, pid, image="theHunter.exe"):
        self.pid = pid
        self.image = image
        self.handle = k32.OpenProcess(ACCESS, False, pid)
        if not self.handle:
            err = k32.GetLastError()
            hint = ""
            if err == 5:
                hint = (" - access denied; run the helper as the same user as "
                        "the game, or as administrator")
            raise OSError("OpenProcess(%d) failed (%d)%s" % (pid, err, hint))
        self.modules = modules(pid)
        self.base, self.size = self.modules.get(image.lower(), (0, 0))
        if not self.base:
            self.close()
            raise OSError("pid %d has no %s module" % (pid, image))
        log.info("attached to pid %d, image at 0x%08X (%d bytes)"
                 % (pid, self.base, self.size))

    @property
    def alive(self):
        if not self.handle:
            return False
        code = wt.DWORD(0)
        if not k32.GetExitCodeProcess(self.handle, ctypes.byref(code)):
            return False
        return code.value == 259     # STILL_ACTIVE

    def close(self):
        if self.handle:
            k32.CloseHandle(self.handle)
            self.handle = None

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        self.close()
