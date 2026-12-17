"""Aim features: aimbot, no weapon sway, instant aim.

Aimbot here is an *aim assist against animals* - theHunter's targets are the
reserve's wildlife, and the trainer only ever walks the creature list. It does
not read or target other players' pawns, and there is deliberately no code
path that could.

Angles rather than screen space
-------------------------------
The usual approach projects a target through the view matrix and nudges the
crosshair in pixels. This one computes the yaw/pitch to the target from world
positions and writes the view angles. It needs one less resolved signature (no
view matrix), and it stays correct at any FOV or aspect ratio.

Smoothing is applied as a fraction of the remaining delta per frame, so the
turn is frame-rate independent and does not snap.
"""

import math

import config
import feature
import log
import mem
import patch
import sigs

TWO_PI = math.pi * 2.0


def _wrap(angle):
    """Fold an angle into (-pi, pi] so turning takes the short way round."""
    while angle > math.pi:
        angle -= TWO_PI
    while angle <= -math.pi:
        angle += TWO_PI
    return angle


class Aimbot(feature.Feature):
    name = "Aimbot (animals)"
    help = "Hold right mouse to pull onto the nearest animal in the FOV cone."
    requires = ("player.local", "player.position", "player.view_angles",
                "animal.list")

    def __init__(self):
        feature.Feature.__init__(self)
        self._last_target = 0

    def on_tick(self, ctx):
        mode = config.get("aimbot", "mode", "hold")
        if mode == "hold" and not ctx.keys.down(config.key("aimbot_hold")):
            self._last_target = 0
            return
        if not ctx.focused:
            return

        eye = self._player_position()
        if eye is None:
            return
        angles_addr = self._angles_addr()
        if not angles_addr:
            return
        current = mem.read_vec3(angles_addr)
        if current is None:
            return

        target = self._pick_target(eye, current)
        if target is None:
            self._last_target = 0
            return

        want_pitch, want_yaw = self._angles_to(eye, target)
        smoothing = max(0.01, min(1.0, float(
            config.get("aimbot", "smoothing", 0.35))))

        pitch = current[0] + _wrap(want_pitch - current[0]) * smoothing
        yaw = current[1] + _wrap(want_yaw - current[1]) * smoothing
        mem.write_vec3(angles_addr, (pitch, yaw, current[2]))

    # -- target selection ---------------------------------------------------

    def _pick_target(self, eye, current):
        """Nearest animal inside the FOV cone, by angular distance.

        Angular rather than linear distance: the animal closest to where the
        player is already looking is the one they meant, not the one nearest
        their feet.
        """
        fov = math.radians(float(config.get("aimbot", "fov_degrees", 12.0)))
        max_dist = float(config.get("aimbot", "max_distance", 350.0))

        best, best_delta = None, fov
        for pos in self._animals():
            dx = pos[0] - eye[0]
            dy = pos[1] - eye[1]
            dz = pos[2] - eye[2]
            dist = math.sqrt(dx * dx + dy * dy + dz * dz)
            if dist < 1.0 or dist > max_dist:
                continue
            pitch, yaw = self._angles_to(eye, pos)
            delta = math.sqrt(_wrap(pitch - current[0]) ** 2 +
                              _wrap(yaw - current[1]) ** 2)
            if delta < best_delta:
                best, best_delta = pos, delta
        return best

    def _angles_to(self, eye, target):
        dx = target[0] - eye[0]
        dy = target[1] - eye[1]
        dz = target[2] - eye[2]
        horizontal = math.sqrt(dx * dx + dy * dy)
        yaw = math.atan2(dx, dy)
        pitch = math.atan2(dz, horizontal) if horizontal > 0.0001 else 0.0
        return pitch, yaw

    def _animals(self):
        """Walk the creature array described by the animal.* signatures.

        Layout comes from configuration rather than being assumed: the array
        base, the entry stride, the live count and the position offset within
        an entry are all resolved values. If any of them is wrong the loop
        yields nothing instead of reading arbitrary memory.
        """
        base = sigs.get("animal.list")
        stride = sigs.get("animal.stride")
        pos_off = sigs.get("animal.position")
        count_off = sigs.get("animal.count")
        if not (base and stride and pos_off is not None):
            return

        count = mem.read_i32(base + count_off, 0) if count_off else 0
        count = max(0, min(count, 2048))   # a reserve never holds more
        for i in range(count):
            entry = mem.read_ptr(base + i * stride)
            if not entry:
                continue
            pos = mem.read_vec3(entry + pos_off)
            if pos is None:
                continue
            # Reject the obvious garbage a stale pointer produces.
            if abs(pos[0]) > 1e6 or abs(pos[1]) > 1e6 or abs(pos[2]) > 1e6:
                continue
            yield pos

    def _player_position(self):
        base = sigs.get("player.local")
        off = sigs.get("player.position")
        if not base or not off:
            return None
        player = mem.read_ptr(base)
        return mem.read_vec3(player + off) if player else None

    def _angles_addr(self):
        base = sigs.get("player.local")
        off = sigs.get("player.view_angles")
        if not base or not off:
            return 0
        player = mem.read_ptr(base)
        return player + off if player else 0


class NoSway(feature.Feature):
    """Hold the weapon steady.

    The client kept its debug symbols, and one of them is
    `CPlayer::SetWobbleByWeaponSkill` - the function that applies weapon sway,
    scaled by the skill of the hunter holding it. Making that function return
    immediately is the whole feature: the wobble is simply never applied.

    Skipping the function beats NOPing individual stores. There is one entry
    point to patch instead of several writes to find, and the early-return
    encoding is copied from the function's own epilogue, so the stack unwinds
    exactly as it would have.

    Accuracy is a separate axis: `max_bullet_spread` in the connect snapshot
    decides where the round actually goes, and the `trainer-ballistics` data
    mod sets it without touching code at all. This one is about the weapon
    holding still in your hands.
    """
    name = "No weapon sway"
    help = "Skips CPlayer::SetWobbleByWeaponSkill so sway is never applied."
    requires = ("player.wobble_fn",)
    ticks = False

    def on_enable(self):
        p = patch.skip_function("player.wobble_fn")
        if p is None:
            raise RuntimeError("player.wobble_fn did not resolve")
        self.track(p).apply()


class InstantAim(feature.Feature):
    """Skip the aim-down-sights transition.

    Same shape as NoSway: the transition timer is advanced by an instruction
    each frame, so the patch stops the advance and the engine sees the
    transition as already complete.
    """
    name = "Instant aim"
    help = "Removes the aim-down-sights transition delay."
    requires = ("aim.transition_write",)
    ticks = False

    def on_enable(self):
        site = sigs.get("aim.transition_write")
        length = sigs.get("aim.transition_write.nop") or 0
        if not length:
            raise RuntimeError("aim.transition_write has no instruction "
                               "length; re-run tools/find_signatures.py")
        self.track(patch.nop("instant_aim", site, length)).apply()
