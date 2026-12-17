"""The on-screen mod menu.

Built from the engine's own GUI objects: `GuiManager._createGuiWindowHierarchy`
turns a dict into GuiWindow/GuiText/GuiFrame instances and registers each one
natively through `hunter.createGuiWindow`, and dropping the root into the
manager's `_guis` map is enough for its update loop to render and refresh it
every frame, the same way it handles the HUD.

The schema below is not invented - it is copied from the client's own
definitions, captured by wrapping `GuiManager.createGui` (see capture.py).
That mattered: the first version of this menu built dicts that satisfied
`gui_window.py` and were then rejected by the native side, which reads keys
Python never touches. A window in `_guis` that draws nothing looks identical
to a window that was never created.

What the native side requires, per class:

    window  children class color enabled event horiz_align name position
            script size vert_align visible          (+ optional depth)
    frame   ... the same, plus texture
    text    ... the same, plus font leading parents_to_resize text
            text_color text_horiz_align text_vert_align tracking

The two that actually sank it were `font` - text with no font has nothing to
rasterise with - and `texture` on the frame. Note also that the key is
`text_horiz_align`, not the `horizontal_text_align` that appears in the
engine's assert strings; that is the internal name, not the JSON one.

Only three fonts exist in the client: roboto_14 (used by nearly everything),
roboto_18, and digital_rangefinder. Only one frame texture: gui_frame.dds.
Values are floats, as they are in every captured definition.
"""

import config
import engine
import feature
import log

# Layout, in GUI-space pixels. Origin is top-left because the root is
# left_align/top_align, so position is used unmodified.
_X, _Y = 48.0, 64.0
_W = 470.0
_ROW_H = 19.0
_PAD = 14.0
_STATUS_W = 120.0

_FONT = "roboto_14"
_FRAME_TEXTURE = "gui_frame.dds"
# Highest depth the client itself uses is 10 (modal messages), so the menu
# sits with them rather than under the HUD.
_DEPTH = 10

_COL_TITLE = [255.0, 255.0, 255.0, 255.0]
_COL_ROW = [205.0, 205.0, 205.0, 255.0]
_COL_SEL = [255.0, 214.0, 102.0, 255.0]
_COL_ON = [140.0, 224.0, 140.0, 255.0]
_COL_NA = [125.0, 125.0, 125.0, 255.0]
_COL_HELP = [170.0, 170.0, 170.0, 255.0]
_COL_PANEL = [255.0, 255.0, 255.0, 235.0]
# In this engine's C++ GUI renderer, a window's color.a multiplies the opacity
# of its entire subtree and a text node's color.a multiplies text_color.a
# (every native .gui_json uses [255, 255, 255, 255]). Using alpha 0.0 here
# made the menu 100% transparent/invisible.
_COL_OPAQUE = [255.0, 255.0, 255.0, 255.0]


def _base(name, cls, position, size, color, script=""):
    """The keys every class shares, in the types the client uses."""
    return {
        "class": cls,
        "name": name,
        "script": script,
        "children": [],
        "color": [float(c) for c in color],
        "enabled": True,
        "event": "",
        "horiz_align": "left_align",
        "vert_align": "top_align",
        "position": [float(position[0]), float(position[1])],
        "size": [float(size[0]), float(size[1])],
        "visible": True,
    }


def _window(name, position, size, color=None, depth=None):
    data = _base(name, "window", position, size, color or _COL_OPAQUE)
    if depth is not None:
        data["depth"] = depth
    return data


def _frame(name, position, size, color=None):
    data = _base(name, "frame", position, size, color or _COL_PANEL)
    data["texture"] = _FRAME_TEXTURE
    return data


def _text(name, position, size, text="", color=None, align="left_align"):
    data = _base(name, "text", position, size, _COL_OPAQUE)
    data["font"] = _FONT
    data["text"] = text
    data["text_color"] = [float(c) for c in (color or _COL_ROW)]
    data["text_horiz_align"] = align
    data["text_vert_align"] = "center_align"
    data["leading"] = 0.0
    data["tracking"] = 0.0
    # 0 so a long label never resizes the panel around it.
    data["parents_to_resize"] = 0
    return data


class Row(object):
    """A selectable line. `kind` decides what Enter/Left/Right do."""

    def __init__(self, kind, label, feat=None, action=None, help_text=""):
        self.kind = kind          # "feature" | "action" | "header"
        self.label = label
        self.feature = feat
        self.action = action
        self.help = help_text
        self.label_node = None
        self.status_node = None

    @property
    def selectable(self):
        return self.kind != "header"

    def label_text(self, selected):
        if self.kind == "header":
            return self.label
        return ("> " if selected else "  ") + self.label

    def status_text(self):
        if self.kind == "feature":
            return self.feature.status()
        return ""

    def color(self, selected):
        if self.kind == "header":
            return _COL_TITLE
        if selected:
            return _COL_SEL
        if self.kind == "feature":
            if not self.feature.available:
                return _COL_NA
            if self.feature.enabled:
                return _COL_ON
        return _COL_ROW


