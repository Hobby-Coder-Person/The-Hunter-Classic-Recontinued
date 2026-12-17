"""Fast movement, and the client half of "make no noise".

Movement speed is a scalar on the player that the engine multiplies into the
move each frame, so this is a value write held at the configured multiple
rather than a code patch. The original is captured on enable and put back on
disable - the engine recomputes the scalar on stance changes, so the trainer
reasserts it every frame while active.

Noise
-----
The part that matters for being undetected is *server* state, not client:
what spooks an animal is its own AI senses, which come from `ai_params` in the
connect snapshot (`hearing_sense_scale`, `smell_sense_scale`,
`vision_sense_scale`, and the matching `*_threat_incr`). Those are set by the
`trainer-no-noise` data mod and take effect without any patching at all.

What is left for the client is the player-side noise multiplier, which is why
this feature is a thin one and says so in the menu.
"""

import config
import feature
import log
import mem
import patch
import sigs


class FastMovement(feature.Feature):
    name = "Fast movement"
    help = "Multiplies the player's movement speed scalar."
    requires = ("player.local", "player.move_speed")

    def __init__(self):
        feature.Feature.__init__(self)
        self._original = None

    def on_enable(self):
        addr = self._addr()
        if not addr:
            raise RuntimeError("player not reachable this frame")
        self._original = mem.read_f32(addr)
        if self._original is None:
            raise RuntimeError("could not read the movement scalar")
        log.info("movement: base scalar %.3f" % self._original)

    def on_disable(self):
        addr = self._addr()
        if addr and self._original is not None:
            mem.write_f32(addr, self._original)
        self._original = None

    def on_tick(self, ctx):
        addr = self._addr()
        if not addr or self._original is None:
            return
        mult = float(config.get("movement", "speed_multiplier", 3.0))
        want = self._original * mult
        current = mem.read_f32(addr)
        # Only write when it has drifted - the engine resets this on stance
        # changes, and an unconditional write every frame would fight the
        # animation system rather than ride on top of it.
        if current is None or abs(current - want) > 0.0001:
            mem.write_f32(addr, want)

    def _addr(self):
        base = sigs.get("player.local")
        off = sigs.get("player.move_speed")
        if not base or not off:
            return 0
        player = mem.read_ptr(base)
        return player + off if player else 0

    def status(self):
        if not self.available:
            return "n/a"
        if not self._enabled:
            return "off"
        return "ON (x%.1f)" % float(config.get("movement",
                                               "speed_multiplier", 3.0))


class Silent(feature.Feature):
    """Stop the player making noise as they move.

    `CPlayerSounds::UpdateVegetationSounds` is the function that emits the
    rustle of moving through cover - the cue that gives a stalk away at close
    range. Skipping it makes the player silent in the world.

    That is only half of going unnoticed, and the smaller half. What decides
    whether an animal reacts is its own senses, which arrive in the connect
    snapshot (`global.hearing`, `global.smell`, `global.vision` and the
    per-species `*_threat_incr`). The `trainer-no-noise` data mod zeroes those
    and needs no patching at all. Run both: this removes the cue, the mod
    removes the animal's ability to act on any cue.
    """
    name = "Make no noise"
    help = "Skips the movement sound. Pair with the trainer-no-noise data mod."
    requires = ("player.vegetation_sound_fn",)
    ticks = False

    def on_enable(self):
        p = patch.skip_function("player.vegetation_sound_fn")
        if p is None:
            raise RuntimeError("player.vegetation_sound_fn did not resolve")
        self.track(p).apply()
