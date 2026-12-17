"""Install / remove the trainer in the game's Python tree.

The engine hosts CPython 2.7 and imports `gui_manager` at startup, so the
trainer installs by copying its package into `game\\py\\trainer\\` and adding a
guarded import to the end of `gui_manager.py`.

Reversibility is the whole design. `gui_manager.py` is backed up to
`gui_manager.py.orig` on first install (never overwritten afterwards) and
`--uninstall` restores those exact bytes, so uninstalling puts the game back
to what Steam shipped rather than to a re-edited approximation. That is the
same rule the toolkit's Unlocker uses for the connect snapshot.

Run with the same Python you have on PATH - this script is 2/3 compatible and
does not need the game's interpreter.

    python install.py                 install into the default game directory
    python install.py --game <dir>    install into a specific one
    python install.py --status        report what is currently installed
    python install.py --uninstall     restore the game's own files
"""

from __future__ import print_function

import argparse
import io
import os
import shutil
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
SOURCE = os.path.join(HERE, "py", "trainer")

# The guarded block appended to gui_manager.py. Delimited so it can be found
# and removed again without guessing at line numbers.
BEGIN = "# --- theHunter trainer (offline-tool) - begin ---"
END = "# --- theHunter trainer (offline-tool) - end ---"

BLOCK = '''

{begin}
# Added by offline-tool/trainer/install.py. Remove with:
#     python install.py --uninstall
# The import is guarded: if the trainer is missing or raises, the engine's GUI
# still comes up, because a mod menu is never worth a game that will not start.
try:
    import trainer
    trainer.install()
except Exception:
    try:
        import traceback
        hunter.printerr("trainer failed to load:\\n" + traceback.format_exc())
    except Exception:
        pass
{end}
'''.format(begin=BEGIN, end=END)


def default_game_dir():
    """game\\ sits beside offline-tool\\ in a normal checkout."""
    guess = os.path.abspath(os.path.join(HERE, "..", "..", "game"))
    return guess


def fail(message):
    print("error: " + message, file=sys.stderr)
    return 1


def read(path):
    with io.open(path, encoding="utf-8", errors="replace") as fh:
        return fh.read()


def write(path, text):
    with io.open(path, "w", encoding="utf-8", newline="\n") as fh:
        fh.write(text)


def locate(game_dir):
    """Validate the game directory and return the paths we care about."""
    py_dir = os.path.join(game_dir, "py")
    manager = os.path.join(py_dir, "gui_manager.py")
    if not os.path.isdir(py_dir):
        raise IOError("no py\\ directory in %s - is this the game folder?"
                      % game_dir)
    if not os.path.isfile(manager):
        raise IOError("no gui_manager.py in %s" % py_dir)
    return py_dir, manager


def status(game_dir):
    try:
        py_dir, manager = locate(game_dir)
    except IOError as exc:
        return fail(str(exc))

    target = os.path.join(py_dir, "trainer")
    backup = manager + ".orig"
    body = read(manager)

    print("game directory : %s" % game_dir)
    print("trainer package: %s" % ("installed at " + target
                                   if os.path.isdir(target) else "not installed"))
    print("gui_manager.py : %s" % ("hooked" if BEGIN in body else "clean"))
    print("pristine backup: %s" % ("present" if os.path.isfile(backup)
                                   else "none"))
    log = os.path.join(target, "trainer.log")
    if os.path.isfile(log):
        print("last log       : %s (%d bytes)" % (log, os.path.getsize(log)))
    return 0


