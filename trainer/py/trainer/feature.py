"""Feature base class and registry.

A feature is a named toggle with an optional per-frame tick. The base class
carries the parts every feature needs to get right:

  * availability - a feature whose signatures did not resolve says so instead
    of pretending to work. This is the whole reason the menu distinguishes
    "off" from "unavailable".
  * failure containment - tick() runs inside the engine's GUI update. An
    exception escaping there would take the game's interface down, so a
    feature that throws is disabled and logged rather than retried 60 times a
    second.
  * clean teardown - disabling restores whatever was changed.
"""

import log
import patch
import sigs

_registry = []


class Feature(object):
    #: menu label
    name = "unnamed"
    #: one-line description shown under the menu
    help = ""
    #: signature names this feature cannot run without
    requires = ()
    #: set False for features that have no per-frame work
    ticks = True

    def __init__(self):
        self._enabled = False
        self._broken = False
        self._patches = []

    # -- availability -------------------------------------------------------

    @property
    def available(self):
        """False when a required signature did not resolve, or the feature
        disabled itself after throwing."""
        if self._broken:
            return False
        return sigs.have(*self.requires) if self.requires else True

    @property
    def unavailable_reason(self):
        if self._broken:
            return "disabled after an error - see trainer.log"
        missing = sigs.missing(*self.requires) if self.requires else []
        if not missing:
            return ""
        # Distinguish "this build cannot do it at all" from "not found yet".
        # Without ctypes no signature can ever resolve in-process, so saying
        # "needs signatures" would send someone off to scan for something the
        # interpreter could never use.
        import mem
        if not mem.AVAILABLE:
            return ("needs memory access, which the game's Python cannot do "
                    "(no ctypes) - external helper required")
        return "needs signatures: %s" % ", ".join(missing)

    @property
    def enabled(self):
        return self._enabled and self.available

    # -- lifecycle ----------------------------------------------------------

    def track(self, p):
        """Register a Patch so teardown restores it without the feature
        having to remember."""
        self._patches.append(p)
        return p

    def set(self, on):
        on = bool(on)
        if on and not self.available:
            log.warn("%s: %s" % (self.name, self.unavailable_reason))
            return False
        if on == self._enabled:
            return True
        try:
            if on:
                self.on_enable()
            else:
                self.on_disable()
                for p in self._patches:
                    p.restore()
        except Exception:
            log.exception("%s: toggle failed" % self.name)
            self._broken = True
            self._enabled = False
            return False
        self._enabled = on
        log.info("%s: %s" % (self.name, "on" if on else "off"))
        return True

    def toggle(self):
        return self.set(not self._enabled)

    def tick(self, ctx):
        """Per-frame work. Wrapped so one bad frame cannot kill the GUI."""
        if not self._enabled or self._broken or not self.ticks:
            return
        try:
            self.on_tick(ctx)
        except Exception:
            log.exception("%s: tick failed, disabling" % self.name)
            self._broken = True
            try:
                self.on_disable()
                for p in self._patches:
                    p.restore()
            except Exception:
                pass
            self._enabled = False

    def shutdown(self):
        if self._enabled:
            self.set(False)
        for p in self._patches:
            p.restore()

    # -- overridden by features --------------------------------------------

    def on_enable(self):
        pass

    def on_disable(self):
        pass

    def on_tick(self, ctx):
        pass

    def status(self):
        """Short right-hand column in the menu."""
        if not self.available:
            return "n/a"
        return "ON" if self._enabled else "off"


def register(feature):
    _registry.append(feature)
    return feature


def all_features():
    return list(_registry)


def find(name):
    for f in _registry:
        if f.name == name:
            return f
    return None


def shutdown_all():
    for f in _registry:
        try:
            f.shutdown()
        except Exception:
            log.exception("%s: shutdown" % f.name)
    patch.restore_all()
