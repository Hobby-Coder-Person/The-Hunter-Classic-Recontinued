# theHunter Classic — trainer / mod menu

A trainer for the offline client, built on the two interfaces the game already
has. **Read the constraint section first** — it decides what is and is not
possible here, and an earlier version of this document got it wrong.

---

## The constraint: the client's Python cannot touch memory

theHunter Classic embeds CPython 2.7 and ships 1004 `.py` files in
`game\py\`, and the engine calls `GuiManager.update()` once a frame. That is a
real mod entry point and the menu is built on it.

But it is a **trimmed** interpreter:

* `python27.dll` has **no `_ctypes`** built in, and the install ships **no
  `.pyd` files at all**.
* `py/lib/ctypes/` exists, but it is only the pure-Python half. Its
  `from _ctypes import ...` raises `ImportError`.

So from inside the game there is **no `ctypes`**, which means no
`ReadProcessMemory`, no `VirtualProtect`, no `GetAsyncKeyState`. Nothing
in-process can read or write memory, and nothing can see the keyboard beyond
what the engine hands over.

What the engine hands Python is **seven keys** — `UP DOWN RIGHT LEFT ENTER
ESCAPE SPACE` (`gui_input.KeyboardKey`). F3 is not among them.

Verify it yourself:

```bash
python trainer/tools/test_load.py      # simulates the game: no ctypes
python trainer/tools/test_schema.py    # menu nodes vs the client's schema
python trainer/tools/test_remote.py    # the helper's cross-process layer
```

That harness blocks `ctypes`, stubs `hunter` and `gui_manager`, and drives the
trainer through real frames. It exists because the first version of this
trainer shipped broken: it imported `ctypes`, the `ImportError` took the whole
package down before it could log anything, and a plain syntax check could not
have caught it.

Confirmed builtin modules: `nt`, `msvcrt`, `_winreg`, `zlib`, `_struct`,
`marshal`, `imp`, `time`, `math`, `_json`, `binascii`, `datetime`, `cPickle`,
`_socket` **absent**, `select` **absent**, `_ctypes` **absent**.

---

## What works

### Server-side — data mods, no client patching

This is where most of the trainer actually lives, and it is the more robust
half: no running process, no patched bytes, survives client updates.

| Feature | Mechanism |
|---|---|
| Infinite currency | `Unlocker` wallet |
| Infinite ammo (stock) | `Unlocker` ammo — every stack with a `units` count |
| All species licensed, boosts, membership, subscriptions | `Unlocker` |
| Animal spawning | `mods/trainer-animal-spawning` |
| Make no noise | `mods/trainer-no-noise` |
| Perfect accuracy, flat trajectory | `mods/trainer-ballistics` |

> **Superseded by mods 1.1.0 (7 October 2026).** The values below are what
> 1.0.0 wrote. An audit found 1.0.0 stamped ammunition fields onto every item
> definition, *lowered* most ammunition's wounding/penetration (a flat 100
> against real values up to 4,200/700), forced every species into herds of
> 6–30, and zeroed a bait cooldown that has nothing to do with noise. 1.1.0
> uses `scale` so only existing values change. See
> [mods/README.md](mods/README.md) for what the engine reads and where.

**Historical local configuration (20 September); releases ship these mods disabled.** Recorded values:

```
wallet             1000 / 50      ->  99999999 / 99999999
licences (sum)     55             ->  59
ammo               249 stacks     ->  999 units each
global.hearing[0]  100            ->  0        (also smell, vision, x59)
species ai threat  100            ->  0        (x62)
populations[0]     44 males       ->  352      (x8)
30-06 spread       0.0005         ->  0
30-06 velocity     823            ->  4000
```

Rebuild the snapshot after changing any `mod.json`:

```bash
java -cp java\bin offline.App --unlock
```

`--unlock` applies the unlock options **and** every enabled mod.
`--apply-mods` applies mods only (no wallet/ammo). `--check-mods` previews
without writing. `--restore` returns the captured original.

> Fixed while debugging this: the CLI `--unlock` built its `Unlocker` *without*
> the mods directory, while the profile screen passed it. Since every build
> restarts from the pristine capture, `--unlock` silently dropped every enabled
> mod — so `--unlock` and `--apply-mods` looked mutually exclusive. One line in
> `App.java`; they now compose.

`trainer-animal-spawning` conflicts with the bundled `example-spawn-rates`
(both scale the same counts). The example is now disabled.

### The menu renders from the client's own schema

The menu is built from engine GUI objects, and the first version of it drew
nothing. The cause: `hunter.createGuiWindow` validates keys the Python layer
never reads, so a dict that satisfies `gui_window.py` is still rejected
natively — and a window sitting in `_guis` drawing nothing looks exactly like
a window that was never created.

The client's asserts name three of them (`horiz_align`,
`horizontal_text_align`, `vertical_text_align`), but those are *internal*
names. The real JSON keys were recovered by wrapping `GuiManager.createGui`,
which the engine calls with the authentic definition of every interface it
loads (see `capture.py`). Required keys, derived from that capture:

```
window   children class color enabled event horiz_align name position
         script size vert_align visible            (+ optional depth)
