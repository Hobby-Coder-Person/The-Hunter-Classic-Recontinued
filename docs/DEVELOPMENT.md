# Development review and preservation roadmap

This review is based on the Java source and local data on 19 September 2026.
The original README records an earlier successful offline hunt. This development
pass verifies code and profile operations; it does not independently establish
end-to-end gameplay, multiplayer, or future server availability.

## Implemented in this pass

- Transactional data mod API v1, strict manifest validation, IDs and descriptive
  versions, dependency/load ordering, declared conflicts, and overlap warnings.
- Correct list editing by index, including duplicates and reverse-order removal.
  No shared mutable patch values between targets or successive applications.
- Required targets, optional no-match patches, type checking, exact integer
  scaling with overflow detection, and `test` preconditions.
- GUI preview using the selected profile/reserve options, plus `--check-mods`
  and `--apply-mods` for authors and automated checks.
- JSON parser rejects malformed numbers, duplicate keys, unterminated strings,
  raw control characters and non-finite numbers instead of silently accepting
  ambiguous input. Large integers outside signed 64-bit range are rejected.
- Java 8 compatible production build, standalone regression tests using
  synthetic profiles, and a release builder that compiles in a clean directory.
- First-run launcher restores its working directory after compilation; build
  scripts preserve the compiler exit code.
- Source examples no longer contain a captured player identity/address;
  local session tokens are generated per process.

The source tree is not a Git checkout. A source backup was made in the current
user's temporary directory before edits. Neither personal snapshot was applied
or restored during development; only read-only validation used the real profile.

## Verified checks

Run `java\test.cmd` from any working directory. It builds and runs the standalone
regression suite; no game, official API, certificate installation or hosts-file
changes are involved. Tests cover positional list operations, rollback, dependency
and conflict errors, validation, preview, repeatable rebuilds and exact restoration.
The capture suite additionally covers journal schema 3 with headers, the
loopback TCP table that attributes a request to a window, and the netlog
reader: field extraction, redaction and the midnight rollover a hunt that
runs past UTC midnight depends on. All of it runs on synthetic input.

For your own captured data, run from the toolkit directory:

```bat
java -cp java\bin offline.App --check-mods
```

Use **Mods... → Preview current profile** to include GUI-selected profile options
and a captured reserve. A successful preview establishes JSON compatibility only;
it cannot prove that an engine recognizes a changed item definition.

## Build a distribution

```powershell
.\scripts\package_release.ps1 -Javac 'C:\path\to\jdk\bin\javac.exe'
```

The default output is `dist\thehunter-offline-toolkit.zip`; specify `-OutputPath`
for a different filename. An existing output is never overwritten. The builder
uses an explicit file allowlist, compiles fresh Java 8 compatible classes, and
runs the regression suite before creating a ZIP. It includes source, tests,
documentation, setup scripts and disabled example mods. It excludes game files,
profile data, logs, captures, reserve packs, mirrored assets and generated keys
or certificates. Your installed example enabled flags are not changed.

This is a development toolkit package, not a self-contained game or a verified
public release. A recipient still needs their installed game, Java, their own
captured data and locally generated certificates. No upload/publishing occurs.

## Remaining work, in priority order

**Player priority as of 20 September: preservation first.** Defer progression
implementation and further ammo/harvest testing. Preserve the available server
content and raw responses now, then build offline behavior later. The new
`LiveCatalog` helper captures documented catalogue reads and locale bundles;
`Preservation` discovers their additional assets, including tutorial scenarios.
See PRESERVATION.md for coverage, commands and unresolved inputs.

1. **Preserve missing inputs.** All twelve reserve worlds are captured and
   watcher-verified (see [PRESERVATION.md](PRESERVATION.md)); asset mirroring
   is bounded by discoverable references, and `localization/client.blz` remains
   404 on both known hosts. Still open here: in-client verification that each
   newly captured reserve actually loads offline, and any assets only a real
   gameplay session would reveal. Retain original bytes and checksums
   separately from modded profiles.
