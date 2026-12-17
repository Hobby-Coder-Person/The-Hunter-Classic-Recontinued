"""Signature registry.

Features that touch engine code declare the signatures they need here. Each
signature is an AOB pattern plus what to do with the match; resolution happens
once at load and the result is cached.

Why this file carries patterns rather than addresses
----------------------------------------------------
Hardcoded addresses are wrong the moment the client is patched, and there is
no way to tell a stale address from a good one at runtime - it just points at
something else and the trainer corrupts it. A pattern either matches or it
does not, and `mem.scan_one` refuses ambiguous matches, so a signature that no
longer fits the build reports itself as missing instead of firing blind.

Filling these in
----------------
Patterns marked `pattern: null` in signatures.json are the ones that have to
be found against a running client - they are code sites, and the honest way to
get them is to observe the build in front of you rather than copy a constant
from somewhere else. `tools/find_signatures.py` does that pass and writes the
results back into signatures.json. Features whose signatures are unresolved
report as unavailable in the menu rather than silently doing nothing.

Signatures that do NOT need this pass are the ones anchored to strings the
binary still carries (the client kept its class and command names), which is
why the engine-command features work out of the box.
"""

import json
import os

import log
import mem

_DIR = os.path.dirname(os.path.abspath(__file__))
_PATH = os.path.join(_DIR, "signatures.json")

_resolved = {}
_defs = {}


def _default_defs():
    """Signature definitions shipped with the trainer.

    `pattern` is the AOB to find. `deref` says what the match address means:
      "site"   - the address of the matched bytes themselves (patch target)
      "rel32"  - a call/jmp at the match; resolve to its destination
      "abs32"  - read a 4-byte absolute address at match+offset (a global)
    `nop` records how many bytes at the site form whole instructions, for
    features that disable code rather than read it.
    """
    return {
        # ---- verified against the 2020012301 client -------------------------
        # Located by pattern, patched with the function's own return encoding.
        # signatures.json carries the patterns; these entries exist so the
        # names resolve even if that file is deleted.
        "player.wobble_fn": {
            "kind": "function", "pattern": None, "payload": None,
            "note": "CPlayer::SetWobbleByWeaponSkill - weapon sway",
        },
        "player.vegetation_sound_fn": {
            "kind": "function", "pattern": None, "payload": None,
            "note": "CPlayerSounds::UpdateVegetationSounds - movement noise",
        },
        "player.noise_scale": {
            "kind": "offset", "value": None,
            "note": "player noise multiplier within CPlayer",
        },
        "animal.stride": {
            "kind": "offset", "value": None,
            "note": "bytes between entries in the animal array",
        },
        "animal.count": {
            "kind": "offset", "value": None,
            "note": "live count, relative to animal.list",
        },
        "animal.position": {
            "kind": "offset", "value": None,
            "note": "float[3] world position within an animal entry",
        },

        # ---- resolved from retained strings; no live scan needed -----------
        "str.freefly_camera": {
            "kind": "string", "value": "__freefly_camera",
            "note": "engine free-fly camera object name",
        },
        "str.normal_camera": {
            "kind": "string", "value": "__normal_camera",
            "note": "engine first-person camera object name",
        },
        "str.freefly_toggle": {
            "kind": "string", "value": "cam.freefly.toggle",
            "note": "engine command that swaps between the two cameras",
        },
        "str.toggle_spectating": {
            "kind": "string", "value": "__toggle_spectating",
        },

        # ---- code sites: need a pass against the running client ------------
        "player.local": {
            "kind": "abs32", "pattern": None, "offset": 0,
            "note": "global holding the local CPlayer pointer",
        },
        "player.position": {
            "kind": "offset", "value": None,
            "note": "float[3] world position within CPlayer",
        },
        "player.velocity": {
            "kind": "offset", "value": None,
            "note": "float[3] velocity within CPlayer",
        },
        "player.view_angles": {
            "kind": "offset", "value": None,
            "note": "pitch/yaw within CPlayer, radians",
        },
        "player.move_speed": {
            "kind": "offset", "value": None,
            "note": "movement speed scalar within CPlayer",
        },
        "weapon.current": {
            "kind": "abs32", "pattern": None, "offset": 0,
            "note": "global holding the equipped CWeapon pointer",
        },
        "weapon.mag_count": {
            "kind": "offset", "value": None,
            "note": "rounds in magazine within CWeapon",
        },
        "weapon.fire_delay_write": {
            "kind": "site", "pattern": None, "nop": 0,
            "note": "instruction that resets the shot cooldown",
        },
        "weapon.reload_trigger": {
            "kind": "site", "pattern": None, "nop": 0,
            "note": "instruction that starts the reload state",
        },
        "weapon.ammo_decrement": {
            "kind": "site", "pattern": None, "nop": 0,
            "note": "instruction that subtracts a round on fire",
        },
        "aim.transition_write": {
            "kind": "site", "pattern": None, "nop": 0,
            "note": "instruction that advances the ADS transition timer",
        },
        "camera.view_matrix": {
            "kind": "abs32", "pattern": None, "offset": 0,
            "note": "world-to-screen matrix, 16 floats, row major",
        },
        "animal.list": {
            "kind": "abs32", "pattern": None, "offset": 0,
            "note": "CCreatureManager animal array base",
        },
    }


