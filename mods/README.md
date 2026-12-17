# Mods

Everything the game knows about your account arrives in **one JSON document**,
and this emulator is the only thing that will ever send it again. So a mod is
just a list of edits to that document, applied on the way out:

```
captured snapshot  ->  unlock options  ->  mods  ->  what the game sees
```

Your captured original is never touched. A broken mod costs you a tick-box,
not your profile.

Enabled mods now apply as a single transaction: a validation error, missing
required target, failed precondition, or operation with the wrong type aborts
the update. The served profile stays unchanged. Errors name the mod, patch
number, and path. Preview before applying, especially with a different reserve.

## Preview and validate

In the Java tool choose **Mods... → Preview current profile**. This previews
the same selected unlock options, reserve and enabled mods as **Apply to profile**,
starting from the captured original. It creates no files. Each patch reports
its matched target count; optional paths with no matches are reported as skipped.

From the toolkit directory, with Java on PATH:

```bat
java -cp java\bin offline.App --check-mods
java -cp java\bin offline.App --apply-mods
```

Both accept an optional snapshot filename. They use its `.orig` sibling when
present. `--check-mods` writes nothing and exits 1 on failure. `--apply-mods`
rebuilds from that original with enabled mods only, without the default unlocks.
Neither command compounds edits across repeated runs. The GUI preview also
includes your selected profile options; the CLI preview tests mods alone.

## Manifest API v1

Existing manifests remain supported with defaults: folder/filename as `id`,
API 1, version `1.0.0`, priority 0, and enabled unless explicitly false.
Distribute new mods disabled so the player can opt in. Example:

```json
{
  "$schema": "../mod.schema.json",
  "apiVersion": 1,
  "id": "community.moose",
  "version": "1.0.0",
  "name": "More moose",
  "enabled": false,
  "priority": 10,
  "requires": [],
  "loadAfter": [],
  "conflicts": [],
  "patches": [
    {"op": "scale", "path": "populations[animal=moose].groups[*].males", "value": 2, "optional": true}
  ]
}
```

`requires` lists enabled mod IDs that must load first. `loadAfter` orders mods
when the named mods are enabled; absent names are ignored. `conflicts` rejects
the combination if any listed ID is enabled. Duplicate enabled IDs, missing
requirements and dependency cycles fail validation. Among mods ready to load,
lower priority runs first, then IDs sort lexicographically (case-sensitive).
Version is descriptive metadata; dependency version ranges are not supported.

An invalid manifest stays visible in **Mods...**. A readable manifest explicitly
disabled with `false` can be left installed despite validation errors. Unreadable
JSON cannot reliably declare itself disabled: fix it or move it outside `mods`.
Loose `.json` files are mods too; `*.schema.json` files are excluded.

The [editor schema](mod.schema.json) provides field/type help. Runtime validation
also checks path grammar, dependencies and the actual snapshot. Mods contain
data operations only; this API does not execute Java, Python or JavaScript.

## Making one

A mod is a folder with a `mod.json` in it:

```json
{
  "name": "More moose",
  "description": "Doubles the moose on this reserve",
  "author": "you",
  "enabled": true,
  "patches": [
    { "op": "scale", "path": "populations[animal=moose].groups[*].males",   "value": 2 },
    { "op": "scale", "path": "populations[animal=moose].groups[*].females", "value": 2 }
  ]
}
```

Turn it on or off with the tick boxes under **Mods → Choose...** in the player
window (or set `"enabled"` by hand). **Play** rebuilds the served profile with
the enabled mods every time; in Advanced tools, **Apply to profile** does it.

### Paths

Dotted, with four kinds of index:

| | |
|---|---|
| `wallet.em` | a field |
| `populations[3].animal` | the fourth element |
| `populations[animal=moose]` | every element whose `animal` field is `moose` |
| `populations[reserve!=-1]` | every element whose `reserve` is absent or not `-1` (skips the dog breeds) |
| `populations[*].groups[*].males` | every element, fanned out |

Filter values compare as text, so numbers work: `inventory.infos[item_id=5]`,
`inventory.infos[cat=3]` (ammunition).

> **The most common mistake: `set` on a wildcard.** `set` *creates* the final
> field when it is missing. `inventory.infos[*].ammo_velocity` with `set`
> therefore gives a bullet speed to all ~450 item definitions - binoculars,
> jackets, callers - not just to the 18 that are ammunition. The shipped
> trainer mods did exactly this until 1.1.0. To change only what exists, use
> `scale` (it never creates fields; `"value": 0` zeroes, `2` doubles), or
> narrow the path with a filter such as `[cat=3]`. The player window's preview
> and `--check-mods` print each patch's target count: if it is far larger than
> the number of things you meant, the path is too wide.

### Operations

| op | what it does |
|---|---|
| `set` | replace the value outright |
| `merge` | copy the given fields over an existing object |
| `scale` | multiply a number by the value (integers stay integers) |
| `add` | append to a list |
| `remove` | delete a key, or the matching list elements |
| `test` | require the current value to equal `value`, or abort without saving |

