"""Check the menu's GUI nodes against the client's own definitions.

The menu did not render because the dicts it handed `hunter.createGuiWindow`
were missing keys the native side requires but the Python layer never reads -
`font` above all, plus `text_horiz_align` / `text_vert_align`, `leading`,
`tracking`, `parents_to_resize`, and `texture` on a frame. Nothing in
`gui_window.py` would have caught that, and neither would any amount of
reading it.

So this compares the menu's output against real definitions captured from the
running client (`trainer/reference/gui/`, archived from capture.py output).
The required key set per class is *derived* from those files - keys present on
every instance of a class - rather than written down here, so if the reference
data is ever re-captured from a different build the test follows it.

    python test_schema.py
"""

from __future__ import print_function

import json
import glob
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
REFERENCE = os.path.abspath(os.path.join(HERE, "..", "reference", "gui"))
sys.path.insert(0, os.path.abspath(os.path.join(HERE, "..", "py")))
sys.path.insert(0, os.path.abspath(os.path.join(HERE, "..", "py", "trainer")))

failures = []


def check(label, ok, detail=""):
    print("  [%s] %s%s" % ("ok" if ok else "FAIL", label,
                           ("  - " + detail) if detail else ""))
    if not ok:
        failures.append(label)


def required_keys():
    """class -> set of keys present on every captured instance of that class."""
    seen = {}
    counts = {}

    def walk(node):
        if not isinstance(node, dict):
            return
        cls = node.get("class")
        if cls:
            counts[cls] = counts.get(cls, 0) + 1
            for key in node:
                seen.setdefault(cls, {})
                seen[cls][key] = seen[cls].get(key, 0) + 1
        for child in node.get("children") or []:
            walk(child)

    files = sorted(glob.glob(os.path.join(REFERENCE, "*.json")))
    for path in files:
        with open(path) as fh:
            walk(json.load(fh))
    out = {}
    for cls, keys in seen.items():
        total = counts[cls]
        out[cls] = set(k for k, n in keys.items() if n == total)
    return out, len(files), counts


def main():
    if not os.path.isdir(REFERENCE):
        print("error: no reference data at %s" % REFERENCE, file=sys.stderr)
        return 2

    # The menu module pulls in config/log, which want a hunter module.
    sys.modules.setdefault("hunter", type(sys)("hunter"))
    hunter = sys.modules["hunter"]
    hunter.printstr = lambda s: None
    hunter.printerr = lambda s: None

    import menu

    needed, n_files, counts = required_keys()
    print("reference: %d file(s), classes %s\n"
          % (n_files, ", ".join("%s x%d" % (c, counts[c])
                                for c in sorted(counts))))

    built = {
        "window": menu._window("probe", (0.0, 0.0), (100.0, 100.0)),
        "frame": menu._frame("probe", (0.0, 0.0), (100.0, 100.0)),
        "text": menu._text("probe", (0.0, 0.0), (100.0, 100.0), text="x"),
    }

    for cls in sorted(built):
        node = built[cls]
        want = needed.get(cls)
        if not want:
            check("%s: reference data available" % cls, False,
                  "no %s in the captured definitions" % cls)
            continue
        missing = sorted(want - set(node))
        check("%s node has every required key" % cls, not missing,
              "missing " + ", ".join(missing) if missing else "")

        # Types matter too: every captured definition uses floats for
        # geometry and colour, and a mismatch is the kind of thing the native
        # side rejects silently.
        for key in ("position", "size", "color"):
            if key not in node:
                continue
            values = node[key]
            ok = isinstance(values, list) and all(
                isinstance(v, float) for v in values)
            check("%s.%s is a list of floats" % (cls, key), ok, repr(values))

    # The specific keys whose absence caused the bug.
    text = built["text"]
    check("text carries a font", bool(text.get("font")), repr(text.get("font")))
    check("font is one the client ships",
          text.get("font") in ("roboto_14", "roboto_18", "digital_rangefinder"),
          repr(text.get("font")))
    check("frame carries a texture", bool(built["frame"].get("texture")))
    check("text alignment uses the JSON key names, not the assert names",
          "text_horiz_align" in text and "horizontal_text_align" not in text)

    # Alignment vocabulary must match what the engine validates against.
    valid_h = ("left_align", "center_align", "right_align")
    valid_v = ("top_align", "center_align", "bottom_align")
    for cls in sorted(built):
        node = built[cls]
        check("%s horiz_align is valid" % cls,
              node.get("horiz_align") in valid_h, repr(node.get("horiz_align")))
        check("%s vert_align is valid" % cls,
              node.get("vert_align") in valid_v, repr(node.get("vert_align")))
    check("text_horiz_align is valid", text.get("text_horiz_align") in valid_h,
          repr(text.get("text_horiz_align")))
    check("text_vert_align is valid", text.get("text_vert_align") in valid_v,
          repr(text.get("text_vert_align")))

    print("\n%s" % ("%d check(s) failed" % len(failures) if failures
                    else "all checks passed"))
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
