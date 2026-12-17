# theHunter Classic — protocol and client internals

Everything here was derived from the shipped client on a machine that owns the
game: string tables and x86 disassembly of `theHunter.exe` (32-bit), the
in-game UI's JavaScript bundle extracted from `game\archives\pc11.arc`, the
cached `game\json_*.json` server responses, and the request logs of a live
session.

Addresses are file VAs for `theHunter.exe`, `game_version 2026081804`,
`exe_version 4891505`. They will differ in other builds; the *shapes* will not.

---

## 1. The archive format (`.tab` / `.arc`)

Needed to read the in-game UI, which is where most of the web API lives.

```
file.tab:  u32 alignment (0x800)
           then N entries of 16 bytes:
               u32 nameHash        (unknown hash; names are not stored)
               u32 offset          into the matching .arc
               u32 size
               u32 reserved (0)
```

`N = (filesize - 4) / 16`. Entries are stored in ascending offset order, each
padded up to the alignment. Contents are a mix of raw files and zlib streams
(`78 01`): DDS textures, XML, bitmaps, and — stored **uncompressed** — the UI
bundle.

The in-game UI (`http://webgui/index.html`, a CEF app) lives in
`pc11.arc`. On this build, two ~1.9 MB RequireJS bundles:

| arc | hash | offset | size |
|---|---|---|---|
| pc11 | `e1169efe` | 261,775,360 | 1,955,888 |
| pc11 | `8eae8c7a` | 263,733,248 | 1,890,630 |

Extract with the table above; they are plain minified JavaScript.

---

## 2. The environment selector — and the client's own local mode

**This is the most useful thing in this document.**

A single global, `0x0105847C`, holds the environment:

| value | environment | config file | cache folder |
|---|---|---|---|
| 1 | dev | `dev.cfg` | `theHunter\cache_dev` |
| 2 | beta | `beta.cfg` | `theHunter\cache_beta` |
| 3 | live | `live.cfg` | `theHunter\cache` |
| **0** | **local** | **`local.cfg`** | **`theHunter\cache_local`** |

It is set by substring search, at `0x00404D49`–`0x00404DB0`:

```
find("thehunterdev")  != npos -> 1
find("thehunterbeta") != npos -> 2
find("thehunter")     != npos -> 3
otherwise                     -> 0        ; local
```

and again from `auto_connect.json`'s `server_env` field at
`0x004831FF`–`0x00483270`, with the same fallthrough to **0**.

`0x00404FA0`–`0x00404FCE` then turns that number into the `.cfg` filename,
which is how the table above was read.

### `hunter.isLocal()`

The engine exports a V8 function `isLocal` to the UI (registration at
`0x005D78C5`). Its body, at `0x005D2BE0`:

```
005D2C03  cmp  dword ptr [0x0105847C], 0
005D2C0E  sete al
```

**`hunter.isLocal()` is exactly "the environment is local".**

And the UI branches on it. From the extracted bundle, the inventory sync:

```js
updateServerPositions: function (cb) {
    hunter.isLocal()
        ? (cb && typeof cb == "function" && cb.call())          // local: do nothing
        : $.ajax({ url: "http://api." + s.server + "/v1/Inventory/move_multiple2", ... })
}
```

In local mode the UI **does not call the server at all** — it invokes the
success callback directly. The environment is also compared against `3`
(live) in roughly twenty other places in the engine, which is where telemetry,
crash reporting and store paths are gated.

**Why this matters:** the toolkit has been launching with
`hunt://gameserver.thehunter.com/...`, which contains `thehunter`, so the
client has been running in **live** mode — the strictest one — and the
emulator has had to fake every call live mode makes. A connect URL whose host
does not contain `thehunter` puts the same client into the mode its own
developers used offline.

*Not yet verified in-game.* It is wired into the tool as an opt-in; the
verified live-mode path remains the default.

---

## 3. `auto_connect.json`

The client can start a hunt from a file instead of a `/connect:` URL. With the
`auto_connect` command-line parameter it reads `auto_connect.json`
(`0x00404B7E`, loader at `0x00482AC0`, validation at `0x004832F0` and
`0x00483700`, failure message `"Cannot auto_connect!"`).

Fields read by the parser (strings referenced inside `0x00483100`–`0x00483800`):

```json
{
  "reserve":    9,
  "location":   900,
  "server_env": "live"
}
```

- **`reserve`** — integer. Used as `reserve + 1` (`0x0048315C`) for the
  server-side reserve id, and multiplied by 100 (`imul edi, edi, 0x64` at
  `0x004831AC`) to derive a default `location`.
- **`location`** — the lodge id; defaults to `reserve * 100`.
- **`server_env`** — `"dev"` / `"beta"` / `"live"`; **anything else, including
  omitting it, selects local mode.**

The parser then builds `api.%s` from the environment's domain
(`thehunter.com` / `thehunterbeta.com` / `thehunterdev.com`) and calls
`v1/Launch/dev_start` for a session.

