"""Weapon features: infinite ammo, no reload, rapid fire.

Ammunition exists at two levels in this game and they are worth keeping
straight, because only one of them is a memory problem:

  * **Stock** - the rounds the account owns, which arrive in the connect
    snapshot (`species_ammo`) and are spent on the backend. The toolkit's
    Unlocker already sets these, and that is the correct place for it: it is
    server state, it persists, and it needs no patching. See the
    `trainer-infinite-ammo` data mod.

  * **Magazine** - the rounds in the weapon right now, which live in the
    CWeapon instance. That is what these features touch.

Infinite magazine is a value write rather than a code patch because the count
is only decremented on fire; rewriting it each frame is enough and leaves no
patched code behind if the trainer is unloaded mid-session.
"""

import config
import feature
import log
import mem
import patch
import sigs


def _weapon():
    """Pointer to the equipped weapon, or 0 when nothing is equipped.

    Returns 0 rather than raising on the common cases - holstered, in a
    menu, mid-transition - because this runs every frame.
    """
    base = sigs.get("weapon.current")
    if not base:
        return 0
    return mem.read_ptr(base)


class InfiniteMagazine(feature.Feature):
    name = "Infinite ammo (magazine)"
    help = "Keeps the magazine topped up. Stock is set by the data mod."
    requires = ("weapon.current", "weapon.mag_count")

    def __init__(self):
        feature.Feature.__init__(self)
        self._seen_max = 0

    def on_enable(self):
        self._seen_max = 0

    def on_tick(self, ctx):
        wpn = _weapon()
        if not wpn:
            return
        off = sigs.get("weapon.mag_count")
        count = mem.read_i32(wpn + off)
        if count is None:
            return

        # Learn the magazine size from the highest count actually observed,
        # rather than writing an arbitrary large number. Writing 999 into a
        # two-round double rifle is how the reload animation desyncs.
        if count > self._seen_max:
            self._seen_max = min(count, 512)
        target = self._seen_max or 1
        if count < target:
            mem.write_i32(wpn + off, target)

    def status(self):
        if not self.available:
            return "n/a"
        if not self._enabled:
            return "off"
        return "ON (%d)" % self._seen_max if self._seen_max else "ON"


class NoReload(feature.Feature):
    """Stop the reload state being entered.

    Paired with InfiniteMagazine this means the weapon simply never reloads.
    On its own it would leave an empty weapon that cannot refill, so the menu
    note says as much.
    """
    name = "No reload"
    help = "Suppresses the reload state. Use with infinite magazine."
    requires = ("weapon.reload_trigger",)
    ticks = False

    def on_enable(self):
        site = sigs.get("weapon.reload_trigger")
        length = sigs.get("weapon.reload_trigger.nop") or 0
        if not length:
            raise RuntimeError("weapon.reload_trigger has no instruction "
                               "length; re-run tools/find_signatures.py")
        self.track(patch.nop("no_reload", site, length)).apply()
        if not feature.find("Infinite ammo (magazine)").enabled:
            log.warn("no_reload: enabled without infinite magazine - the "
                     "weapon will stay empty once it runs dry")


class RapidFire(feature.Feature):
    """Remove the between-shots cooldown.

    The cooldown is re-armed by a single store after each shot; NOPing it
    leaves the timer expired, so the weapon is ready as fast as the fire
    input repeats.
    """
    name = "Rapid fire"
    help = "Removes the cooldown between shots."
    requires = ("weapon.fire_delay_write",)
    ticks = False

    def on_enable(self):
        site = sigs.get("weapon.fire_delay_write")
        length = sigs.get("weapon.fire_delay_write.nop") or 0
        if not length:
            raise RuntimeError("weapon.fire_delay_write has no instruction "
                               "length; re-run tools/find_signatures.py")
        self.track(patch.nop("rapid_fire", site, length)).apply()
