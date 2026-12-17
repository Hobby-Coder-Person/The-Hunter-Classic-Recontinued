"""Trainer configuration.

Key bindings, tunables and which features come up enabled. Written back
whenever the menu changes something, so a session's settings survive a
restart.

Defaults are deliberately conservative: nothing is on at load. A trainer that
starts with aimbot live because that was the last session's state is a
surprise, and a surprise inside a hunting sim is a ruined stalk.
"""

import json
import os

import log

_DIR = os.path.dirname(os.path.abspath(__file__))
_PATH = os.path.join(_DIR, "config.json")

DEFAULTS = {
    # Only the seven keys the engine passes Python are bindable in-game:
    # UP, DOWN, LEFT, RIGHT, ENTER, ESCAPE, SPACE. Anything else is ignored
    # with a warning, because there is no ctypes in the client to read the
    # rest of the keyboard with. See hotkeys.py.
    "keys": {
        # The menu toggle is a chord: no single one of the seven is free
        # enough to own, and arrows are unbound in the default controls.
        "menu_chord_a": "UP",
        "menu_chord_b": "DOWN",

        "menu_up": "UP",
        "menu_down": "DOWN",
        "menu_activate": "ENTER",
        "menu_toggle": "RIGHT",
        "menu_toggle_alt": "LEFT",
        "menu_close": "ESCAPE",

        # Fly is toggled from the menu. F3 needs the external helper.
        "fly": "",

        "aimbot_hold": "",
        "panic": "",
    },

    "fly": {
        "speed": 18.0,
        "fast_multiplier": 4.0,
        "slow_multiplier": 0.25,
        "use_engine_camera": True,
        "restore_position_on_exit": False,
    },

    "aimbot": {
        "mode": "hold",
        "fov_degrees": 12.0,
        "max_distance": 350.0,
        "smoothing": 0.35,
        "target_bone": "Body",
        "require_line_of_sight": True,
        "visible_only": True,
    },

    "weapon": {
        "infinite_magazine": False,
        "no_reload": False,
        "rapid_fire": False,
        "fire_delay_scale": 0.15,
        "no_sway": False,
        "instant_aim": False,
    },

    "movement": {
        "speed_multiplier": 3.0,
    },

    "ui": {
        "log_level": "INFO",
        "show_status_line": True,
        # Writes the engine's own GUI definitions to py/trainer/gui_capture/
        # on the next run. On by default because the native schema for
        # createGuiWindow is not documented anywhere else; turn it off once
        # the capture exists.
        "capture_gui": True,
        # Show the menu briefly when it attaches. This is the only way to
        # tell "the menu does not render" apart from "the open chord never
        # fired" without being in the room - it proves the render path on
        # its own, before any key is pressed.
        "show_on_start": True,
        "show_on_start_seconds": 8.0,
    },
}


_data = {}


def _merge(base, override):
    """Deep-merge stored values over defaults so a config written by an older
    trainer still gets this version's new keys."""
    out = dict(base)
    for k, v in override.items():
        if isinstance(v, dict) and isinstance(out.get(k), dict):
            out[k] = _merge(out[k], v)
        else:
            out[k] = v
    return out


def load():
    global _data
    _data = dict(DEFAULTS)
    if os.path.isfile(_PATH):
        try:
            with open(_PATH, "r") as fh:
                _data = _merge(DEFAULTS, json.load(fh))
            log.info("config: loaded %s" % _PATH)
        except (IOError, ValueError):
            log.exception("config: could not read %s, using defaults" % _PATH)
            _data = dict(DEFAULTS)
    else:
        save()
    lvl = str(_data.get("ui", {}).get("log_level", "INFO")).upper()
    log.level = {"DEBUG": log.DEBUG, "INFO": log.INFO,
                 "WARN": log.WARN, "ERROR": log.ERROR}.get(lvl, log.INFO)
    return _data


def save():
    try:
        with open(_PATH, "w") as fh:
            json.dump(_data, fh, indent=2, sort_keys=True)
    except (IOError, OSError):
        log.exception("config: could not write %s" % _PATH)


def get(section, key=None, default=None):
    sect = _data.get(section, {})
    if key is None:
        return sect
    return sect.get(key, default)


def set(section, key, value):
    _data.setdefault(section, {})[key] = value
    save()


def key(name):
    """Key id for a named binding, or None when this backend cannot see it."""
    import hotkeys
    return hotkeys.code(_data.get("keys", {}).get(name))


def all_keys():
    """Every bound key id, for an external helper's per-frame poll.

    Unused in-game: the engine hands over all seven keys at once, so there is
    nothing to select.
    """
    import hotkeys
    out = []
    for name in _data.get("keys", {}).values():
        k = hotkeys.code(name)
        if k is not None:
            out.append(k)
    return sorted(set(out))