class Menu(object):
    def __init__(self):
        self.visible = False
        self.rows = []
        self._index = 0
        self._root = None
        self._manager = None
        self._status = None
        self._built = False

    # -- construction -------------------------------------------------------

    def build_rows(self):
        rows = [Row("header", "theHunter trainer")]
        for feat in feature.all_features():
            rows.append(Row("feature", feat.name, feat=feat,
                            help_text=feat.help))
        rows.append(Row("header", "Diagnostics"))
        rows.append(Row("action", "Print signature report",
                        action=self._action_signature_report,
                        help_text="Writes resolved addresses to trainer.log."))
        rows.append(Row("action", "Dump GUI tree",
                        action=self._action_dump_tree,
                        help_text="Writes the live window tree to gui_capture/."))
        rows.append(Row("action", "Reload configuration",
                        action=self._action_reload_config,
                        help_text="Re-reads config.json without restarting."))
        rows.append(Row("action", "Disable everything",
                        action=self._action_panic,
                        help_text="Turns every feature off, restores all patches."))
        self.rows = rows
        self._index = self._first_selectable()

    def attach(self, manager):
        """Create the GUI tree inside the engine's GuiManager."""
        if self._built:
            return True
        self._manager = manager
        self.build_rows()

        height = _PAD * 2.0 + _ROW_H * (len(self.rows) + 2)
        root = _window("trainer_menu", (_X, _Y), (_W, height), depth=_DEPTH)
        root["visible"] = False
        root["enabled"] = False
        root["children"].append(_frame("trainer_bg", (0.0, 0.0), (_W, height)))

        label_w = _W - _PAD * 2.0 - _STATUS_W
        y = _PAD
        for i, row in enumerate(self.rows):
            root["children"].append(
                _text("trainer_label_%d" % i, (_PAD, y), (label_w, _ROW_H),
                      text=row.label_text(False), color=row.color(False)))
            root["children"].append(
                _text("trainer_status_%d" % i, (_W - _PAD - _STATUS_W, y),
                      (_STATUS_W, _ROW_H), text=row.status_text(),
                      color=row.color(False), align="right_align"))
            y += _ROW_H

        y += 4.0
        root["children"].append(
            _text("trainer_help", (_PAD, y), (_W - _PAD * 2.0, _ROW_H),
                  text="", color=_COL_HELP))

        try:
            window = manager._createGuiWindowHierarchy(root, None)
        except Exception:
            log.exception("menu: could not build the GUI tree")
            return False
        if window is None:
            log.error("menu: GuiManager returned no window")
            return False

        manager._guis["trainer_menu"] = window
        self._root = window
        for i, row in enumerate(self.rows):
            row.label_node = self._child("trainer_label_%d" % i)
            row.status_node = self._child("trainer_status_%d" % i)
        self._status = self._child("trainer_help")
        self._built = True

        missing = sum(1 for r in self.rows
                      if r.label_node is None or r.status_node is None)
        log.info("menu: attached, %d rows, %d node(s) unresolved"
                 % (len(self.rows), missing))
        return True

    def _child(self, name):
        full = "trainer_menu.%s" % name
        node = self._manager.getWindowByFullName(full)
        if node is None:
            log.warn("menu: child %s not found" % full)
        return node

    def detach(self):
        if self._manager is not None:
            self._manager._guis.pop("trainer_menu", None)
        self._root = None
        self._built = False

    # -- interaction --------------------------------------------------------

    def _first_selectable(self):
        for i, row in enumerate(self.rows):
            if row.selectable:
                return i
        return 0

    def _step(self, delta):
        if not self.rows:
            return
        i = self._index
        for _ in range(len(self.rows)):
            i = (i + delta) % len(self.rows)
            if self.rows[i].selectable:
                self._index = i
                return

    def show(self, on):
        self.visible = bool(on)
        if self._root is not None:
            self._root.setVisible(self.visible)
            self._root.setEnabled(self.visible)
        engine.set_cursor(self.visible)
        if self.visible:
            self.refresh(force=True)
        log.info("menu: %s" % ("opened" if self.visible else "closed"))

    def handle_input(self, keys):
        if not self.visible:
            return
        if keys.pressed(config.key("menu_up")):
            self._step(-1)
        if keys.pressed(config.key("menu_down")):
            self._step(1)
        if (keys.pressed(config.key("menu_activate")) or
                keys.pressed(config.key("menu_toggle")) or
                keys.pressed(config.key("menu_toggle_alt"))):
            self._activate()
        if keys.pressed(config.key("menu_close")):
            self.show(False)

    def _activate(self):
        if not (0 <= self._index < len(self.rows)):
            return
        row = self.rows[self._index]
        if row.kind == "feature":
            row.feature.toggle()
        elif row.kind == "action" and row.action:
            try:
                row.action()
            except Exception:
                log.exception("menu: action %s" % row.label)

    # -- per frame ----------------------------------------------------------

    def refresh(self, force=False):
        """Push current state into the text nodes.

        setText/setTextColor mark the node dirty; the manager's update pass
        picks that up in the same frame, so there is no separate render step.
        """
        if not self._built or (not self.visible and not force):
            return
        for i, row in enumerate(self.rows):
            selected = (i == self._index)
            color = _rgba(row.color(selected))
            if row.label_node is not None:
                row.label_node.setText(row.label_text(selected))
                row.label_node.setTextColor(color)
            if row.status_node is not None:
                row.status_node.setText(row.status_text())
                row.status_node.setTextColor(color)
        if self._status is not None:
            current = self.rows[self._index] if self.rows else None
            self._status.setText(current.help if current else "")

    # -- actions ------------------------------------------------------------

    def _action_signature_report(self):
        import sigs
        log.info("--- signature report ---")
        for line in sigs.report():
            log.info("  " + line)
        engine.notify("signature report written to trainer.log")

    def _action_dump_tree(self):
        import capture
        if self._manager is not None:
            capture.dump_tree(self._manager)
            engine.notify("GUI tree written to gui_capture/_live_tree.txt")

    def _action_reload_config(self):
        config.load()
        engine.notify("configuration reloaded")

    def _action_panic(self):
        # Imported here, not at module scope: the package __init__ imports
        # this module, so a top-level import would be circular.
        import trainer
        trainer.panic()


def _rgba(values):
    import vector
    color = vector.ColorRGBA(255.0, 255.0, 255.0, 255.0)
    color.setFromArray(values)
    return color