2. **Implement saved progression from observed protocol.**
   *Partly done, 27 September 2026.* `SessionState` now persists the one
   pairing whose both directions are observed: the client reports
   `xpos/ypos/zpos`, `time_of_day` and `weather` on every heartbeat, and
   `expedition.x/y/z` plus `start_time`/`weather` in the connect snapshot is
   where it appears. Quit and relaunch now resumes in place. Verified end to
   end against a running emulator and the real profile: connect at
   -3885/323/-7707, heartbeat from -5120/388/-9044, reconnect spawns at
   -5120/388/-9044 at the reported time and weather, and the profile on disk
   is byte-identical afterwards - the overlay is applied when serving, never
   written back. Positions are keyed by lodge, because restoring one
   reserve's coordinates into another puts the player inside terrain.

   The disconnect summary (`animals_killed`, `animals_spotted`,
   `animals_tracked`, `distance_travelled`, `shots_fired`, `shots_hit`) is
   recorded into `data/session-state.json` and accumulated across sessions,
   but **not** fed back: no observed connect field is known to carry it, and
   writing a guess into `user_stats` would corrupt a real profile. Inventory,
   ammunition and harvests remain unsaved for the same reason.

   Still open below.

   **Original entry.** `EmuServer.routeApi`
   returns generic success for many writes; gameserver heartbeats return the
   captured snapshot. Neither records inventory changes, ammunition consumption,
   harvests or earned progress into durable game state. Request transcripts are
   investigation material, not a save system. Decode captured requests and
   establish accepted response shapes before adding transactional local storage,
   reconnect/replay handling and tests for duplicate requests. The post-campaign
   audit now confirms the 30 existing-item slot assignments persisted in all
   later official profiles; the six changed slots and literal `null` reply
   provide a narrow, evidence-backed starting point. Cloning remains unverified.
   Shot events exist, but the archived profiles show no unit deltas, so ammo
   rules required a controlled gameplay capture. That test now records the
   player's 10 → 9 inventory observation, but the next official profile returns
   the same stack at 10 units. Replenishment versus exit/save behavior remains
   unresolved; do not add a permanent decrement rule from this observation.
   See PRESERVATION.md's audit and controlled-test results.
   Do not equate
   `200 {"err":0}` with a successful persistent save.
3. **Verify every gameplay path.** On a copy of an installation, test launch,
   reserve entry, inventory moves, weapon/ammo use, harvest, quit/restart and
   restoration with network access unavailable. Repeat with and without mods.
   Record the client build, reserve and actual result. LAN and the client's
   experimental local environment remain unverified.
4. **Extend recorder coverage in the client.** Listeners now default to loopback,
   journal v3 preserves request/response bytes in base64 together with the
   request and response headers, and explicit live mode forwards to official
   servers without retrying writes. Synthetic tests and an official image GET
   pass; official connect profiles and heartbeats from all twelve reserves now
   verify the recording path. Each record now also carries `peer`, `clientPid`
   and `clientProcess`, so launcher traffic can be told from game-window
   traffic — the two embed the same CEF build and are otherwise identical on
   the wire. Attribution is advisory: a connection that opened and closed
   between two one-second TCP-table refreshes has none, and records written
   before 20 September 2026 have none at all. Controlled ammo and harvest
   captures still need the player. See
   [PRESERVATION.md](PRESERVATION.md) for the actual workflow and limitations.

