"""Reproduce the game's Python environment and check the trainer still loads.

This exists because the trainer shipped broken: it imported `ctypes`, which
the client's trimmed CPython 2.7 does not have, and the resulting ImportError
took the whole package down before it could log anything. A syntax check could
not catch that, and neither could importing it on a normal Python - where
ctypes obviously works.

So the harness makes a normal interpreter look like the game's:

  * `ctypes` (and `ctypes.wintypes`) are blocked at import
  * `hunter` is stubbed with the native functions the client registers
  * `gui_manager` is stubbed with just enough GuiManager to be wrapped

Then it imports the trainer, installs it, and drives a few frames - including
opening the menu with the chord - asserting nothing raises and that the
features report the availability they should.

    python test_load.py            simulate the game (no ctypes)
    python test_load.py --ctypes   allow ctypes, as an external helper would
"""

import argparse
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
PKG = os.path.abspath(os.path.join(HERE, "..", "py"))


class BlockCtypes(object):
    """Import hook that makes `import ctypes` fail the way the client does."""

    BLOCKED = ("ctypes", "ctypes.wintypes", "_ctypes")

    def find_module(self, name, path=None):
        return self if name in self.BLOCKED else None

    def load_module(self, name):
        raise ImportError("No module named _ctypes")

    # Python 3 import protocol
    def find_spec(self, name, path=None, target=None):
        if name in self.BLOCKED:
            raise ImportError("No module named _ctypes")
        return None


class HunterStub(object):
    """The native `hunter` module, as far as the trainer uses it."""

    def __init__(self):
        self.lines = []
        self.events = []
        self.windows = []
        self.cursor = None
        self.fps_controller = None

    def printstr(self, s):
        self.lines.append(s)

    def printerr(self, s):
        self.lines.append("ERR " + s)

    def sendEvent(self, name):
        self.events.append(name)

    def runEvent(self, name):
        self.events.append(name)

    def createGuiWindow(self, parent, data):
        self.windows.append((parent, data.get("name")))

    def setEnableCursor(self, on):
        self.cursor = on

    def setEnableFPSController(self, on):
        self.fps_controller = on

    def getLocalizedString(self, s):
        return s

    def isWidescreen(self):
        return True


class FakeWindow(object):
    """Stand-in for GuiWindow, with the methods menu.py touches."""

    def __init__(self, data, parent=None):
        self.name = data["name"]
        self.full_name = data.get("full_name", data["name"])
        self.guid = 0
        self.visible = data.get("visible", True)
        self.enabled = data.get("enabled", True)
        self.text = data.get("text", "")
        self.children = []

    def setVisible(self, v):
        self.visible = v

    def setEnabled(self, v):
        self.enabled = v

    def setText(self, t):
        self.text = t

    def setTextColor(self, c):
        pass

    def setInterfaceName(self, n):
        pass

    def addChild(self, c):
        self.children.append(c)

    def getWindowByFullName(self, name):
        if self.full_name == name:
            return self
        for c in self.children:
            found = c.getWindowByFullName(name)
            if found is not None:
                return found
        return None


