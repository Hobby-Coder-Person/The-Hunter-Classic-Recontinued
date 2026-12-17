"""Reversible byte patches.

Every feature that changes code does it through a Patch, which keeps the
original bytes so toggling off restores them exactly. Nothing writes to .text
directly.

The rule this enforces: a patch is applied at most once and restored to the
bytes that were actually there, not to bytes we assumed were there. If two
features ever touch the same site, the second one refuses rather than saving
the first one's patched bytes as "original".
"""

import log
import mem

_applied = {}       # address -> Patch that currently owns it


class Patch(object):
    def __init__(self, name, addr, payload):
        self.name = name
        self.addr = addr
        self.payload = payload
        self.original = None

    @property
    def active(self):
        return self.original is not None

    def apply(self):
        if self.active:
            return True
        if not self.addr:
            log.warn("patch %s: no address resolved" % self.name)
            return False
        owner = _applied.get(self.addr)
        if owner is not None and owner is not self:
            log.warn("patch %s: 0x%08X already patched by %s"
                     % (self.name, self.addr, owner.name))
            return False
        original = mem.read(self.addr, len(self.payload))
        if original is None:
            log.warn("patch %s: 0x%08X not readable" % (self.name, self.addr))
            return False
        if not mem.write(self.addr, self.payload):
            log.warn("patch %s: write to 0x%08X failed" % (self.name, self.addr))
            return False
        self.original = original
        _applied[self.addr] = self
        log.debug("patch %s applied at 0x%08X" % (self.name, self.addr))
        return True

    def restore(self):
        if not self.active:
            return True
        if not mem.write(self.addr, self.original):
            log.error("patch %s: restore of 0x%08X FAILED" % (self.name, self.addr))
            return False
        self.original = None
        _applied.pop(self.addr, None)
        log.debug("patch %s restored at 0x%08X" % (self.name, self.addr))
        return True

    def set(self, on):
        return self.apply() if on else self.restore()


def nop(name, addr, length):
    """Replace `length` bytes with 0x90.

    Only safe on a whole instruction (or run of them) - the caller is
    responsible for the length matching real instruction boundaries, which is
    why signatures record the instruction length alongside the pattern.
    """
    # bytes(bytearray(...)) so this is str on Python 2 and bytes on Python 3,
    # matching whatever mem.read hands back on the same interpreter.
    return Patch(name, addr, bytes(bytearray([0x90] * length)))


def skip_function(name):
    """Patch a 'function' signature so the function returns immediately.

    Both halves come from the signature: where to write, and what to write.
    Returns None when either is missing, so the caller reports the feature
    unavailable instead of writing a guessed opcode into live code.
    """
    import sigs
    addr = sigs.get(name)
    payload = sigs.payload_for(name)
    if not addr or not payload:
        log.warn("skip_function %s: %s" % (
            name, "no address" if not addr else "no payload"))
        return None
    return Patch(name, addr, payload)


def restore_all():
    """Put every patched site back. Called on unload and on reload, so a
    second load never sees its own patches as pristine originals."""
    for p in list(_applied.values()):
        p.restore()


def active_count():
    return len(_applied)