5. **Record and decode the peer-to-peer stream.** The window titled *theHunter*
   is `game\theHunter.exe`, and only two of its three transports reach the
   recorder. Its embedded CEF and its native WinHTTP both speak HTTPS to the
   redirected hosts; the hunt itself is RakNet over **UDP 32303**, with
   `punchthrough.thehunter.com:9090` for NAT traversal, and the hosts file and
   the loopback listener cannot see either. A live join on 20 September 2026
   confirmed the path and settled the `singleplayer` question — `Max
   connections: 2`, against `0` in the solo capture. See PROTOCOL.md section 6.

   `java\capture.cmd` opens the capture console, which drives all of this
   from one window and shows, while a hunt is running, whether anything is
   recording its peer traffic. Underneath it,
   `scripts\capture_udp.cmd` records both ports with `pktmon` (ships with
   Windows, needs Administrator) and converts to pcapng.
   `scripts\decode_udp.py` decodes one: the RakNet framing is solved and
   verified against six of RakNet's own published message numbers, so what
   remains is message **bodies**, not framing. Start with
   `ID_REPLICA_MANAGER_SERIALIZE` (id 41), which is 83% of the session. `offline.App --timeline` merges the engine's own
   `.netlog` with the HTTP journal, which gives the session's shape — peers,
   handshake, state machine, and the name of every message the engine handled —
   but the netlog carries no bytes.

   Start with `Dropped message of type 186` and `187`: two fixed-size families,
   hundreds per session, dropped by the client's own dispatch and by far the
   bulk of what is on the wire. Turning those numbers into names needs the
   dispatch switch disassembled; the 70-entry name table is in the executable
   at file offset `0xa5da1c` but nothing yet ties an index to a name.

   This matters beyond multiplayer. `ID_GAME_ADD_ITEMS`, `ID_GAME_PLAYER_DEATH`
   and the trophy-lodge messages are in that table, so if inventory changes
   travel peer to peer rather than to the API, no amount of HTTP capture will
   ever show them — which would explain the unresolved ammunition result in
   item 2.

6. **Extend the mod boundary only with engine evidence.** The implemented API
   edits the connect document. Models, maps, animation and other archive content
   need a separate verified asset pipeline. No mesh importer, archive writer or
   general executable plugin API exists yet. Promised official updates cannot
   be reconstructed from promises alone; they need concrete specifications or
   independently implemented content.

New contributors should begin with the mod guide and regression suite. Keep
protocol claims tagged as observed, inferred, or unverified in `PROTOCOL.md`.
# Release review — 22 September 2026

Preservation remains the priority. The current local audit verifies 21 official
profiles, all 12 reserve packs and receipts, 4,371 mirrored assets, 67 catalogue
responses, 26 cached JSON files and the 84-file standalone installer. Run
`python scripts/audit_preservation.py --client-package` to repeat it without
network or gameplay. An integrity pass is not a completeness claim.

`scripts/package_release.ps1` now requires a JDK (`-Javac`) and Python 3
(`-Python`), tests the staged Java/capture files, runs seven audit tests and the
trainer harnesses in a separate copy, includes trainer source and disabled data
mods, and writes a SHA-256 sidecar. Runtime trainer settings/captures and private
game content stay out. Backup coverage includes trainer work and `java/capture.cmd`.

The active snapshot has been modified since the capture campaign; its original
remains intact. Do not restore or rebuild it just to run an audit. The current
Whitehart pack selects lodge 0; the earlier watcher receipt documents lodge 1.
Native localization source, tutorial replacements, further account-screen
responses and a host-with-peer UDP session still need evidence. Manual gameplay
or sign-in requires stopping for the owner; progression experiments are deferred.

# Player overhaul — 7 October 2026

Goal: someone who has never seen a hosts file can download one zip and play.
The emulator, capture, profile and mod logic are unchanged; a new layer drives
them. Source backup before the change: `private-backups/source-before-player-overhaul-2026-10-07/`.

New classes:

