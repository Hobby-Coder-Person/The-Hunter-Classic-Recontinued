"""Trainer logging.

Goes to two places: the engine's own log via hunter.printstr (so trainer lines
land in debug.log next to the engine's, in order), and a plain file next to the
trainer so a crash that takes the engine log with it still leaves a trail.
"""

import os
import sys
import time
import traceback

try:
    import hunter
except ImportError:      # running under the offline signature tool, not the game
    hunter = None

_LEVEL_NAMES = ("DEBUG", "INFO", "WARN", "ERROR")
DEBUG, INFO, WARN, ERROR = range(4)

level = INFO
_path = os.path.join(os.path.dirname(os.path.abspath(__file__)), "trainer.log")
_fh = None


def _file():
    global _fh
    if _fh is None:
        try:
            _fh = open(_path, "a")
        except (IOError, OSError):
            _fh = False          # remember the failure; do not retry every line
    return _fh or None


def _emit(lvl, msg):
    if lvl < level:
        return
    line = "[trainer %s] %s" % (_LEVEL_NAMES[lvl], msg)
    if hunter is not None:
        try:
            hunter.printstr(line)
        except Exception:
            pass
    fh = _file()
    if fh is not None:
        try:
            fh.write("%s %s\n" % (time.strftime("%H:%M:%S"), line))
            fh.flush()
        except (IOError, OSError):
            pass


def debug(msg):
    _emit(DEBUG, msg)


def info(msg):
    _emit(INFO, msg)


def warn(msg):
    _emit(WARN, msg)


def error(msg):
    _emit(ERROR, msg)


def exception(context):
    """Log a traceback without letting it escape.

    Everything the trainer runs is called from the engine's frame loop. An
    exception that propagates out of there takes the game's GUI update with
    it, so every entry point funnels through here instead.
    """
    error("%s: %s" % (context, sys.exc_info()[1]))
    for line in traceback.format_exc().splitlines():
        error("    " + line)
