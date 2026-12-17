"""Free-fly / noclip.

Two ways to do this, and the trainer prefers the first:

1. The engine's own free-fly camera. The client carries `CFreeFlyObject`,
   the camera object names `__freefly_camera` / `__normal_camera`, the command
   `cam.freefly.toggle`, and even input actions `FREE_FLY_UP` / `FREE_FLY_DOWN`.
   Free-fly is a shipped debug feature, so the clean move is to ask the engine
   for it. Nothing is patched, collision is the engine's problem, and it keeps
   working across client builds.

2. Manual integration, if the engine path is not reachable on this build.
   Read the view angles, integrate WASD + up/down into the player's world
   position, and write it back each frame. Writing position directly is what
   produces the noclip: the position is replaced after the movement code has
   run, so collision never gets a chance to reject it. Velocity is zeroed at
   the same time, otherwise the accumulated fall speed lands as fall damage
   the moment flight ends.

Mode 2 needs `player.local` and `player.position`, and in-process it can never
have them - the client's Python has no ctypes. So in the game this feature is
the engine camera or nothing, which is fine, because the engine camera is the
better implementation anyway.

Toggled from the menu. There is no F3 binding in-process: the engine passes
Python only seven keys and F3 is not among them.
"""

import math

import config
import engine
import feature
import log
import mem
import sigs

# WASD is only reachable with a full keyboard, which in-process means never -
# the client has no ctypes. Guarded so importing this module cannot fail, and
# so the manual flight path degrades to "no horizontal input" instead of
# raising every frame.
_VK_W, _VK_A, _VK_S, _VK_D = 0x57, 0x41, 0x53, 0x44

try:
    import ctypes
    _u32 = ctypes.windll.user32
except Exception:
    _u32 = None


def _down(vk):
    if _u32 is None:
        return False
    return bool(_u32.GetAsyncKeyState(vk) & 0x8000)


class Fly(feature.Feature):
    name = "Fly (noclip)"
    help = "Switches the engine to its own free-fly camera."

    def __init__(self):
        feature.Feature.__init__(self)
        self._engine_mode = False
        self._origin = None

    # -- availability -------------------------------------------------------

    @property
    def available(self):
        if self._broken:
            return False
        # Either route is enough. The engine route needs only the command
        # channel; the manual route needs the player signatures.
        if engine.has("sendEvent") or engine.has("runEvent"):
            return True
        return sigs.have("player.local", "player.position")

    @property
    def unavailable_reason(self):
        if self._broken:
            return "disabled after an error - see trainer.log"
        return ("no engine command channel and no player signatures "
                "(need player.local, player.position)")

    # -- lifecycle ----------------------------------------------------------

    def on_enable(self):
        if config.get("fly", "use_engine_camera", True) and self._try_engine():
            self._engine_mode = True
            log.info("fly: using the engine's free-fly camera")
            return

        self._engine_mode = False
        if not sigs.have("player.local", "player.position"):
            raise RuntimeError(
                "engine free-fly unavailable and player signatures "
                "unresolved - run tools/find_signatures.py")

        addr = self._position_addr()
        if not addr:
            raise RuntimeError("could not reach the player position this frame")
        self._origin = mem.read_vec3(addr)
        log.info("fly: manual mode from (%.1f, %.1f, %.1f)"
                 % (self._origin or (0, 0, 0)))

    def on_disable(self):
        if self._engine_mode:
            engine.command(engine.CMD_NORMAL_CAMERA)
            engine.set_fps_controller(True)
            self._engine_mode = False
            return

        if self._origin and config.get("fly", "restore_position_on_exit", False):
            addr = self._position_addr()
            if addr:
                mem.write_vec3(addr, self._origin)
        self._zero_velocity()
        self._origin = None

    def _try_engine(self):
        """Ask the engine to switch to its free-fly camera.

        `cam.freefly.toggle` is the toggle the client names; `__freefly_camera`
        is the camera object. Both are tried because the string table does not
        record which dispatcher owns which name.
        """
        if not (engine.has("sendEvent") or engine.has("runEvent")):
            return False
        ok = engine.command(engine.CMD_FREEFLY_TOGGLE)
        if not ok:
            ok = engine.command(engine.CMD_FREEFLY_CAMERA)
        if ok:
            # Stop the engine feeding movement to the body while the camera
            # flies, so the hunter stays put instead of running under you.
            engine.set_fps_controller(False)
        return ok

    # -- per frame ----------------------------------------------------------

    def on_tick(self, ctx):
        if self._engine_mode:
            # The engine drives its own camera; nothing to integrate.
            return
        if not ctx.focused:
            return

        addr = self._position_addr()
        if not addr:
            return
        pos = mem.read_vec3(addr)
        if pos is None:
            return

        dx, dy, dz = self._wish_vector(ctx)
        if dx or dy or dz:
            mem.write_vec3(addr, (pos[0] + dx, pos[1] + dy, pos[2] + dz))
        # Zero velocity every frame, not just on exit: gravity accumulates
        # while hovering and would otherwise be spent the instant fly ends.
        self._zero_velocity()

    def _wish_vector(self, ctx):
        cfg = config.get("fly")
        speed = float(cfg.get("speed", 18.0))
        if ctx.keys.down(config.key("fly_fast")):
            speed *= float(cfg.get("fast_multiplier", 4.0))
        step = speed * ctx.dt

        yaw = self._yaw()
        fx, fy = math.sin(yaw), math.cos(yaw)
        rx, ry = fy, -fx

        dx = dy = dz = 0.0
        if _down(_VK_W):
            dx += fx * step
            dy += fy * step
        if _down(_VK_S):
            dx -= fx * step
            dy -= fy * step
        if _down(_VK_D):
            dx += rx * step
            dy += ry * step
        if _down(_VK_A):
            dx -= rx * step
            dy -= ry * step
        if ctx.keys.down(config.key("fly_up")):
            dz += step
        if ctx.keys.down(config.key("fly_down")):
            dz -= step

        # The engine is Z-up; horizontal movement is X/Y and lift is Z.
        return dx, dy, dz

    def _yaw(self):
        base = sigs.get("player.local")
        off = sigs.get("player.view_angles")
        if not base or not off:
            return 0.0
        player = mem.read_ptr(base)
        if not player:
            return 0.0
        angles = mem.read_vec3(player + off)
        return angles[1] if angles else 0.0

    def _position_addr(self):
        base = sigs.get("player.local")
        off = sigs.get("player.position")
        if not base or not off:
            return 0
        player = mem.read_ptr(base)
        return player + off if player else 0

    def _zero_velocity(self):
        base = sigs.get("player.local")
        off = sigs.get("player.velocity")
        if not base or not off:
            return
        player = mem.read_ptr(base)
        if player:
            mem.write_vec3(player + off, (0.0, 0.0, 0.0))

    def status(self):
        if not self.available:
            return "n/a"
        if not self._enabled:
            return "off"
        return "ON (engine)" if self._engine_mode else "ON (manual)"
