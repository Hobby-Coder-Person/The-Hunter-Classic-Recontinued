"""theHunter Classic trainer - entry point.

Loading
-------
The engine's CPythonManager imports `gui_manager` at startup and calls
`GuiManager.update(dt, time, mouse_position, mouse_input, key_input)` once a
frame. The trainer wraps that method: our work runs first, then the original
is called with the arguments it was given.

Wrapping rather than replacing matters. The return value of update() is the
dict the engine renders from, so it is passed through untouched; a loader that
swallowed it would blank the HUD.

Everything the trainer does per frame is inside a try/except that disables the
offending feature rather than letting an exception escape into the engine's
GUI update.
"""

from __future__ import absolute_import

import os
import sys
import time

_DIR = os.path.dirname(os.path.abspath(__file__))
if _DIR not in sys.path:
    sys.path.insert(0, _DIR)

import capture
import config
import engine
import feature
import hotkeys
import log
import menu as menu_mod
import patch
import sigs

VERSION = "1.0.0"

_installed = False
_original_update = None
_menu = menu_mod.Menu()
_keys = hotkeys.Hotkeys()
_last_time = None
_attached = False
_banner_until = 0.0
_seen_keys = set()


class Context(object):
    """What a feature's tick gets: frame delta, key state, focus."""

    __slots__ = ("dt", "keys", "focused", "manager")

    def __init__(self, dt, keys, focused, manager):
        self.dt = dt
        self.keys = keys
        self.focused = focused
        self.manager = manager


def _load_features():
    """Import and register the feature modules.

    Imported here rather than at module scope so a broken feature module is a
    logged failure with the rest of the trainer still working, instead of an
    ImportError that takes the whole load down.
    """
    classes = []
    # Each module is imported on its own: one that fails to import should cost
    # its own features, not every feature after it in the list.
    for module_name, names in (
            ("fly", ("Fly",)),
            ("aim", ("Aimbot", "NoSway", "InstantAim")),
            ("weapon", ("InfiniteMagazine", "NoReload", "RapidFire")),
            ("movement", ("FastMovement", "Silent")),
    ):
        try:
            module = __import__("features." + module_name, globals(), locals(),
                                list(names))
        except Exception:
            log.exception("could not import features.%s" % module_name)
            continue
        for name in names:
            cls = getattr(module, name, None)
            if cls is None:
                log.warn("features.%s has no %s" % (module_name, name))
                continue
            classes.append(cls)

    for cls in classes:
        try:
            feature.register(cls())
        except Exception:
            log.exception("could not construct feature %s" % cls.__name__)


def install():
    """Wrap GuiManager.update.

    Safe to call twice, and safe across a reload of gui_manager. That second
    case is real: the module reloads its own imports at the top, and if the
    engine ever re-imports it the class is redefined with a pristine update()
    while this module's state still says "installed". So the check is whether
    the *live* method is our wrapper, not whether we once installed one.
    """
    global _installed, _original_update, _attached

    import gui_manager

    if _installed and getattr(gui_manager.GuiManager.update,
                              "_trainer_wrapper", False):
        return True

    if not _installed:
        log.info("theHunter trainer %s loading" % VERSION)
        # In-process we read the engine's key array, so bindings resolve to
        # engine key indices.
        hotkeys.set_backend(hotkeys.ENGINE)
        config.load()
        engine.probe()
        sigs.load()
        sigs.resolve_all()
        _load_features()
    else:
        # gui_manager was reloaded out from under us: the menu we attached
        # belonged to the old manager instance and is gone with it.
        log.info("gui_manager was reloaded - reattaching")
        _attached = False

    if capture.enabled():
        capture.install(gui_manager)

    _original_update = gui_manager.GuiManager.update

    def update(self, dt, frame_time, mouse_position, mouse_input, key_input):
        try:
            _tick(self, dt, key_input)
        except Exception:
            log.exception("trainer tick")
        return _original_update(self, dt, frame_time, mouse_position,
                                mouse_input, key_input)

    update._trainer_wrapper = True
    gui_manager.GuiManager.update = update
    _installed = True

    import mem
    if not mem.AVAILABLE:
        log.warn("memory features are unavailable: %s" % mem.UNAVAILABLE_REASON)
        log.warn("engine-command features (fly, stances, HUD) still work; "
                 "the rest need the external helper")

    # Log each feature's verdict, not just the count. Last run reported
    # "0 available" when Fly should have qualified through the engine command
    # channel, and a bare total gives nothing to diagnose that with.
    for f in feature.all_features():
        try:
            ok = f.available
        except Exception:
            log.exception("availability check for %s" % f.name)
            continue
        log.info("  feature %-26s %s%s"
                 % (f.name, "available" if ok else "unavailable",
                    "" if ok else "  (%s)" % f.unavailable_reason))
    log.info("engine channel: sendEvent=%s runEvent=%s setEnableFPSController=%s"
             % (engine.has("sendEvent"), engine.has("runEvent"),
                engine.has("setEnableFPSController")))

    available = sum(1 for f in feature.all_features() if f.available)
    log.info("trainer ready: %d features, %d available, menu on %s+%s"
             % (len(feature.all_features()), available,
                config.get("keys", "menu_chord_a", "UP"),
                config.get("keys", "menu_chord_b", "DOWN")))
    return True