`set` can add a missing final object field, but cannot create missing parent
objects or out-of-range list slots. `add` requires an existing list. `merge`
requires two objects and is shallow. `scale` requires numeric targets; integral
results round to the nearest integer (ties toward positive infinity) and overflow
fails. `test` compares JSON values including their types (integer and decimal
numbers are distinct). Patch values are copied independently for each target.

Use `"optional": true` only for patches that may legitimately match no targets,
such as a species absent from a reserve. It does not suppress invalid syntax,
wrong types, or a failed `test`. A wildcard/filter reports the number of branches
that matched; it does not require every branch to contain the remaining path.
Use explicit `test` patches when you need stronger compatibility guarantees.

Patches run in manifest order. All matching filter elements are edited.
Overwriting the same resolved target in different mods emits a warning; the
later mod wins. This warning is best effort: it does not detect parent/child
overlaps or track element identities after structural list edits. Declare known
incompatibilities with `conflicts` and ordering with `requires`/`loadAfter`.

## What you can reach — and what you will actually notice

Anything the server used to tell the client. The connect handler in
`theHunter.exe` (game_version 2026081804, around `0x009D73FC`) splits the reply
into 29 named blocks and hands each to its own parser, so these are real
levers, not leftovers. Addresses are for that build, found by disassembly on
7 October 2026:

| Block | Read by | What changing it does in game |
|---|---|---|
| `inventory.infos[]` | item parser `0x004FA980` | Names, descriptions, weight, `fitItems` (which ammo and scopes fit), **and all ballistics**: `ammo_velocity`, `max_bullet_spread`, `drag_coefficient`, `wounding_factor`, `penetration_factor`, ... |
| `items_locale[]` | its own parser | **The names shown on screen.** Rename an item here as well as in `infos`, or nothing visible changes. |
| `populations[].groups[]` | `0x00501880` | Head counts on the whole reserve. This fills the population table; it does **not** raise how many animals the engine spawns near you at once. A ×8 test created ~180 animal records instead of ~50, yet only two spawned near the player in four minutes. |
| `populations[].random_groups` | `0x00501BA7` | Herd composition: how many are in a herd when one does spawn. This is the spawning lever you can see. |
| `global.{hearing,smell,vision}[i]` | stored; read at animal creation (`0x0068A400` → `0x004FF1E0`) | Each animal's sense multiplier = value × 0.01. Stock is 100 (×1.0). One entry per species - dogs included. |
| `species[].ai.*_threat_incr` | `hunter_ai_params::get_*_threat_incr` | How fast a noticed cue becomes alarm. |
| `inventory.items[]` | item parser | What you own. |
| `ingame_store[]`, `spawn_licenses[]`, `wallet`, `account`, `expedition` | their parsers | Prices, licences, money, membership, where you start. |

Only the reserve you start on has populations to change: a reserve's animals
come with its saved world (Reserve picker in the player window).

## What you cannot reach

Anything inside `game\archives\*.arc`: **3D models, textures, sounds and
animations**. The client loads those itself and the server never saw them. So
a "custom weapon" here is a genuinely custom weapon — renamed, re-described,
re-statted, different ammo and scope compatibility, different weight — that
**reuses an existing model**. It is not a new mesh. Weapon *sway* and footstep
sounds are code, not data; see TRAINER.md for the located patch sites.

Adding a new mesh means writing into the archives. The format is decoded in
[PROTOCOL.md](../PROTOCOL.md) section 1 (the read side works; nobody has done
the write side). That is the next frontier if someone wants it.

One consequence worth knowing: `item_id` is the identity the engine keys off.
Point a custom item at an `item_id` the game already has and everything
renders. Invent a fresh one and the client has nothing to draw.

## Examples

Release packages ship every mod disabled. Your installed copies keep their
current enabled flags. Copy one and edit it.

- **`example-spawn-rates/`** — doubles every wild population; shows `scale`
  and the `[reserve!=-1]` filter.
- **`example-custom-weapon/`** — "The Kept Rifle": renames the .243 in both
  `infos` and `items_locale`, lightens it, and lets it take the long-range and
  Anschutz scopes. Shows `merge` with an `[item_id=5]` filter.
- **`trainer-animal-spawning/`** — ×3 animals, herds about twice as big.
- **`trainer-ballistics/`** — perfect accuracy, flat fast trajectory, ×3 hitting
  power, all with `scale` so only real ammunition changes.
- **`trainer-no-noise/`** — animals can't hear, smell or see you.

All five were rewritten in 1.1.0 (7 October 2026) after an audit found that
1.0.0 stamped fields onto every item, nerfed most ammunition (a flat 100 where
real wounding values reach 4,200), forced polar bears into herds of 30, and
renamed the rifle only where the name is never displayed.

## A warning about images

Item and species art is **not shipped with the game** — it comes from
`static.thehunter.com`, which goes away on 11 November 2026. A custom item that
points at a new `image` name will show a blank frame unless the file exists in
`data\static\`. See the README's asset-mirroring section; this is the most
time-critical preservation job left.