### Reserve ↔ lodge ↔ population numbering

Three numbering schemes exist and they are off by one from each other:

| | |
|---|---|
| engine reserve | `N` — what `netlog` prints as `Loading reserve N` |
| lodge id | `N * 100` — `expedition.lodge` in the snapshot |
| server reserve | `N + 1` — the `reserve` field in `populations[]` |

Confirmed against a live session: `expedition.lodge = 900` → netlog
`Loading reserve 9` → `populations[].reserve = 10`.

The lodge names come from `game\json_locations_descr.json` (147 locations; the
twelve whose `id` is a multiple of 100 are the reserves' main lodges):

| reserve | lodge id | lodge |
|---|---|---|
| 0 | 0 | The Causeway |
| 1 | 100 | Field Lodge |
| 2 | 200 | Highland Lodge |
| 3 | 300 | Trapper's Rest Lodge |
| 4 | 400 | Rittersteinhütte |
| 5 | 500 | Drängstorp |
| 6 | 600 | Whispering Woods Lodge |
| 7 | 700 | Maison du Néant |
| 8 | 800 | Copper Hills |
| 9 | 900 | Afterland Lodge |
| 10 | 1000 | Everfall Lodge |
| 11 | 1100 | Cicada Cove |

**Caveat:** `populations[]` in a snapshot only covers the reserve you were on
when you captured it (plus the dog breeds, at `reserve: -1`). Starting a
different reserve offline may therefore spawn nothing until someone merges
populations from snapshots taken on each reserve. That is a good reason to
capture one snapshot per reserve before 11 November.

---

## 4. The web API surface

`http://api.<domain>/...`, called by the in-game UI. Every endpoint in the
extracted bundle:

**Inventory and store**
```
/v1/Inventory/move_multiple2      POST  mapping, clonedItems, oauth_access_token
/v1/Inventory/buy
/v1/Inventory/buyBundle
/v1/Inventory/activate
/game/user/loadout[/]
```

**Missions**
```
/v1/Mission/missions
/v1/Mission/activate
/v1/Mission/activate_all_available
/v1/Mission/update_favourite
/v1/Mission/update_automatic_activation
/v1/Mission/update_activate_only_favourite
/v1/Mission/update_hide_completed_favourite
/v1/Daily_Mission/get_daily_missions_calendar
```

**Competitions and leaderboards**
```
/v1/Campaign/list_competitions
/v1/Competition/join
/v1/Competition/leave
/v1/Leaderboard/current_personal
/v1/Community_League/community_league_leaderboards
/v1/Page_content/list_competitions
/v1/Page_content/list_previous_competitions
/v1/Page_content/competitions_new
/v1/Page_content/competition_states
/v1/Page_content/competition_community_league_states
/v1/Page_content/list_community_league_competitions
```

**Other**
```
/v1/Application/application_token
/v1/Application/client_application
/v1/Promotion/add
/v1/User/ban_player
```

From the engine (`theHunter.exe` string table), on `apiv2`:

```
/v1/User/jwt
/v1/Launch/dev_start
/api/hunter/v2/StartGame
/api/hunter/v2/ScenarioFlow
/api/hunter/v1/trackShoot
/api/hunter/v1/trackClue
/api/hunter/v1/trackConsumeItem
/api/hunter/v1/trackDogCommand
/api/hunter/v1/trackNameDog
/api/hunter/v1/trackAnimationState
/api/hunter/v1/trackPlayerDeath
```

And the game server itself:

```
POST /json/rgc-01-00/Hunter_GameClient/connect      X-Hun-Session: <session>
POST /json/rgc-01-00/Hunter_GameClient/heartbeat    every 20 s, 360-720 byte body
POST /json/rgc-01-00/Hunter_GameClient/disconnect
```

### Hostnames the client resolves

`gameserver` · `apiv2` · `api` · `www` · `static` · `avatar` · **`map`** ·
`punchthrough`, on `thehunter.com` and `thehunterbeta.com`. `map.thehunter.com`
appears only in the engine's string table and is easy to miss — nothing fails
loudly when it is unreachable.

---

## 5. Other command-line parameters

From the client's own `/h` usage block and the parameter name table:

```
/h /fullscreen /windowed /width=n /height=n /widthFS=n /heightFS=n
/widthW=n /heightW=n /msaa=n /refreshrate=n /vsync=n
/scenecomplexity=n /texturequality=n /shadowquality=n /anisotropic=n
```

Parameter names present in the table but absent from the help text — read
from the binary, semantics inferred from their names and not verified:

```
connect  heartbeat  port  event  lang  version  auto_connect
enable_cache  animal_spawn_dist  ext_audio_mem  load_game
```

`heartbeat` and `animal_spawn_dist` are the interesting ones for offline play.

Other notable strings: `NoSessionId`, `Cannot connect to server!`,
`You must launch the game from www.thehunter.com!`,
`16001 - Invalid Session ID`, `STATUS_HEARTBEAT_FAILED`.

---

## 6. Multiplayer: the network block

The snapshot's `network` block is parsed at `0x009E3995`:

```
push "singleplayer" ; GetBool ; cmp al,0 ; sete al ; mov [ebp+0x18], al   ; stores !singleplayer
push "host"         ; GetInt
push "max_players"  ; GetInt  ; mov [ebp+0x1c], eax
push "clients"      ; array, iterated
```

A live solo session had this structure (identity and address replaced with examples):

```json
"network": { "clients": null, "handle": "OfflineHunter", "host": 1001,
             "ip": "192.0.2.10", "max_players": 8,
             "singleplayer": true, "user_id": 1001 }
```

and the netlog showed

```
Host Ip: 192.0.2.10|0          <- network.ip, formatted at 0x0048A192
My Ip: 192.0.2.10
Host                           <- because network.host == network.user_id
Raknet startup on port 32303. Max connections: 0. Timeout(s): 30
```

`max_players` was 8 but RakNet came up with **Max connections: 0**, so it is
`singleplayer` that closes the session, not the player count. The hunt itself
has always been peer to peer on UDP 32303 — the remote servers never simulated
it — and `punchthrough.thehunter.com` exists only for NAT traversal between
players on different networks, which a LAN does not need.

So the theory is: set `singleplayer: false`, give both machines a `network`
block naming the same `host` user id and the host's LAN `ip`, and the peers
should find each other directly. **Untested.** The tool writes the block; the
netlog's `Max connections:` line is the first thing to look at.

Two machines need **two different players' snapshots** — a `user_id` identifies
a peer, and both ends claiming the same one is unlikely to end well.

### Confirmed by a live multiplayer capture, 20 September 2026

A real join was recorded with the HTTP recorder running: the client joined
another player's public game on reserve 6 and played for several minutes. It
settles the question above.

```
Raknet startup on port 32303. Max connections: 2. Timeout(s): 30
```

**`Max connections: 2`, not 0.** The solo capture in the previous section saw
`Max connections: 0` with `max_players: 8`, so the count was never the thing
closing the session — `singleplayer` is. A second session that evening came up
with three peers in it.

The handshake, in order:

```
FindFirstFreePort port: 32303
UPNP_GetValidIGD                       -> "not recognized as an IGD - res: 3"
Connecting IP: punchthrough.thehunter.com port: 9090
ID_CONNECTION_REQUEST_ACCEPTED from: <punch-ip>|9090
NATPunchthrough IN PROGRESS  - remote guid: <peer guid> remote ip: <peer>|32303
NATPunchthrough SUCCEEDED    - remote guid: <peer guid> remote ip: <peer>|32303
Connecting IP: <peer> port: 32303
DisconnectFromNATPunchthroughServer
ID_CONNECTION_REQUEST_ACCEPTED from: <peer>|32303
ID_GAME_SET_HOST_DATA / Reserve: 6, Time of day: 13.94, Weather time: 276297.06
```

UPnP failed and the connection still succeeded, so the punchthrough server —
**RakNet on UDP 9090, not HTTPS** — did the work. It is dropped the moment the
peer link is up, which is why `punchthrough.thehunter.com` matters only for the
first two seconds of a session.

### The HTTP side of joining

These were captured and are in the journal:

| request | what it carries |
|---|---|
| `POST api/v1/Network/list` | the lobby. Per game: `host` user id, `max_players`, `singleplayer`, `public`, `password`, `hs_min`/`hs_max`, `continent_code`, `country_code`, `start_ts`, and a `clients` array with each player's `handle`, `guid`, `user_id`, `color`, `avatar`, live `x`/`y`/`z` and `hunterscore` |
| `POST api/v1/Launch/join` | form fields `oauth_access_token`, `start`, `loctype` (e.g. `TENT06`), `network_id`, `loadout_id`, `password`. Returns `access_token`, `session`, `refresh_token`, `status: "ok"` |
| `POST gameserver/.../Hunter_GameClient/connect` | the usual snapshot request, with a `g_data` hardware block |

The `guid` in `Network/list` is the **RakNet peer GUID** — the same value the
netlog prints for `ID_CONNECTION_REQUEST_ACCEPTED`. That is the join between the
HTTP lobby and the UDP session, and it is what an offline lobby would have to
mint for itself.

### Three transports, one window

The window titled *theHunter* is `game\theHunter.exe`, and it is not a single
client. It carries its own embedded Chromium — `game\libcef.dll` is present and
the netlog shows it loading `webgui/index.html#loading`, `#pause_menu`, `#fsm` —
so one window produces three streams:

| stream | transport | reaches the recorder? |
|---|---|---|
| in-game UI (pause menu, PDA) | CEF, HTTPS | yes |
| engine session | WinHTTP, HTTPS | yes (`WINHTTP - Connected to server successfully`) |
| **the hunt** | **RakNet, UDP 32303 / 9090** | **no** |

The hosts file and the loopback listener only redirect TCP name resolution, so
the third stream has never been recorded. `scripts\capture_udp.cmd` records it
with `pktmon`; nothing in the toolkit decodes it yet.

### Hosting, captured 20 September 2026

The first host-side session. Everything before it was as a client, which left
the one code path offline play actually has to become — the host — unrecorded.

`Raknet startup on port 32303. Max connections: 8.` That completes the set:

| role | `Max connections` | `singleplayer` |
|---|---|---|
| host of a public game, `max_players=8` | **8** | false |
| client joined to that game | **2** | false |
| solo | **0** | true |

So the host advertises the real ceiling and a client is given a small fixed
allowance — two, not the lobby's eight — which is consistent with the hunt
being peer to peer and a client only ever needing the host plus a margin.

The netlog also prints `Host Ip: <own address>|0` with **port 0** and
`My Ip:` identical, because for a host `network.host == network.user_id`.
A client prints the host's real address and port 32303. That single field is
enough to tell the two roles apart in any capture.

### `POST /v1/Launch/start_mp` — creating the lobby

The counterpart to the client's `/v1/Launch/join`, and the last unknown piece
of the lobby API. URL-encoded form:

```
oauth_access_token=<token>   start=1000        loctype=LODGE
reserve=11                   time=540          name=<handle>'s game
description=                 public_game=1     free_players=1
hs_min=                      hs_max=           password=
max_players=8                loadout_id=0
```

The reply has the same shape as `/join`, including a field the emulator was
not sending:

```json
{"status": "ok", "session": "...", "access_token": "...", "refresh_token": "..."}
```

`EmuServer.routeApi` now includes `"status": "ok"` for any `v1/Launch/` path.

**The lobby is now fully specified on the HTTP side.** Every field
`Network/list` returns maps onto a `start_mp` parameter — `name`,
`description`, `public`, `password`, `hs_min`, `hs_max`, `max_players`, and
`host` from the caller — so an offline lobby can be served end to end:
`start_mp` to create, `Network/list` to browse, `join` to enter.

Note `start=1000` here against `start=321748856` on the client's join, and
`loctype=LODGE` against `TENT06`. A host names a lodge and a spawn slot; a
joining client names the running game's start point.

During the session the engine fetched `apiv2/game/user/<id>/lodges` for both
its own user id and `1024`, all returning `[]`. What 1024 refers to is not
established.

**Still missing: a host session with the packet capture running and someone
actually joining.** This one had neither — no UDP capture was started, and
nobody joined in fourteen minutes, so `ID_REPLICA_MANAGER_CONSTRUCTION` and
the host's serialize stream remain unobserved from the sending side.

---

### The peer stream, decoded — 20 September 2026

A 39 MB pktmon capture of one seven-minute hunt (three players, reserve 6) was
decoded end to end: **38,693 data datagrams, 527,309 messages, zero framing
failures**. `scripts\decode_udp.py` reproduces everything below from the
capture; it is standard-library Python and touches nothing but the file.

**Datagram.** One flags byte, then a 3-byte little-endian datagram number.

```
bit7 valid   bit6 ACK   bit5 NAK   bit4 packet-pair
bit3 continuous-send    bit2 needs-B-and-AS
```

ACKs are about a third of all packets (17,806 of 56,578) and NAKs are rare (29).

**Message.** Bit packed: 3 bits reliability, 1 bit has-split, align to a byte,
then a 16-bit length **in bits**, then the fields the reliability implies.
Those field sizes were measured, not assumed: with one message in a datagram
the bytes left over after the declared length are exactly that header, and the
mode was unambiguous over thousands of samples.

| reliability | extra bytes | fields |
|---|---|---|
| 0 UNRELIABLE | 0 | — |
| 1 UNRELIABLE_SEQUENCED | 7 | ordering channel + index (4), sequencing index (3) |
| 2 RELIABLE | 3 | reliable message number |
| 3 RELIABLE_ORDERED | 7 | reliable message number (3), ordering channel + index (4) |

**The framing is confirmed by RakNet's own numbers.** The decode lands on
`0 ID_CONNECTED_PING`, `3 ID_CONNECTED_PONG`, `16 ID_CONNECTION_REQUEST_ACCEPTED`,
`27 ID_TIMESTAMP`, `40 ID_REPLICA_MANAGER_SCOPE_CHANGE` and
`41 ID_REPLICA_MANAGER_SERIALIZE`, each exactly where RakNet 4 puts it. A wrong
framing does not land on six correct well-known values.

### `ID_TIMESTAMP` is a prefix, and it hides almost everything

`27` is not a message. It is one byte, then **eight bytes of big-endian time**,
then the real message. Miss that and 93% of the session looks like one message
type. Unwrapped, the census is:

| id | name | from peer | to peer | common sizes |
|---|---|---|---|---|
| 41 | `ID_REPLICA_MANAGER_SERIALIZE` | 438,478 | 1 | 41, 44, 45, 368 |
| 250 | game message | 23,343 | 0 | 37 |
| 187 | game message | 7,483 | **48,444** | 23, 61, 62, 77 |
| 186 | game message | 0 | 2,289 | 60, 48, 61, 53 |
| 0 / 3 | ping / pong | 636 / 633 | 634 / 636 | 9 / 17 |
| 130 / 131 | unidentified, 1 byte | 635 / 633 | 633 / 635 | 1 |

**The hunt is one host-authoritative replica stream.** `ID_REPLICA_MANAGER_SERIALIZE`
is 83% of all messages and travels almost entirely host → client. This is where
animal and player state lives, and it is RakNet's own ReplicaManager3, not
something the game invented.

**186 and 187 are the client's own channel**, and this corrects an earlier
reading in this file. They are not "two fixed-size families": 187 is
overwhelmingly **outbound** (48,444 out against 7,483 in) with variable sizes,
and 186 is outbound only. The inbound 187s are other players' updates relayed
by the host, and they are exactly what the netlog reports as
`Dropped message of type 187` — a client does not handle another client's
update, because the host re-broadcasts that state as replica serialize instead.
So the drops are normal operation, not a decoding gap.

### Message numbers recovered from the engine's own log

The netlog names a message when the engine handles it; the capture holds every
message it received. Over one window they are two views of the same stream, so
a name is identified when one id both occurs about as often and arrives just
before each line. `decode_udp.py --netlog` does this.

| id | name | evidence |
|---|---|---|
| 221 | `ID_GAME_SPAWN_WATERFOWL_AI_GROUP` | 9 logged, 9 received, every one in window |
| 222 | `ID_GAME_DESPAWN_WATERFOWL_AI_GROUP` | 10 / 10 |
| 240 | `ID_GAME_PLAY_DOG_SOUND` | 6 / 6 |
| 245 | `ID_GAME_DOG_ENTER_EXIT_ENTERABLE` | 3 / 3 |
| 255 | `ID_GAME_ANIMAL_RESET_SPOOK_TYPE` | 21 logged, 22 received |

Weaker, one or two observations each and easy to hit by coincidence, so
**treat as unconfirmed**: 225 `SPAWN_WATERFOWL_AI_ANIMALS`, 228
`ON_ANIMAL_DESPAWN_FLYING`, 144 `REMOTE_INVENTORY_INITIALIZED`.

`ID_GAME_PLAYER_ENTER_EXIT_ENTERABLE` was logged 449 times in the window but no
inbound id comes close, so the engine must log it for local entries too. It
needs a capture where the player deliberately does nothing.

**The string table is not the enum.** The 67 `ID_GAME_*` names sit in one run at
file offset `0xa5da1c`, and the identified numbers do increase in that order —
but with gaps (221, 222, then 225, 228, 240, 245, 255), so names the engine
never logs occupy the spaces. The order constrains the enum; it does not give
it. Anything not in the table above is still unknown.

### What this does and does not unlock

Every remaining unknown is a *body* format, not framing. The decoder hands over
each message's bytes, so `--id 41` is the next thing to read: the replica
serialize body is the world.

It also settles a question from DEVELOPMENT.md item 2. `ID_GAME_ADD_ITEMS` and
`ID_GAME_PLAYER_DEATH` exist in the name table, so inventory and death may well
travel peer to peer — but neither appeared in this capture, and no HTTP request
covered them either. A controlled capture that picks something up is the test.

---

---

### What the client reports, and where it comes back

Captured from a fully offline session on 22 September 2026 (`source:
emulator`, reserve 9, thirteen heartbeats and a clean disconnect).

`POST /json/rgc-01-00/Hunter_GameClient/heartbeat`, every ~20 s:

```json
{"ping_to_host":0,"pose":0,"time_of_day":548,"weather":0,
 "xpos":-4043,"ypos":423,"zpos":-7594,
 "player_positions":[{"handle":"...","guid":"...","user_id":...,
                      "hunterscore":6265,"x":-4043,"y":423,"z":-7594}],
 "events":[{"direction":"enter","event":101,"location_name":"ALASKA_SOUTH_LODGE",
            "player_x":-3885,"player_y":323,"player_z":-7707}]}
```

`POST .../disconnect`, once, as the client leaves:

```json
{"animals_killed":0,"animals_spotted":0,"animals_tracked":0,
 "distance_travelled":480,"shots_fired":0,"shots_hit":0}
```

**The return path is `expedition`.** That block carries `x`, `y`, `z`,
`dir_x/y/z`, `start_time`, `weather`, `lodge` and `mode`, and the round trip
is verified rather than inferred: the snapshot served that session had
`expedition.x/y/z = -3885/323/-7707` and the **first heartbeat reported
exactly those coordinates**; `start_time: 540` came back as `time_of_day`
544 then 548. What the server puts in `expedition` is where the player
appears; what the heartbeat carries is where they now are.

That pairing is what `SessionState` implements, and it is the only one in
this document with both directions observed. The disconnect counters have
no known return field, so they are recorded and not fed back - see
DEVELOPMENT.md item 2 for why guessing there is worse than not saving.

`events[]` is the channel worth attention next. Event `101` is entering a
named location. The ids for a shot, a harvest or an item pickup are not
yet known, and a controlled capture that does exactly one of those is how
they would be identified.

---

## 7. Where the client keeps state on disk

| path | what |
|---|---|
| `%APPDATA%\theHunter\cache\` | the in-game UI's Chromium cache |
| `%APPDATA%\theHunter\cache\Local Storage\http_webgui_0.localstorage` | SQLite; the UI uses jStorage. **Currently holds `{}`** |
| `%APPDATA%\TheHunterSettings_steam_live.cfg` | video/audio settings, plain integers |
| `%APPDATA%\TheHunterSettings_live.bin` | binary settings blob |
| `%LOCALAPPDATA%\theHunter\` | Icons, Localization, Scenarios |
| `<game>\json_*.json` | cached server responses |
| `<game>\*.netlog` | one per launch — the best diagnostic there is |

Two things follow from this.

**The settings file name carries the environment** (`TheHunterSettings_` +
`steam_` + `live.cfg`, built at `0x00404F67`–`0x00404FD2`). Running in local
mode therefore reads `..._local.cfg`, which will not exist — expect video
settings to come up at their defaults the first time, and expect a separate
`cache_local` folder with none of the UI assets warm.

**`jStorage` is empty today.** It is the obvious place for a client that does
its own bookkeeping to put it. If it stops being empty after a local-mode
session, that is the persistence channel.

During a live session the game did **not** rewrite any `json_*.json` in the
game folder (their timestamps stayed at install time while the session ran),
so the caches are written on download, not on change.

---

## 8. The lodge, and where the artwork actually lives

### Verified live capture, 19 September 2026

The live recorder successfully observed reserve entry at South Cliff Lodge
(engine reserve 0, expedition lodge 1). Reserve selection must preserve that
lodge with its captured coordinates; selecting Whitehart does not imply lodge 0.

`POST /v1/Inventory/move_multiple2` used URL-encoded form fields `mapping`
(JSON array of `{item_guid,slot_id}`) and `clonedItems` (empty array in this
sample), plus authentication. The actual HTTP 200 response body was JSON `null`.
The client UI consumes truthy responses as temporary-ID-to-new-ID mappings;
a generic `{ "err": 0 }` is not equivalent. Nonempty cloning responses and
the persisted post-move state remain unverified. Do not publish raw captures.

Four heartbeats returned `{ "updates": [], "err": 0 }`. The observed event
101 described entering the lodge; no ammunition or harvest events were present.
These observations do not establish a complete persistence contract.

The in-game UI binds two endpoints with Backbone:

```
GET  https://apiv2.<domain>/game/user/loadout        a Collection -> must be a JSON ARRAY
GET  https://apiv2.<domain>/game/user/loadout/<id>   a Model      -> must be a JSON object
PUT  https://apiv2.<domain>/game/user/loadout/<id>   saves one
```

Answering the bare path with an object makes the view throw while parsing and
the lodge never renders. There is **no trophy endpoint at all** in either
bundle, so trophies are not a missing API route.

The real problem is the artwork. Item and species images are referenced as
`static.<domain>/static/img/items/256/<image>.png`, where `<image>` comes from
`inventory.infos[].image` in the snapshot. Those files are:

- **not shipped in the game archives** (only the URL strings appear, inside the
  UI bundle)
- **not in the client's CEF cache** - that cache holds six entries, all Google
  Fonts and one Leaflet stylesheet

So every icon in the inventory, the lodge and the store is fetched from the CDN
every time, and on 12 November 2026 all of it is gone. A snapshot enumerates
what is needed: 451 `image` values, 174 achievement `icon_url` values and the
avatar - roughly a thousand files once size variants are counted. **Mirroring
them into `data\static\` before the shutdown is the most time-critical
preservation job left in this project**, and nothing else in the toolkit can
substitute for it.

The in-game UI also loads `fonts.googleapis.com`, `fonts.gstatic.com` and
`cdnjs.cloudflare.com` (Leaflet). Those are third-party and outlive theHunter,
but a truly offline install wants local copies of them too.

### Reserve names

The UI bundle carries the table, which is where these come from:

```js
[{name:"Whitehart Island",img:"reserve_0"},{name:"Logger's Point",img:"reserve_1"},
 {name:"Settler Creeks",img:"reserve_2"},{name:"Redfeather Falls",img:"reserve_3"},
 {name:"Hirschfelden",img:"reserve_4"},{name:"Hemmeldal",img:"reserve_5"},
 {name:"Rougarou Bayou",img:"reserve_6"},{name:"Val-Des-Bois",img:"reserve_7"},
 {name:"Bushrangers Run",img:"reserve_8"},{name:"Whiterime Ridge",img:"reserve_9"},
 {name:"Timbergold Trails",img:"reserve_10"},{name:"Piccabeen Bay",img:"reserve_11"}]
```

`img:"reserve_N"` lines up with the engine reserve id, so reserve 9 is
Whiterime Ridge and its main lodge (id 900) is Afterland Lodge.

### Reading the client's CEF cache

Chromium blockfile format, in case anyone wants to recover assets from an
install that still has them:

```
index:   u32 magic 0xC103CAC3, u32 version, i32 num_entries, i32 num_bytes,
         i32 last_file, i32 this_id, u32 stats_addr, i32 table_len   <- offset 28
         header is 368 bytes, then table_len CacheAddrs

CacheAddr: bit31 initialised; bits 28-30 file type
           type 0  -> external file f_%06x, number = addr & 0x0FFFFFFF
           type 2/3/4 -> 256 / 1024 / 4096-byte blocks in data_<n>
              n      = (addr & 0x00FF0000) >> 16
              block  =  addr & 0x0000FFFF
              count  = ((addr & 0x03000000) >> 24) + 1
           block data starts 0x2000 into data_<n>

EntryStore: 0 hash, 4 next, 32 key_len, 36 long_key,
            40 data_size[4], 56 data_addr[4], 96 inline key
            data_addr[0] = response headers, data_addr[1] = body
```

---

## 9. What is still unknown

The gap between this toolkit and a game that remembers what you did:

1. **The heartbeat request body** (360–720 bytes, JSON). Almost certainly the
   session delta — harvests, position, spent ammo. Nobody has decoded it.
   The emulator can log it; nothing reads it back.
2. **What the real server returned** for `move_multiple2`, the mission and
   competition endpoints, and `game/user/loadout`. Once the servers are gone
   this can only be guessed at from the UI's parsing code in the bundle above.
3. Whether local mode (§2) makes items 1 and 2 moot by moving the bookkeeping
   client-side. **This is the cheapest thing to test and the highest payoff.**

Anything captured before 11 November 2026 belongs in `data\responses\`, where
the emulator will serve it without a code change.

---

## 10. The launcher channel — `EmoteLauncher` and `files.thehunter.com`

Found on 20 September 2026 by reading the recorded live sessions rather than
the client binary. These endpoints were never in the UI bundle's list because
the *launcher*, not the in-game UI, calls them.

```
GET /json/rgc-01-00/EmoteLauncher/initialise/?session_id=...&appname=theHunter&fetch_file_list=1
GET /json/rgc-01-00/EmoteLauncher/compatibleHardware/?appname=theHunter&client_version=2020012301
```

`initialise` with `fetch_file_list=1` returns:

```json
{
  "err": 0,
  "user_handle": "",
  "ftp":     { "ip": "...", "port": "21", "user_name": "...", "password": "..." },
  "package": { "version": "2020012301", "current_version": "2025041501",
               "executable": "Settings.exe", "size": ..., "size_as_string": "8067387258",
               "files": [ { "file_url": "...", "file_hash": "<md5>", "file_size": ... } ] }
}
```

**`package.files` is the complete standalone (non-Steam) client distribution**:
84 files, ~8.07 GB, each with an MD5, served over plain HTTPS from

```
https://files.thehunter.com/full/2020012301/2020012301-<n>.bin
```

Verified reachable 20 Sep 2026: HTTP 200, `Content-Length` matching the
manifest, and the storage `ETag` equal to the manifest `file_hash`. The host is
Google Cloud Storage, needs no authentication, and had never appeared anywhere
else in this project — not in the hosts file, not in the asset plan.

`executable: Settings.exe` marks this as the standalone installer payload, so
it is a copy of the client that does **not** depend on Steam. The advertised
`current_version` (2025041501) is not present at the same path shape; only the
2020012301 package resolves. The installed Steam build is 2026081804, so this
is an older client, not a replacement for it.

> **The `ftp` block contains working credentials.** They are in the recorded
> sessions and therefore in the private backup. That backup must stay private.
> Nothing in this toolkit uses them: every file in `package.files` is available
> over anonymous HTTPS, so the FTP account never needs to be touched.

### Other endpoints only the launcher uses

```
/v1/Launch/start                    /v1/Me/me      /v1/Me/poll    /v1/Me/friends
/v1/AutoLogin/poll_shared_data      /v1/AutoLogin/set_shared_data
/v1/Avatar/getAvatars               /v1/Splash/list_active
/v1/Expedition/list                 /v1/Membership/get_type
/v1/Membership_Bundle/get_active    /v1/Sidebar_Counter/getTemplate
/v1/Application/application         /v1/Application/discounts
```

Two of these are confirmed asset sources that the snapshot does not enumerate:

- `Avatar/getAvatars` -> `https://avatar.thehunter.com/256/<id>.png`, the
  selectable avatar images. A different path shape from the profile's
  `uploads/thumb/242x242/` avatar.
- `Splash/list_active` -> splash artwork on **`photo.thehunter.com`**, another
  host that had not been seen before.

### `game/user/loadout` returns a JSON array

The official reply to `GET /game/user/loadout` is literally `[]` (HTTP 200,
3 bytes). That confirms by observation what section 8 inferred from the UI
code: it is a Backbone Collection and must be an array. An object there breaks
the view during parse.

### Localization: unavailable archive and unresolved native table source

- Every one of the fifteen live profiles advertises
  `https://static.thehunter.com/localization/client.blz` with **`crc32: -1`**.
- That URL 404s on both the live and beta hosts.
- No request for it was found in the examined recordings. This does not prove
  it is never requested or establish the meaning of `crc32: -1`.
- `%LOCALAPPDATA%\theHunter\Localization\` was empty when inspected.

The UI resolves text through `window.hunterGetLocale()`, injected natively by
the engine. Its fallback is explicit, in `define("localization", ...)`:

```js
if (!r) return "[" + key + "]";
if (r[key]) { ...substitute %s, return... }
return "[" + key + "]";
```

There is no built-in English text in the bundle — a missing table renders
`[cli_menu_main]` on screen. The key strings appear in the archives only inside
the JS bundles, never as a key/value table, and no inflated archive entry in
pc0/pc9/pc10/pc11 contains them. Where the engine gets a populated table has
not been established; if any in-game screen shows bracketed keys, that screen
is the evidence.

The 22 archived `/v1/Application/application` responses are per-locale
**catalogues** (items, missions, species, locations, tutorials) — localized
content names and descriptions, about 3.1 MB each. They are not the UI chrome
strings and do not substitute for them.

### Tutorials

`Application/application` carries a `tutorials` array of five entries, each with
a `url` under `static.thehunter.com/tutorial/*.scn`, a reserve id, spawn
coordinates and `crc32: -823249844` — the same CRC on all five. All five 404 on
both hosts. These response bodies are missing; this alone does not establish
whether the current client uses an alternative tutorial source.

---

## 11. Endpoint sweep — what parameters unlock, and what stays sealed

Two read-only sweeps of the documented API were run on 20 September 2026
through the live recorder: a bare pass (no parameters) and a second pass
supplying `user_id`, `hostname` and `lang` taken from the launcher's own
`web.js` call sites. Both were read-only — nothing that registers, buys,
joins, messages, redeems or otherwise changes account state was called.

### The catalogue is served locally now

`GET /v1/Application/client_application?lang=en_US` returns the full client
catalogue (2.96 MB): `items` (1003), `species` (62), `missions` (692),
`mission_groups` (71), `locations` (147), `reserves` (12), `season` (46).
Every shared key is **byte-identical** to the already-archived
`/v1/Application/application` superset — `client_application` is the runtime
subset (it drops achievements, collectables, ranks, bundles, dog_skills,
categories and tutorials). So it added no new content, but it is a call the
client makes on every launch, and the emulator had been answering it (and
`/application`) with the generic `{"err":0}` ACK.

Both real bodies are now in the response table, host-agnostically, so they are
served in both the standard-hosts and local-domain modes:

```
data/responses/v1/Application/application          (en_US superset, 3.16 MB)
data/responses/v1/Application/client_application   (en_US runtime, 2.96 MB)
```

`cannedResponse` matches on path and ignores the query string, so the `?lang`
and `?oauth_consumer_key=&lang=` variants both resolve to the en_US body. Other
locales can be dropped in the same way; the 22 per-locale `/application`
catalogues are in the private capture. These files are game content and are
**not** shipped: `package_release.ps1` copies only `data/responses/README.txt`.

### `user_id` as a query parameter is not authentication

Every account-scoped endpoint answered a bare `user_id` with
`{"error":1,"code":"handlerError"}` (HTTP 200, 36 bytes), not data:

```
Achievement/stats   Inventory/list   Trophy/list   Gallery/list   Gallery/list_all
Page_content/hunterscores   Friend/find_friends   Campaign/leaderboard
Community_Campaign/leaderboard   Community_League/community_league_leaderboards
Expedition/animal   Challenge/get_user_challenges   Campaign/find_campaign_user
Page_content/leaderboards_all   Page_content/leaderboard_details
Skill/list   Statistics/total   (lang param)
```

The account data behind these is bound to the caller's authenticated session,
not to a `user_id` in the URL. **Parameterised probing therefore cannot reach
account state** — no combination of public parameters substitutes for the
session. The only route to a real account body is a genuine authenticated
session, which the live recorder already captures while the owner plays; that
material stays in the private capture and is never published.

### What public parameters did return

- `Public_user/getByHostname?hostname=<handle>` → the public profile (3.1 KB:
  membership, handle, avatar, public stats). Public by design.
- `Public_user/expedition?user_id=<id>` → 79 bytes, all-null for an account with
  no active expedition.
- `Leaderboard/current_personal` → `[]`; `Usergroup/get?id=1` → `null`;
  `Inventory/dict`, `Leaderboard/personal`, `Page_content/competitions_new`,
  `Application/client_application` **without** a `lang` → `{"errorCode":400}`
  (a required parameter is still missing).

Bodies and both manifests are under `data/preservation/endpoint-probe/`
(`probe-manifest.json`, `probe2-manifest.json`).