def uninstall():
    """Put the engine back exactly as it was and undo every patch."""
    global _installed, _original_update, _attached
    if not _installed:
        return
    try:
        feature.shutdown_all()
    finally:
        patch.restore_all()
    try:
        import gui_manager
        if _original_update is not None:
            gui_manager.GuiManager.update = _original_update
    except Exception:
        log.exception("uninstall: restoring GuiManager.update")
    _menu.detach()
    _attached = False
    _original_update = None
    _installed = False
    log.info("trainer unloaded")


def _tick(manager, dt, key_input):
    global _last_time, _attached, _banner_until

    # The engine's dt is authoritative, but guard against the zero/huge values
    # a loading screen produces - fly would teleport on a 3-second frame.
    now = time.time()
    if dt is None or dt <= 0.0 or dt > 0.25:
        dt = (now - _last_time) if _last_time else 0.016
        dt = max(0.001, min(dt, 0.1))
    _last_time = now

    if not _attached:
        _attached = _menu.attach(manager)
        if not _attached:
            return
        # Dump the tree automatically rather than only from the menu action:
        # if the menu is not rendering, the action that would diagnose it is
        # exactly the one nobody can reach.
        if capture.enabled():
            try:
                capture.dump_tree(manager)
            except Exception:
                log.exception("capture: automatic tree dump")
        _show_banner()

    # The engine's key_input is already scoped to the game window, so there is
    # no focus test to do in-process.
    focused = hotkeys.foreground_is_game()
    _keys.poll_engine(key_input)

    _note_keys()

    if _keys.chord(config.key("menu_chord_a"), config.key("menu_chord_b")):
        # A deliberate open cancels the startup banner's auto-hide.
        _banner_until = 0.0
        _menu.show(not _menu.visible)
    elif _menu.visible:
        # Only route the arrows to the menu while it is open, so navigation
        # keys are not stolen from the game the rest of the time.
        _menu.handle_input(_keys)

    fly_key = config.key("fly")
    if fly_key is not None and _keys.pressed(fly_key):
        fly = feature.find("Fly (noclip)")
        if fly is not None:
            fly.toggle()

    if _banner_until and now >= _banner_until:
        _end_banner()

    ctx = Context(dt, _keys, focused, manager)
    for feat in feature.all_features():
        feat.tick(ctx)

    _menu.refresh()


def _show_banner():
    """Open the menu for a few seconds on load.

    Proves the render path without needing a keypress. If this appears, the
    GUI schema is right and only the chord is in question; if it does not,
    the problem is rendering and nothing to do with input.
    """
    global _banner_until
    if not config.get("ui", "show_on_start", True):
        return
    seconds = float(config.get("ui", "show_on_start_seconds", 8.0))
    _menu.show(True)
    _banner_until = time.time() + seconds
    log.info("menu: shown on start for %.0fs (open/close with %s+%s)"
             % (seconds, config.get("keys", "menu_chord_a", "UP"),
                config.get("keys", "menu_chord_b", "DOWN")))


def _end_banner():
    global _banner_until
    _banner_until = 0.0
    if _menu.visible:
        _menu.show(False)


def _note_keys():
    """Log the first time each engine key is seen.

    The engine hands Python seven keys; whether they actually arrive while
    the game has focus is a separate question from whether the menu draws,
    and this answers it once per key instead of every frame.
    """
    import hotkeys as hk
    for name, idx in sorted(hk.ENGINE_KEYS.items(), key=lambda kv: kv[1]):
        if idx in _seen_keys:
            continue
        if _keys.down(idx):
            _seen_keys.add(idx)
            log.info("input: engine key %s (index %d) received" % (name, idx))


def panic():
    """Turn everything off and restore every patch, in one keypress.

    Worth having as its own binding: if a feature starts misbehaving the
    player should not have to navigate a menu that may be part of the problem.
    """
    log.warn("panic: disabling all features")
    for feat in feature.all_features():
        try:
            feat.set(False)
        except Exception:
            log.exception("panic: %s" % feat.name)
    patch.restore_all()
    _menu.show(False)
    engine.notify("all features off")
