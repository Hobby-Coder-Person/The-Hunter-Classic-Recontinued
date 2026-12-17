"""Capture the engine's own GUI definitions.

Why this exists
---------------
The menu did not render, and the reason is that `hunter.createGuiWindow` is
fed a dict the native side validates against a schema Python never documents.
The client's asserts name fields the Python layer does not read at all:

    PyGui::GuiWindow::SubSetProperties - Invalid 'horiz_align'
    PyGui::GuiText::SubSetProperties   - Invalid 'horizontal_text_align'
    PyGui::GuiText::SubSetProperties   - Invalid 'vertical_text_align'

`gui_window.py` never touches `horizontal_text_align`, so a dict that
satisfies the Python constructor can still be rejected natively - which is
exactly what a window that exists in `_guis` but draws nothing looks like.

Rather than guess the rest of that schema, this captures the real thing. The
engine calls `GuiManager.createGui(gui_name, json_str)` with the authentic
JSON for every interface it loads; wrapping that method writes each one to
disk. One run of the game yields a complete, authoritative set of examples -
every window class, every property, with real values.

It also dumps the live window tree, which answers the other open question:
whether a window created outside the engine's own `createGui` flow is attached
to anything that renders, or is an orphan no draw call ever reaches.

Capture is off unless `capture_gui` is set in config.json, because it writes a
file per interface and there is no reason to pay that every session.
"""

import json
import os

import log

_DIR = os.path.dirname(os.path.abspath(__file__))
OUT_DIR = os.path.join(_DIR, "gui_capture")

_installed = False
_original_create_gui = None
_seen = set()


def enabled():
    import config
    return bool(config.get("ui", "capture_gui", False))


def install(gui_manager):
    """Wrap GuiManager.createGui so every definition is written out."""
    global _installed, _original_create_gui
    if _installed:
        return True

    try:
        if not os.path.isdir(OUT_DIR):
            os.makedirs(OUT_DIR)
    except OSError:
        log.exception("capture: could not create %s" % OUT_DIR)
        return False

    _original_create_gui = getattr(gui_manager.GuiManager, "createGui", None)
    if _original_create_gui is None:
        log.warn("capture: GuiManager has no createGui on this build; "
                 "GUI definitions will not be captured")
        return False

    def createGui(self, gui_name, json_str):
        try:
            _save(gui_name, json_str)
        except Exception:
            log.exception("capture: saving %s" % gui_name)
        # The engine's own call must happen regardless - a capture that broke
        # GUI loading would take the game's interface with it.
        return _original_create_gui(self, gui_name, json_str)

    createGui._trainer_wrapper = True
    gui_manager.GuiManager.createGui = createGui
    _installed = True
    log.info("capture: GUI definitions -> %s" % OUT_DIR)
    return True


def uninstall(gui_manager):
    global _installed, _original_create_gui
    if not _installed:
        return
    if _original_create_gui is not None:
        gui_manager.GuiManager.createGui = _original_create_gui
    _original_create_gui = None
    _installed = False


def _safe_name(gui_name):
    out = []
    for ch in str(gui_name):
        out.append(ch if (ch.isalnum() or ch in "._-") else "_")
    return "".join(out)[:120] or "unnamed"


def _save(gui_name, json_str):
    if gui_name in _seen:
        return
    _seen.add(gui_name)
    path = os.path.join(OUT_DIR, _safe_name(gui_name) + ".json")
    try:
        # Re-serialise so the file is readable, but keep the raw text if it
        # will not parse - a definition we cannot parse is the interesting one.
        try:
            pretty = json.dumps(json.loads(json_str), indent=2, sort_keys=True)
        except (ValueError, TypeError):
            pretty = json_str
        fh = open(path, "w")
        try:
            fh.write(pretty)
        finally:
            fh.close()
        log.info("capture: %s (%d bytes)" % (gui_name, len(json_str)))
    except (IOError, OSError):
        log.exception("capture: writing %s" % path)


def dump_tree(manager):
    """Write the live window tree, with every property of every node.

    The point is to see a *working* window's attributes as the engine built
    them, next to the trainer's own, and compare.
    """
    path = os.path.join(OUT_DIR, "_live_tree.txt")
    try:
        if not os.path.isdir(OUT_DIR):
            os.makedirs(OUT_DIR)
        fh = open(path, "w")
    except (IOError, OSError):
        log.exception("capture: writing %s" % path)
        return

    def describe(window, depth):
        pad = "  " * depth
        try:
            fh.write("%s%s  class=%s guid=%s visible=%s enabled=%s "
                     "pos=%s size=%s\n"
                     % (pad, window.full_name, type(window).__name__,
                        window.guid, window.getVisible()
                        if hasattr(window, "getVisible") else "?",
                        window.getEnabled(),
                        window.getPosition().getAsArray(),
                        window.size.getAsArray()))
        except Exception as exc:
            fh.write("%s<%r>\n" % (pad, exc))
        for attr in sorted(vars(window)):
            if attr in ("_children", "_parent", "_script"):
                continue
            try:
                fh.write("%s    %s = %r\n" % (pad, attr, getattr(window, attr)))
            except Exception:
                pass
        for child in getattr(window, "_children", []):
            describe(child, depth + 1)

    try:
        fh.write("live GUI tree: %d root window(s)\n\n" % len(manager._guis))
        for name in sorted(manager._guis):
            fh.write("=== %s ===\n" % name)
            describe(manager._guis[name], 1)
            fh.write("\n")
        log.info("capture: live tree -> %s" % path)
    except Exception:
        log.exception("capture: dumping tree")
    finally:
        fh.close()