class FakeGuiManager(object):
    def __init__(self):
        self._guis = {}
        self.created = []

    def update(self, dt, t, mouse_position, mouse_input, key_input):
        return {"original": True}

    def createGui(self, gui_name, json_str):
        # Mirrors the real signature so the capture wrapper is exercised.
        self.created.append((gui_name, json_str))

    def _createGuiWindowHierarchy(self, data, parent):
        if parent is not None:
            data["full_name"] = parent.name + "." + data["name"]
        else:
            data["full_name"] = data["name"]
        window = FakeWindow(data, parent)
        for child in data.get("children", []):
            window.addChild(self._createGuiWindowHierarchy(child, window))
        return window

    def getWindowByFullName(self, name):
        for w in self._guis.values():
            found = w.getWindowByFullName(name)
            if found is not None:
                return found
        return None


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--ctypes", action="store_true",
                        help="allow ctypes (simulates the external helper)")
    args = parser.parse_args(argv)

    if not args.ctypes:
        for name in list(sys.modules):
            if name == "ctypes" or name.startswith("ctypes."):
                del sys.modules[name]
        sys.meta_path.insert(0, BlockCtypes())

    hunter = HunterStub()
    sys.modules["hunter"] = hunter

    # The menu uses the engine's vector module for colours. It is stubbed
    # rather than imported from the game: those files are Python 2 and mix
    # tabs with spaces, which Python 2 accepts and Python 3 rejects outright
    # (TabError), so the real module cannot be loaded by this harness.
    if True:
        vector = type(sys)("vector")

        class _ColorRGBA(object):
            def __init__(self, r=255.0, g=255.0, b=255.0, a=255.0):
                self.r, self.g, self.b, self.a = r, g, b, a

            def setFromArray(self, values):
                self.r, self.g, self.b, self.a = list(values)[:4]

            def getAsArray(self):
                return [self.r, self.g, self.b, self.a]

        vector.ColorRGBA = _ColorRGBA
        sys.modules["vector"] = vector

    gui_manager_module = type(sys)("gui_manager")
    gui_manager_module.GuiManager = FakeGuiManager
    sys.modules["gui_manager"] = gui_manager_module

    sys.path.insert(0, PKG)
    sys.path.insert(0, os.path.join(PKG, "trainer"))

    failures = []

    def check(label, ok, detail=""):
        print("  [%s] %s%s" % ("ok" if ok else "FAIL", label,
                               ("  - " + detail) if detail else ""))
        if not ok:
            failures.append(label)

    print("environment: ctypes %s\n"
          % ("allowed" if args.ctypes else "blocked (as in the game)"))

    # Keep the harness's own log out of the source tree; a stale log there
    # gets read later as if the game had written it.
    import tempfile
    os.environ.setdefault("TRAINER_TEST_TMP", tempfile.mkdtemp(prefix="trainer-test-"))

    try:
        import log as trainer_log
        trainer_log._path = os.path.join(os.environ["TRAINER_TEST_TMP"],
                                         "trainer.log")
    except Exception:
        pass

    try:
        import trainer
    except Exception as exc:
        check("import trainer", False, repr(exc))
        import traceback
        traceback.print_exc()
        return 1
    check("import trainer", True)

    import mem
    check("mem reports availability correctly",
          mem.AVAILABLE == bool(args.ctypes),
          "AVAILABLE=%s" % mem.AVAILABLE)

    try:
        trainer.install()
    except Exception as exc:
        check("install()", False, repr(exc))
        import traceback
        traceback.print_exc()
        return 1
    check("install()", True)

    check("GuiManager.update was wrapped",
          getattr(FakeGuiManager.update, "_trainer_wrapper", False))
    check("GuiManager.createGui was wrapped",
          getattr(FakeGuiManager.createGui, "_trainer_wrapper", False))

    # A captured definition must reach disk and the engine's own call must
    # still happen.
    manager_probe = FakeGuiManager()
    manager_probe.createGui("probe.gui_json", '{"class": "window"}')
    check("createGui passes through to the engine",
          manager_probe.created == [("probe.gui_json", '{"class": "window"}')])

    import feature
    feats = feature.all_features()
    check("features registered", len(feats) == 9, "%d registered" % len(feats))

    manager = FakeGuiManager()
    keys = [False] * 7

    # The startup banner is a separate behaviour; turn it off so the chord
    # path is tested on its own, then exercise the banner explicitly below.
    import config as trainer_config
    trainer_config._data["ui"]["show_on_start"] = False

    # A few quiet frames.
    for _ in range(3):
        manager.update(0.016, 0.0, (0, 0), [False] * 3, keys)
    check("menu attached", "trainer_menu" in manager._guis)

    import menu as menu_mod
    the_menu = trainer._menu
    check("menu starts hidden", not the_menu.visible)

    # UP+DOWN chord opens it.
    keys[0] = keys[1] = True
    manager.update(0.016, 0.0, (0, 0), [False] * 3, keys)
    check("chord opens the menu", the_menu.visible)

    keys[0] = keys[1] = False
    manager.update(0.016, 0.0, (0, 0), [False] * 3, keys)
    check("menu stays open after release", the_menu.visible)

    # Navigate and toggle whatever is selected.
    keys[1] = True
    manager.update(0.016, 0.0, (0, 0), [False] * 3, keys)
    keys[1] = False
    keys[4] = True
    manager.update(0.016, 0.0, (0, 0), [False] * 3, keys)
    keys[4] = False
    manager.update(0.016, 0.0, (0, 0), [False] * 3, keys)
    check("navigate and activate without raising", True)

    result = manager.update(0.016, 0.0, (0, 0), [False] * 3, keys)
    check("original update return value preserved",
          result == {"original": True}, repr(result))

    fly = feature.find("Fly (noclip)")
    check("fly is available (engine command channel)", fly.available)

    aimbot = feature.find("Aimbot (animals)")
    if args.ctypes:
        check("aimbot needs signatures", not aimbot.available,
              aimbot.unavailable_reason)
    else:
        check("aimbot blames ctypes, not signatures",
              "ctypes" in aimbot.unavailable_reason,
              aimbot.unavailable_reason)

    # Banner: opens on demand and auto-hides once its window expires.
    the_menu.show(False)
    trainer_config._data["ui"]["show_on_start"] = True
    trainer_config._data["ui"]["show_on_start_seconds"] = 0.0
    trainer._show_banner()
    check("banner opens the menu", the_menu.visible)
    manager.update(0.016, 0.0, (0, 0), [False] * 3, keys)
    check("banner auto-hides when it expires", not the_menu.visible)

    # Every text node the menu built must carry the keys the native side
    # validates - this is what was missing when nothing rendered.
    import menu as menu_module
    node = menu_module._text("probe", (0.0, 0.0), (10.0, 10.0), text="x")
    required = ("class", "name", "script", "children", "color", "enabled",
                "event", "horiz_align", "vert_align", "position", "size",
                "visible", "font", "text", "text_color", "text_horiz_align",
                "text_vert_align", "leading", "tracking", "parents_to_resize")
    missing_keys = [k for k in required if k not in node]
    check("text node carries every required key", not missing_keys,
          ",".join(missing_keys))
    frame = menu_module._frame("probe", (0.0, 0.0), (10.0, 10.0))
    check("frame node carries a texture", "texture" in frame)
    check("no invented keys remain",
          "horizontal_text_align" not in node and "font_path" not in node)

    trainer.panic()
    check("panic() without raising", True)

    trainer.uninstall()
    check("uninstall restores update",
          not getattr(FakeGuiManager.update, "_trainer_wrapper", False))

    print("\n%d check(s) failed" % len(failures) if failures
          else "\nall checks passed")
    if hunter.events:
        print("engine commands sent: %s" % ", ".join(sorted(set(hunter.events))))
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