def load():
    """Read signatures.json, creating it from the defaults on first run."""
    global _defs
    _defs = _default_defs()
    if os.path.isfile(_PATH):
        try:
            with open(_PATH, "r") as fh:
                stored = json.load(fh)
            for name, entry in stored.items():
                if name in _defs:
                    _defs[name].update(entry)
                else:
                    _defs[name] = entry
            log.info("signatures: loaded %d definitions" % len(_defs))
        except (IOError, ValueError):
            log.exception("signatures: could not read %s" % _PATH)
    else:
        save()
    return _defs


def save():
    try:
        with open(_PATH, "w") as fh:
            json.dump(_defs, fh, indent=2, sort_keys=True)
    except (IOError, OSError):
        log.exception("signatures: could not write %s" % _PATH)


def resolve_all():
    """Resolve every definition that can be resolved. Safe to call twice."""
    _resolved.clear()
    for name, d in sorted(_defs.items()):
        # signatures.json carries a "_README" array for the humans; keys that
        # are not definitions are not failures.
        if name.startswith("_") or not isinstance(d, dict):
            continue
        try:
            value = _resolve_one(name, d)
        except Exception:
            log.exception("signature %s" % name)
            value = 0
        if value:
            _resolved[name] = value
    log.info("signatures: %d/%d resolved" % (len(_resolved), len(_defs)))
    return _resolved


def _resolve_one(name, d):
    kind = d.get("kind")

    # Nothing pattern-based can resolve without memory access. Reporting that
    # once at load is useful; reporting it per signature is noise that buries
    # the real errors.
    if kind in ("function", "site", "rel32", "abs32", "string") and not mem.AVAILABLE:
        return 0

    if kind == "function":
        # Located exactly like a site; the difference is what gets written
        # there, which payload_for() supplies.
        pattern = d.get("pattern")
        return mem.scan_one(pattern, name) if pattern else 0

    if kind == "string":
        # Anchored on a literal the build still carries - these hold up across
        # patches in a way code patterns do not.
        base, size = mem.text_section(mem.module_base())
        hits = mem.scan(" ".join("%02X" % ord(c) for c in d["value"]),
                        limit=2)
        return hits[0] if hits else 0

    if kind == "offset":
        v = d.get("value")
        return int(v) if v is not None else 0

    pattern = d.get("pattern")
    if not pattern:
        return 0

    site = mem.scan_one(pattern, name)
    if not site:
        return 0

    if kind == "site":
        return site
    if kind == "rel32":
        return mem.rel_target(site + d.get("offset", 0), d.get("opcode_len", 1))
    if kind == "abs32":
        return mem.read_u32(site + d.get("offset", 0), 0)

    log.warn("signature %s: unknown kind %r" % (name, kind))
    return 0


def get(name, default=0):
    return _resolved.get(name, default)


def payload_for(name):
    """Bytes to write at a 'function' signature to make it return.

    Read from the definition rather than constructed here on purpose: the
    correct encoding depends on the function's calling convention, and
    find_signatures.py --skip takes it from the function's own epilogue. A
    trainer that assumed 0xC3 would corrupt the stack of every __stdcall it
    touched.
    """
    d = _defs.get(name) or {}
    raw = d.get("payload")
    if not raw:
        return None
    try:
        # bytes(bytearray(...)) is the one spelling that yields the right type
        # on both interpreters: str on Python 2, bytes on Python 3. The helper
        # runs on 3, the in-game trainer on 2, and mem.write compares what it
        # gets against what it read back.
        return bytes(bytearray(int(tok, 16) for tok in raw.split()))
    except ValueError:
        log.warn("signature %s: malformed payload %r" % (name, raw))
        return None


def have(*names):
    """True when every named signature resolved. Features call this to decide
    whether to offer themselves at all."""
    return all(_resolved.get(n) for n in names)


def missing(*names):
    return [n for n in names if not _resolved.get(n)]


def report():
    """Lines describing what resolved, for the menu's status page."""
    out = []
    for name in sorted(_defs):
        addr = _resolved.get(name)
        out.append("%-26s %s" % (name, "0x%08X" % addr if addr else "unresolved"))
    return out