def install(game_dir):
    try:
        py_dir, manager = locate(game_dir)
    except IOError as exc:
        return fail(str(exc))
    if not os.path.isdir(SOURCE):
        return fail("trainer source not found at %s" % SOURCE)

    target = os.path.join(py_dir, "trainer")

    # Keep the user's settings across a reinstall - config.json and
    # signatures.json are theirs, and signatures in particular may represent
    # a scanning session they do not want to repeat.
    keep = {}
    for name in ("config.json", "signatures.json"):
        path = os.path.join(target, name)
        if os.path.isfile(path):
            keep[name] = read(path)

    if os.path.isdir(target):
        shutil.rmtree(target)
    # Runtime artefacts never ship. trainer.log and config.json are generated
    # where the package runs, and a copy of either from a development tree is
    # actively misleading - a log full of another machine's paths is the first
    # thing someone reads when the trainer misbehaves.
    shutil.copytree(SOURCE, target,
                    ignore=shutil.ignore_patterns(
                        "__pycache__", "*.pyc", "*.pyo",
                        "trainer.log", "config.json", "gui_capture"))

    # Stale bytecode from a previous install would shadow updated sources.
    # Both flavours: the game's Python 2.7 writes foo.pyc beside foo.py, while
    # a __pycache__ directory can arrive from running the tools on Python 3.
    for root, dirs, files in os.walk(target, topdown=True):
        if "__pycache__" in dirs:
            shutil.rmtree(os.path.join(root, "__pycache__"))
            dirs.remove("__pycache__")
        for name in files:
            if name.endswith(".pyc"):
                os.remove(os.path.join(root, name))

    for name, body in keep.items():
        write(os.path.join(target, name), body)
        print("kept existing %s" % name)

    print("copied trainer package to %s" % target)

    backup = manager + ".orig"
    if not os.path.isfile(backup):
        shutil.copy2(manager, backup)
        print("backed up gui_manager.py to %s" % os.path.basename(backup))

    body = read(manager)
    if BEGIN in body:
        print("gui_manager.py already hooked")
    else:
        write(manager, body.rstrip("\n") + "\n" + BLOCK)
        print("hooked gui_manager.py")

    print("")
    print("Done. In game, press UP+DOWN together to open the menu.")
    print("")
    print("Only seven keys reach Python from the engine (arrows, enter,")
    print("escape, space), so the menu toggle is a chord and fly is a menu")
    print("entry rather than F3. The client has no ctypes, so memory-backed")
    print("features (aimbot, speed, magazine ammo, rapid fire) are not")
    print("available in-process and show as n/a.")
    print("")
    print("If the menu does not appear, read %s"
          % os.path.join(target, "trainer.log"))
    return 0


def uninstall(game_dir):
    try:
        py_dir, manager = locate(game_dir)
    except IOError as exc:
        return fail(str(exc))

    backup = manager + ".orig"
    if os.path.isfile(backup):
        shutil.copy2(backup, manager)
        os.remove(backup)
        print("restored gui_manager.py from the pristine backup")
    else:
        # No backup: strip the block we added rather than leaving it behind.
        body = read(manager)
        if BEGIN in body and END in body:
            head = body.split(BEGIN)[0].rstrip("\n") + "\n"
            tail = body.split(END, 1)[1]
            write(manager, head + tail.lstrip("\n"))
            print("removed the trainer block from gui_manager.py")
        else:
            print("gui_manager.py was not hooked")

    target = os.path.join(py_dir, "trainer")
    if os.path.isdir(target):
        # Leave the user's settings and log behind; they cost nothing and a
        # reinstall should not lose a signature scan.
        for name in os.listdir(target):
            if name in ("config.json", "signatures.json", "trainer.log"):
                continue
            path = os.path.join(target, name)
            shutil.rmtree(path) if os.path.isdir(path) else os.remove(path)
        print("removed the trainer package (settings and log kept in %s)"
              % target)
    else:
        print("trainer package was not installed")
    return 0


def main(argv=None):
    parser = argparse.ArgumentParser(
        description="Install or remove the theHunter Classic trainer.")
    parser.add_argument("--game", default=default_game_dir(),
                        help="the game directory (the one containing py\\)")
    parser.add_argument("--uninstall", action="store_true",
                        help="restore the game's own files")
    parser.add_argument("--status", action="store_true",
                        help="report what is currently installed")
    args = parser.parse_args(argv)

    game_dir = os.path.abspath(args.game)
    if args.status:
        return status(game_dir)
    if args.uninstall:
        return uninstall(game_dir)
    return install(game_dir)


if __name__ == "__main__":
    sys.exit(main())
