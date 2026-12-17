"""Talking to the engine through the interfaces it already exposes.

Two channels, both of them the game's own:

  * `hunter.*` - the native module the engine registers for its GUI scripts.
    57 functions, enumerated from the client's registration strings; the ones
    the trainer uses are listed in API below.

  * engine commands - dotted names the engine dispatches internally
    (`cam.freefly.toggle`, `gui.player.do.crouch`, ...) plus the `__`-prefixed
    debug commands (`__freefly_camera`, `__toggle_spectating`,
    `__reload_world`). These are the interesting ones: free-fly is a *shipped
    engine feature*, not something the trainer has to build.

Anything reachable this way is preferred over patching code. It survives
client updates, it cannot corrupt state, and it behaves the way the engine
intends because it *is* the engine doing it.
"""

import log

try:
    import hunter
except ImportError:
    hunter = None


# Native functions the trainer uses, with the signature the client documents.
API = {
    "sendEvent": "send an event",
    "runEvent": "run a gui_event",
    "printstr": "prints a string",
    "createGuiWindow": "creates a gui window",
    "getShowStatusBarFlag": "get s_ShowStatusBar flag",
    "setEnableCursor": "enable or disable cursor",
    "setEnableFPSController": "enable or disable fps controller",
    "getLocalizedString": "get a localized string",
    "isWidescreen": "get is_widescreen flag",
    "getColdFactor": "get player cold factor",
    "getEquipedItemInfo": "gets info text from the currently equiped item",
    "getEquipedItemNumUsesLeft": "",
    "getSpottingInfo": "get the current spotting info",
    "getRangeInMeters": "get distance measured by rangefinder in meters",
    "exitGame": "exits game",
}

# Engine commands recovered from the client's string table.
CMD_FREEFLY_TOGGLE = "cam.freefly.toggle"
CMD_FREEFLY_CAMERA = "__freefly_camera"
CMD_NORMAL_CAMERA = "__normal_camera"
CMD_TOGGLE_SPECTATING = "__toggle_spectating"
CMD_RELOAD_WORLD = "__reload_world"
CMD_SHOW_FPS = "__ShowFps"
CMD_STANCE_RUN = "gui.player.do.run"
CMD_STANCE_STAND = "gui.player.do.stand"
CMD_STANCE_CROUCH = "gui.player.do.crouch"
CMD_STANCE_PRONE = "gui.player.do.prone"
CMD_PLAYER_RESET = "player.reset"
CMD_HUD_SHOW = "gui.hud.show"
CMD_HUD_RESET = "gui.hud.reset"
CMD_AIM_SHOW = "gui.aim.show"
CMD_SNIPER_ON = "gui.sniper.on"
CMD_SNIPER_OFF = "gui.sniper.off"

_available = {}


def probe():
    """Record which hunter functions this build actually exposes.

    The API list came from the client's registration strings, but a function
    being named is not proof it is callable in this build, so the trainer asks
    rather than assumes.
    """
    _available.clear()
    if hunter is None:
        log.warn("engine: hunter module not present - trainer is running "
                 "outside the game")
        return _available
    for name in API:
        _available[name] = hasattr(hunter, name)
    missing = sorted(n for n, ok in _available.items() if not ok)
    if missing:
        log.warn("engine: not exposed by this build: %s" % ", ".join(missing))
    log.info("engine: %d/%d hunter functions available"
             % (sum(1 for v in _available.values() if v), len(API)))
    return _available


def has(name):
    return _available.get(name, False)


def send(event_name):
    """Dispatch an engine command. False when the call was not made."""
    if not has("sendEvent"):
        return False
    try:
        hunter.sendEvent(str(event_name))
        log.debug("engine: sendEvent(%s)" % event_name)
        return True
    except Exception:
        log.exception("engine: sendEvent(%s)" % event_name)
        return False


def run(event_name):
    if not has("runEvent"):
        return False
    try:
        hunter.runEvent(str(event_name))
        return True
    except Exception:
        log.exception("engine: runEvent(%s)" % event_name)
        return False


def command(name):
    """Try a command on both dispatch paths.

    The client uses sendEvent and runEvent for different families and the
    string table does not say which name belongs to which, so the trainer
    tries the cheaper one first and falls back.
    """
    return send(name) or run(name)


def set_cursor(enabled):
    if not has("setEnableCursor"):
        return False
    try:
        hunter.setEnableCursor(bool(enabled))
        return True
    except Exception:
        log.exception("engine: setEnableCursor")
        return False


def set_fps_controller(enabled):
    """Enable/disable the FPS controller.

    Turning it off is how the engine itself stops feeding player input to the
    character - which is what free-fly wants, so the camera moves and the body
    does not.
    """
    if not has("setEnableFPSController"):
        return False
    try:
        hunter.setEnableFPSController(bool(enabled))
        return True
    except Exception:
        log.exception("engine: setEnableFPSController")
        return False


def notify(text):
    """Put a line where the player can see it.

    There is no trainer-owned toast, so this goes to the engine log; the menu
    is the real feedback surface.
    """
    if hunter is not None:
        try:
            hunter.printstr("[trainer] %s" % text)
            return True
        except Exception:
            pass
    return False