- `PlayerApp` — the default window (`App` with no arguments). Status line with
  one contextual fix button, Play, hunter/reserve/gear/mods choices, a dated
  shutdown banner, undo, problem report, Advanced tools (the old window, sharing
  this window's `EmuServer`; `App --advanced` opens it alone).
- `CertGen` — CA + server certificate in pure Java (hand-written DER, standard
  `Signature`/`KeyStore`). Same names, sizes and 100-year validity as
  `certs\regenerate.cmd`; the CA private key is discarded after signing.
- `HostsFile` — the hosts block in Java. Removes only exact toolkit names,
  marker blocks and old `ECHO is off.` lines (the scripts matched substrings);
  idempotent; keeps line endings; refuses a write that would lose foreign lines.
- `SystemSetup` — re-launches the app elevated and hidden with
  `--system-setup offline|local|live|off --result FILE`. The child writes hosts,
  adds/removes the CA in the **machine** root store (no per-user security
  dialog), flushes DNS. Exit 1223 = permission declined. Both stores count as
  trusted, so older per-user installs keep working.
- `Settings` (`data/player-settings.properties`) — choices persist; the
  Advanced window's Apply writes the same file, so both windows agree.
- `Profiles` — starter hunter (copied once to `data/profiles/starter.json`) plus
  the newest live capture per account. `use()` makes one the `.orig`, backing up
  the previous original.
- `GameLauncher` — the launch/watch code formerly in `App`, shared.
- `CaptureWizard` — the live campaign: `HostsFile.Mode.LIVE` + in-process
  recorder; after one Steam sign-in, `LiveLaunch.launchReserve` +
  `CaptureWatch.verify` per missing reserve, stopping at the first failure.
- `Brand` — name, version, shutdown date, colours, drawn icon, `.ico` writer.

Behaviour changes worth knowing:

- Legacy TLS (1.0/1.1, loopback only) is now on by default in every mode, not
  just `record_live.cmd`: the game's Chromium 25 cannot do TLS 1.2.
- `Setup.home()` resolves the toolkit folder from `-Doffline.home`, then
  `jpackage.app-path`, then the working directory.
- `LiveLaunch.main`/`CaptureWatch.main` now delegate to `check`,
  `launchReserve` and `verify`, which the wizard calls directly.
- `hosts_off.cmd` fell through into its failure branch after succeeding and
  printed "FAILED"; fixed (verified against a temp hosts copy).

Tests: `PlayerTests` (13 groups) — certificate chain/SANs/validity, TLS 1.0–1.3
handshakes against `EmuServer` with a client trusting only `ca.crt`, hosts
rewrite cases, settings, profiles, mod switch, elevation quoting, icon, launch
argument. `java\test.cmd` runs it after the other four suites.

Packaging: `scripts\package_player.ps1` compiles with `--release 8`, runs all five
suites, builds a jar, writes the icon, computes modules with `jdeps`, runs
`jpackage --type app-image`, copies an allowlist (guide, docs, disabled example
mods, setup scripts), smoke-tests `--make-certs` with the packaged runtime and
deletes the result, then zips. On 7 October the packaged exe was also checked
by hand: `--serve` on spare ports answered TLS 1.0, 1.1 and 1.2
(`TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA` for the old protocols) for a client
trusting only the generated CA.

Not yet verified, and needs the owner at the PC:

1. The elevated setup on a real machine (UAC prompt, machine-store CA, hosts).
2. A full hunt started from the new Play button.
3. The wizard's recording → Steam → automatic visits → finish loop. Each piece
   is the previously verified code path, but not this sequence from the UI.
4. The packaged exe on a second PC without Java or the JDK installed.

# Mods audit — 7 October 2026

Reported: "none of the mods work". Findings, by disassembly of theHunter.exe
(game_version 2026081804) and the 22 September offline journal/netlog:

- The pipeline works. The one offline modded session's journalled connect reply
  carried every mod value, and the engine consumes those blocks: the connect
  handler (~`0x009D73FC`) splits 29 blocks; `inventory` → item parser
  `0x004FA980` (all ballistics), `populations` → `0x00501880`/`0x00501BA7`,
  `global` and `species` are stored and read later (`0x004FF1E0` from animal
  setup `0x0068A400`: sense multiplier = value × 0.01; threat getters
  `0x009D3F50`–`0x009D40C9`). `game\json_*.json` are debug dumps written by
  `0x009D1D20`, not inputs.
- The mods' data was wrong: wildcard `set` created fields on ~450 items;
  ballistics *set* wounding/penetration to 100 (real 28–4200 / 17–700, i.e. a
  nerf); spawning forced every species (polar bear 0/0/0, fox 1) into herds of
  6–30 and rescaled the dog breeds; no-noise zeroed a bait cooldown on every
  item; the custom weapon renamed only `infos` (screen names come from
  `items_locale`) and its `fitItems` equalled the original.
- Head count is the wrong spawning lever: ×8 produced ~180 animal records
  (vs ~50) but two near-player spawns in four minutes. Herd size
  (`random_groups`) is what the player sees.

Changes: all five mods rewritten as 1.1.0 using `scale`/filters (no field
creation); new `[key!=value]` selector in `Mods`; `PlayerTests` guards the
shipped mods against field creation, dog/loner rescaling and non-ammo edits.
Also fixed in `EmuServer`: JSON replies now carry
`Access-Control-Allow-Origin: *` (official behaviour; without it every
in-game inventory move was blocked, see `game\debug.log`), and
`move_multiple2` returns the observed literal `null` instead of `{"err":0}`.

Still unverified in game: the visible effect of each 1.1.0 mod, and whether the
`[client+8]` check in `0x004FF1E0` ever skips the sense multipliers offline.

# Launcher features and hunting assist — 7 October 2026

Graphics (`GfxOptions`): passed as the client's own launch switches, never by
editing `TheHunterSettings_*.cfg`. The switch table is the client's `/h` help at
`0x00E578BC`. One undocumented switch, `/animal_spawn_dist=n` (parser
`0x00402155`): n must be 1 or 2 and indexes the float table `0x00E56F30`
= {200, 250, 300, 20}, so 250 m / 300 m; 200 m is the default. Current values
are read back from the netlog line `fullscreen:%s. w:%d h%d, msaa:%d, ...`.
`GameLauncher.safeSwitch` keeps anything but `/name[=digits]` away from cmd.exe.

Hunt options: `EmuServer.setHuntStart` sets `expedition.start_time` (minutes
after midnight) and `weather` after the resume overlay. Only weather 0 is
offered: values 0/2/3/4 occur in heartbeats but no build or catalogue names them.

In-game trainer: `TrainerInstall` is a byte-exact Java port of
`trainer/install.py` (verified with `cmp` against the Python result and the
installed copy). Other additions: `Backup` (data + mods zip, no certs/logs),
desktop shortcut, single-instance lock (`data/.launcher.lock`), and a status
line for enabled mods that declare a conflict.

Hunting assist (`assist/hunter_assist.c`, `AssistDialog`): an external, read-only
helper - ReadProcessMemory, a click-through layered overlay, and SendInput mouse
moves; nothing is written to the game. Objects are found by RTTI vtables
(recovered with a COL/TypeDescriptor scan; `CAnimalCharacter` 0x00E7D294 and its
six subclasses, `CDogCharacter` excluded, `CCharacter` 0x00E88D74,
`CCameraObject` 0x00E7CEB4). Field offsets are calibrated at run time: the
emulator writes each heartbeat's xpos/ypos/zpos to `logs/assist-position.txt`,
the hunter object is searched for it (direct or one pointer hop) and the
layout is cross-voted by the animals; the camera is the orthonormal 4x4 at the
hunter's eye; the projection is the perspective matrix whose aspect matches the
window. Aim gain (mouse counts per radian) is learned from the camera's actual
turn. `--probe` reports all of it without drawing or moving.

Offline-only gate: AssistDialog requires a running theHunter.exe whose command
line carries this launcher's `EmuServer.SESSION_ID`, the emulator serving
offline (not live), and hosts in OFFLINE/LOCAL mode; the helper independently
refuses unless the hosts file sends gameserver.thehunter.com to 127.0.0.1.

NOT YET VERIFIED against a running game: the calibration (position path,
camera, projection), overlay alignment and aim. Next step: start a hunt and run
"Check only" (`--probe`).
