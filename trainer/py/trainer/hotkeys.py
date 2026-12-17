"""Key input.

The original plan was GetAsyncKeyState through ctypes, which would have given
the whole keyboard. That is not available: the game's python27.dll has no
`_ctypes`, so the trainer gets exactly what the engine hands Python - seven
keys, passed into GuiManager.update() as `key_input`:

    0 UP   1 DOWN   2 RIGHT   3 LEFT   4 ENTER   5 ESCAPE   6 SPACE
    (gui_input.KeyboardKey)

Everything the in-game menu does is bound within those seven. F3 is not
reachable from here, which is why the menu toggle is a chord: arrow keys are
unbound in theHunter's default controls, so UP+DOWN together is both free and
effectively impossible to hit by accident, where a single arrow is not.

When ctypes *is* present - an external helper process running on a normal
Python - the same class transparently uses the full keyboard instead.
"""

import log

# Engine key indices, mirroring gui_input.KeyboardKey.
UP, DOWN, RIGHT, LEFT, ENTER, ESCAPE, SPACE = range(7)
NUM_ENGINE_KEYS = 7

ENGINE_KEYS = {
    "UP": UP, "DOWN": DOWN, "RIGHT": RIGHT, "LEFT": LEFT,
    "ENTER": ENTER, "ESCAPE": ESCAPE, "SPACE": SPACE,
}

AVAILABLE_FULL_KEYBOARD = False
u32 = None

try:
    import ctypes
    u32 = ctypes.windll.user32
    AVAILABLE_FULL_KEYBOARD = True
except Exception:
    pass

# Which namespace key ids live in. This follows the polling method in use, NOT
# whether ctypes happens to import: in-process the trainer always polls the
# engine's seven-key array, so bindings must resolve to engine indices even on
# an interpreter where ctypes would have worked. Getting this from ctypes
# availability instead silently produced ids that never matched anything polled.
ENGINE, KEYBOARD = "engine", "keyboard"
_backend = ENGINE


def set_backend(name):
    """Select the key-id namespace. 'engine' in-game, 'keyboard' for a helper."""
    global _backend
    if name == KEYBOARD and not AVAILABLE_FULL_KEYBOARD:
        log.warn("hotkeys: keyboard backend requested but ctypes is missing; "
                 "staying on the engine's seven keys")
        name = ENGINE
    _backend = name
    return _backend


def backend():
    return _backend

# Virtual-key codes, used only when the full keyboard is reachable.
VK = {
    "F1": 0x70, "F2": 0x71, "F3": 0x72, "F4": 0x73, "F5": 0x74, "F6": 0x75,
    "F7": 0x76, "F8": 0x77, "F9": 0x78, "F10": 0x79, "F11": 0x7A, "F12": 0x7B,
    "INSERT": 0x2D, "DELETE": 0x2E, "HOME": 0x24, "END": 0x23,
    "PAGEUP": 0x21, "PAGEDOWN": 0x22,
    "UP": 0x26, "DOWN": 0x28, "LEFT": 0x25, "RIGHT": 0x27,
    "ENTER": 0x0D, "ESCAPE": 0x1B, "SPACE": 0x20, "TAB": 0x09,
    "SHIFT": 0x10, "CTRL": 0x11, "ALT": 0x12,
    "LBUTTON": 0x01, "RBUTTON": 0x02,
}
for _c in "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789":
    VK[_c] = ord(_c)

_warned = set()


def code(name):
    """Resolve a binding name to whatever the active backend uses as a key id.

    With only the engine keys that is an index 0-6; with a full keyboard it is
    a virtual-key code. Returns None for a binding this backend cannot see, so
    callers can tell "not pressed" from "not bindable".
    """
    if not name:
        return None
    key = str(name).strip().upper()
    if _backend == KEYBOARD:
        vk = VK.get(key)
        if vk is None and key not in _warned:
            _warned.add(key)
            log.warn("unknown key binding %r" % (name,))
        return vk
    idx = ENGINE_KEYS.get(key)
    if idx is None and key not in _warned:
        _warned.add(key)
        log.warn("binding %r is not one of the seven keys the engine passes "
                 "Python (%s) - it will never fire in-game"
                 % (name, ", ".join(sorted(ENGINE_KEYS))))
    return idx


class Hotkeys(object):
    """Edge-detected key state.

    `down` is level, `pressed` is the rising edge. The menu needs edges (one
    action per press); a held movement key needs levels.
    """

    def __init__(self):
        self._prev = {}
        self._now = {}

    def poll_engine(self, key_input):
        """Sample the engine's key_input array for this frame.

        key_input is indexable with the seven KeyboardKey indices. It is read
        defensively because it arrives straight from native code.
        """
        self._prev = self._now
        now = {}
        try:
            for idx in range(NUM_ENGINE_KEYS):
                now[idx] = bool(key_input[idx])
        except (TypeError, IndexError):
            now = dict((i, False) for i in range(NUM_ENGINE_KEYS))
        self._now = now

    def poll_keyboard(self, keys):
        """Sample virtual-key codes. Only used by an external helper."""
        if _backend != KEYBOARD:
            return
        self._prev = self._now
        now = {}
        for vk in keys:
            if vk is None:
                continue
            now[vk] = bool(u32.GetAsyncKeyState(vk) & 0x8000)
        self._now = now

    def down(self, key):
        if key is None:
            return False
        return self._now.get(key, False)

    def pressed(self, key):
        if key is None:
            return False
        return self._now.get(key, False) and not self._prev.get(key, False)

    def released(self, key):
        if key is None:
            return False
        return self._prev.get(key, False) and not self._now.get(key, False)

    def chord(self, a, b):
        """True on the frame both keys are held and at least one just went
        down. Used for the menu toggle, where no single free key exists."""
        if a is None or b is None:
            return False
        if not (self.down(a) and self.down(b)):
            return False
        return self.pressed(a) or self.pressed(b)


def foreground_pid():
    """pid owning the foreground window, or 0."""
    if not AVAILABLE_FULL_KEYBOARD:
        return 0
    try:
        hwnd = u32.GetForegroundWindow()
        if not hwnd:
            return 0
        pid = ctypes.c_ulong(0)
        u32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
        return pid.value
    except Exception:
        return 0


def foreground_is_game():
    """True when the game has focus.

    In-process this is always true: the engine's key_input is already scoped
    to its own window, so there is nothing to test.
    """
    if _backend != KEYBOARD:
        return True
    try:
        return foreground_pid() == ctypes.windll.kernel32.GetCurrentProcessId()
    except Exception:
        return True


def foreground_is_game_window(pid):
    """True when the process the helper is attached to has focus.

    GetAsyncKeyState is global, so without this the helper would act on keys
    typed into a browser or an editor while the game sits in the background -
    which at best fires a toggle nobody asked for, and at worst does it during
    someone else's screen share.
    """
    if _backend != KEYBOARD:
        return True
    front = foreground_pid()
    if not front:
        return False
    return front == pid