frame    ... plus texture
text     ... plus font leading parents_to_resize text text_color
             text_horiz_align text_vert_align tracking
```

The two that actually sank it were **`font`** — text with no font has nothing
to rasterise with — and **`texture`** on the frame. The alignment key is
`text_horiz_align`, not the `horizontal_text_align` from the assert string.

Only three fonts exist in the client (`roboto_14`, `roboto_18`,
`digital_rangefinder`) and one frame texture (`gui_frame.dds`). Geometry and
colour are floats in every captured definition.

Representative captures are archived in `trainer/reference/gui/`, and
`tools/test_schema.py` derives the required key set from them and checks the
menu's nodes against it — so this cannot regress quietly.

The menu also shows itself for a few seconds on load (`ui.show_on_start`).
That separates "the menu does not render" from "the open chord never fired",
which is otherwise impossible to tell apart from outside the room.

### In-game — engine commands

Free-fly is a **shipped engine feature**: the client carries `CFreeFlyObject`,
`__freefly_camera` / `__normal_camera`, `cam.freefly.toggle` and the input
actions `FREE_FLY_UP` / `FREE_FLY_DOWN`. The trainer asks the engine for it
and disables the FPS controller so the hunter stays put while the camera
flies. Nothing is patched.

Reachable the same way: stances, HUD show/reset, spectate toggle, world
reload.

### Not possible in-process

Every memory-backed feature. The menu shows these as `n/a` with the reason,
rather than pretending:

| Feature | Why |
|---|---|
| Aimbot | needs to read the creature array |
| Fast movement | needs to write the player's speed scalar |
| Infinite ammo (magazine) | needs to write the CWeapon count |
| Rapid fire, No reload, Instant aim | need code patches |
| No weapon sway | needs a code patch |
| Make no noise (movement sound) | needs a code patch |

The last two are frustrating, because the signatures are *found and verified* —
they just cannot be written from inside:

| Function | Address | Patch |
|---|---|---|
| `CPlayer::SetWobbleByWeaponSkill` | `0x00535A30` | `C2 04 00` (ret 4) |
| `CPlayerSounds::UpdateVegetationSounds` | `0x007A1020` | `C2 0C 00` (ret 12) |

Both patterns match exactly once in `.text`; both payloads are the function's
own return encoding, read from its epilogue. They are ready for a process that
can write them.

Note that the animal-sense half of "make no noise" is already done by the data
mod, and it is the half that matters — the mod stops animals reacting at all,
where the code patch only removes the sound cue.

---

## Install

```bash
cd offline-tool\trainer
python install.py
python install.py --status
python install.py --uninstall
```

Copies the package to `game\py\trainer\` and appends a guarded import to
`gui_manager.py`, backed up to `gui_manager.py.orig` and restored byte for
byte on uninstall.

## Controls

Bound within the seven keys the engine provides.

| Key | Action |
|---|---|
| **UP + DOWN together** | open / close the menu |
| `UP` / `DOWN` | move the selection |
| `ENTER`, `LEFT`, `RIGHT` | toggle the selected entry |
| `ESCAPE` | close the menu |

A chord rather than a single key because none of the seven is free — arrows
are unbound in theHunter's defaults, but a bare `UP` would still be stolen
from the game. Arrows only reach the menu while it is open.

Fly is a menu entry. "Disable everything" is the last entry. Rebindable in
`config.json`, within those seven names.

The helper is not bound by this and uses `F1`–`F8`, `F12` and Insert.

Log: `game\py\trainer\trainer.log`, mirrored into the engine's `debug.log`.

---

## The signature tool

`trainer/tools/find_signatures.py` — Python 3, offline, reads the `.exe`.

The client shipped **with its debug logging intact**, so hundreds of
`CClass::Method` strings survive in `.rdata` and each is referenced by the
function that logs it. Cross-referencing them turns an anonymous 9 MB `.text`
into a labelled map: **402 symbols across 555 functions**.

```bash
python find_signatures.py --symbols
python find_signatures.py --find CPlayer
python find_signatures.py --disasm "CPlayer::Update"
python find_signatures.py --skip "CPlayer::SetWobbleByWeaponSkill"
python validate_signatures.py
```

`--skip` finds the function, grows a pattern until it is unique, and reads the
function's **own** return encoding from its epilogue — `C3` where the caller
cleans the stack, `C2 imm16` where the callee pops arguments. Patching an
entry with a bare `C3` without checking is how a trainer corrupts a
`__stdcall` frame and crashes somewhere unrelated three frames later.

It does not invent struct offsets. `--disasm` lists the `this+offset` accesses
a named function makes, which narrows them, but confirming one means watching
a live process.

Useful entry points already mapped:

```
CPlayer::Update                              0x0052FDB0
CPlayer::SetWobbleByWeaponSkill              0x00535A30
CPlayerSounds::UpdateVegetationSounds        0x007A1020
CCreatureManager::Update                     0x007CC510
CCameraControlManager::ChangeController      0x006BA590
CAnimalPopulationManager::SetupPopulations   0x0067CB40
CGameStateRun::Update                        0x004C8CA0
```

---

## The external helper

`trainer/helper.py` — runs beside the game on a normal Python 3 and does what
the client's trimmed interpreter cannot.

```bash
cd offline-tool\trainer
python helper.py --list      # candidate processes
python helper.py --status    # attach, resolve signatures, report, exit
python helper.py             # attach and run
```

It opens a handle with `OpenProcess` and uses `ReadProcessMemory` /
`WriteProcessMemory` from outside. **Nothing is injected** — no module is
loaded into the client, so the `suspicious_dll` field it reports to the
backend stays honest.

`F1`–`F8` toggle features, `F12` turns everything off, `Ctrl-C` quits. Keys
only register while theHunter has the foreground window, checked against the
attached pid — otherwise a global hotkey would fire while you were typing in
another window.

Every exit path restores patched bytes, including `Ctrl-C` and the game
exiting underneath it. Leaving patched bytes in a live process is the one
failure mode worth being paranoid about.

### It shares the trainer's code

`mem.py` now has two backends behind one API — in-process and remote — so the
feature, signature and patch code is identical in both places. `mem.attach()`
is the only difference. `hotkeys.set_backend("keyboard")` swaps the seven-key
limit for the full keyboard.

### Implementation status

`No weapon sway` and `Make no noise` have patch implementations and uniquely
matching signatures in the inspected client. This verifies pattern matching,
not the resulting behavior in a running game. Validate them in offline play.

Everything else — aimbot, fast movement, magazine ammo, rapid fire, no reload,
instant aim — needs struct offsets that are not in `signatures.json` and are
not recoverable from the binary. They report as unavailable with the reason,
in the helper exactly as in the menu. Filling one in means watching the value
change in a live session; `find_signatures.py --disasm` narrows the candidates.

### Verification

```bash
python tools/test_remote.py
```

Attaches to the running Python's own pid and exercises the whole cross-process
layer — module enumeration, `VirtualQueryEx`, reads, writes, typed accessors,
AOB scanning with wildcards, and patch apply / conflict-refusal / restore.
All 24 checks pass. It cannot tell you whether a *signature* is right for the
game — that needs the game — but it proves a correct one would be found,
patched and restored properly.

Division of labour: the in-game trainer owns the engine-command features
(free-fly, stances, HUD) because those must run inside; the helper owns
everything needing memory. They are independent and can run together.

---

## Network and multiplayer

I built the LAN/offline side and left live-server multiplayer alone. The
official servers run until 11 November 2026 with real players on them, and
that is the one item whose effect lands entirely on someone who did not ask
for it.

`Unlocker.Options.lan` already rewrites the snapshot's `network` block
(`singleplayer`, `host`, `ip`, `max_players`, `user_id`) into a LAN session.
The toolkit's own priority list has the multiplayer capture as item 2 and it
is time-critical: the HTTP matchmaking API comes free during an authenticated
recording session, while the peer sync is RakNet over UDP 32303 with NAT
punch-through, so it needs a parallel Wireshark capture. That capture is what
a LAN co-op reimplementation would be built from.

---

## Reversibility

* `gui_manager.py` — pristine `.orig`, restored byte for byte.
* Code patches — record the bytes actually present, restore those; two
  features cannot patch the same address.
* The snapshot — every build restarts from the pristine capture, so unticking
  a mod genuinely removes it. `--restore` returns the original.

Every per-frame entry point is wrapped: a feature that throws is disabled and
logged rather than taking the engine's GUI update down. `GuiManager` already
disables any window whose update throws, so a bug in the menu costs the menu.
