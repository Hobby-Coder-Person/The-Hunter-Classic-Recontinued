"""External trainer helper.

Runs beside the game on a normal Python and does what the client's trimmed
interpreter cannot: read and write the game's memory, and see the whole
keyboard.

    python helper.py                 attach and run
    python helper.py --list          show candidate processes
    python helper.py --pid 1234      attach to a specific one
    python helper.py --status        resolve signatures and report, then exit

Nothing is injected. The helper opens a handle with OpenProcess and uses
ReadProcessMemory / WriteProcessMemory from outside, so no module is loaded
into the client and the `suspicious_dll` field it reports stays honest.

Relationship to the in-game part
--------------------------------
They are independent and can run together. The in-game trainer owns the
engine-command features (free-fly, stances, HUD) because those need to be
inside; the helper owns everything that needs memory. Both share the same
feature, signature and patch code - `mem.attach()` is the only difference.

What it cannot do yet
---------------------
Most features need struct offsets that are not in `signatures.json` (they are
not recoverable from the binary - see tools/find_signatures.py). Those report
as unavailable here exactly as they do in game. The two verified code
signatures - weapon sway and movement noise - work now, because a patch needs
only an address.
"""

from __future__ import print_function

import argparse
import os
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "py"))
sys.path.insert(0, os.path.join(HERE, "py", "trainer"))

import config          # noqa: E402
import feature         # noqa: E402
import hotkeys         # noqa: E402
import log             # noqa: E402
import mem             # noqa: E402
import patch           # noqa: E402
import process         # noqa: E402
import sigs            # noqa: E402

POLL_HZ = 60.0


class Context(object):
    """What a feature's tick gets. Same shape the in-game trainer passes."""

    __slots__ = ("dt", "keys", "focused", "manager")

    def __init__(self, dt, keys, focused):
        self.dt = dt
        self.keys = keys
        self.focused = focused
        self.manager = None


def load_features():
    from features import aim, fly, movement, weapon

    classes = [
        aim.Aimbot, aim.NoSway, aim.InstantAim,
        weapon.InfiniteMagazine, weapon.NoReload, weapon.RapidFire,
        movement.FastMovement, movement.Silent,
    ]
    # fly is deliberately left out: out here the engine-command route is
    # unreachable (no `hunter` module), and the manual route would need the
    # position offsets. The in-game trainer does fly properly.
    for cls in classes:
        try:
            feature.register(cls())
        except Exception:
            log.exception("could not construct %s" % cls.__name__)


def pick_process(pid=None):
    if pid:
        return process.Process(pid)
    found = process.find_processes()
    if not found:
        raise SystemExit("theHunter.exe is not running - start the game first")
    if len(found) > 1:
        print("More than one theHunter.exe is running:")
        for p, name in found:
            print("   pid %d  %s" % (p, name))
        raise SystemExit("pass --pid to choose one")
    return process.Process(found[0][0])


def default_keys():
    """Helper-side bindings. The in-game seven-key limit does not apply here,
    so these are the ones the trainer originally wanted."""
    return {
        "menu": "INSERT",
        "panic": "F12",
        "aimbot_hold": "RBUTTON",
        "toggle_1": "F1", "toggle_2": "F2", "toggle_3": "F3",
        "toggle_4": "F4", "toggle_5": "F5", "toggle_6": "F6",
        "toggle_7": "F7", "toggle_8": "F8",
    }


def print_status(feats, verbose=False):
    print("")
    print("  %-28s %-10s %s" % ("feature", "state", "note"))
    print("  " + "-" * 74)
    for i, f in enumerate(feats):
        note = "" if f.available else f.unavailable_reason
        print("  %-28s %-10s %s" % ("F%d %s" % (i + 1, f.name),
                                    f.status(), note[:40]))
    print("")


def run(proc, args):
    mem.attach(proc)
    hotkeys.set_backend(hotkeys.KEYBOARD)

    config.load()
    # Make sure the helper's own bindings exist without clobbering anything
    # the user set.
    keys = config.get("keys")
    for name, value in default_keys().items():
        keys.setdefault(name, value)

    sigs.load()
    resolved = sigs.resolve_all()
    load_features()
    feats = feature.all_features()

    print("attached to pid %d, image 0x%08X" % (proc.pid, proc.base))
    print("signatures: %d resolved, %d awaiting offsets"
          % (len(resolved), len(sigs.report()) - len(resolved)))
    print_status(feats)
    if args.status:
        for line in sigs.report():
            print("   " + line)
        return 0

    print("F1..F%d toggle, F12 all off, Ctrl-C to quit." % min(len(feats), 8))
    print("Keys only register while theHunter has focus.")

    keyboard = hotkeys.Hotkeys()
    watch = [hotkeys.code(n) for n in
             ["panic"] + ["toggle_%d" % (i + 1) for i in range(8)]
             + ["aimbot_hold"]]
    watch = [k for k in watch if k is not None]

    period = 1.0 / POLL_HZ
    last = time.time()
    dirty = False
    try:
        while True:
            now = time.time()
            dt = now - last
            if dt < period:
                time.sleep(period - dt)
                now = time.time()
                dt = now - last
            last = now

            if not proc.alive:
                print("\ngame exited - restoring and stopping")
                break

            focused = hotkeys.foreground_is_game_window(proc.pid)
            keyboard.poll_keyboard(watch)

            if focused:
                if keyboard.pressed(hotkeys.code("panic")):
                    for f in feats:
                        f.set(False)
                    patch.restore_all()
                    dirty = True
                for i in range(min(len(feats), 8)):
                    if keyboard.pressed(hotkeys.code("toggle_%d" % (i + 1))):
                        feats[i].toggle()
                        dirty = True

            ctx = Context(min(dt, 0.1), keyboard, focused)
            for f in feats:
                f.tick(ctx)

            if dirty:
                print_status(feats)
                dirty = False
    except KeyboardInterrupt:
        print("\nstopping")
    finally:
        # Leaving patched bytes in a live process is the one unforgivable
        # failure mode here, so this runs on every exit path.
        for f in feats:
            try:
                f.set(False)
            except Exception:
                log.exception("shutdown: %s" % f.name)
        patch.restore_all()
        print("all patches restored (%d still active)" % patch.active_count())
    return 0


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--pid", type=int)
    parser.add_argument("--list", action="store_true")
    parser.add_argument("--status", action="store_true")
    args = parser.parse_args(argv)

    if not mem.AVAILABLE:
        print("error: this Python has no ctypes - the helper needs a normal "
              "interpreter, not the game's", file=sys.stderr)
        return 2

    if args.list:
        found = process.find_processes()
        if not found:
            print("theHunter.exe is not running")
            return 1
        for pid, name in found:
            print("pid %d  %s" % (pid, name))
        return 0

    proc = pick_process(args.pid)
    try:
        return run(proc, args)
    finally:
        proc.close()


if __name__ == "__main__":
    sys.exit(main())
