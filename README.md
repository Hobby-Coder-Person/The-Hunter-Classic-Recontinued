# theHunter Classic — Offline Preservation Toolkit

Play **theHunter Classic** (Steam AppID `253710`) offline on your own PC after the official servers shut down on **11 November 2026**.

Solo hunts in theHunter Classic were always simulated locally on your machine (client-hosted RakNet on UDP `32303`, local Havok physics, and local animal AI). The remote servers only handled login, account snapshots, heartbeats, and telemetry. This toolkit provides a zero-dependency local HTTP/HTTPS emulator, an offline in-game UI replacement, a one-click launcher, a data-mod engine, and optional offline trainer/assist utilities.

> **Game Preservation Notice**
> This project is for **legitimate owners** of theHunter Classic. It ships **no copyrighted game files or server artwork**, **does not modify `theHunter.exe`**, and **does not bypass Steam ownership checks** (Steam must remain installed and signed in).

---

## Features

- **Full Offline Protocol Emulator (Java 8+, zero external libraries)**
  - Supports both the final **`2026102801` / `2026110402`** client protocol (`POST /auth/jwt/refresh`, `POST /v1/json/hunter_gameclient/{connect,heartbeat,disconnect}`, hosted `/client` UI) and legacy **`2026081804`** builds (`gameserver.thehunter.com/json/rgc-01-00/Hunter_GameClient/*`).
  - Mints per-machine 100-year self-signed CA and wildcard TLS certificates in pure Java (`CertGen`) — **the CA private key is never written to disk**.
  - Built-in offline **`/client`** SPA replacing the removed web UI: loading screen, pause menu, fast travel (lodges, tents, and reserve landmarks), harvest confirmation, inventory, and trophy lodge controls.
- **One-Click Player Launcher (`theHunter Offline`)**
  - Automated one-prompt Windows setup (hosts redirect + machine root CA + DNS flush) and one-click **Play Online Again (undo setup)**.
  - Works out of the box with the **starter hunter** shipped with every Steam install (`game\json_connect_results.json`), plus any personal account snapshots and saved reserve worlds you captured.
  - Configurable unlock presets (wallet, species licences, boost packs, ammo stacks, membership), hunt start time/weather, animal spawn radius (`200 m / 250 m / 300 m`), and graphics launch switches.
  - Remembers your position per lodge between hunts (`data/session-state.json`).
- **Transactional Data Mod Engine (`mods/`)**
  - JSON patch API (`set`, `merge`, `scale`, `add`, `remove`, `test`) with dependency ordering, conflict detection, rollback on failure, and non-destructive rebuilds from your pristine profile capture.
  - Ships 5 example/trainer mods (disabled by default): animal spawning, no animal senses, ballistics, and custom rifle definition.
- **Optional In-Game Trainer & Offline Hunting Assist**
  - Python 2.7 in-game overlay menu (`UP + DOWN` together) providing the engine's free-fly camera, stance/HUD controls, and an optional external Python 3 helper (`trainer/helper.py`).
  - External read-only hunting assist (`assist/hunter_assist.c`) supporting both `2026110402` and `2026081804` RTTI vtables, gated to offline loopback sessions only.

---

## Quick Start (Build & Run from Source)

### Prerequisites
- **Windows 10 or 11**
- **theHunter Classic** installed via **Steam** (with Steam running)
- **Java JDK 8+** (JDK 17+ recommended — required only if packaging the standalone `.exe`, e.g. [Eclipse Temurin](https://adoptium.net/))
- **Optional**: Python 3 (for trainer tests and `trainer/helper.py`) and MinGW `gcc` (to compile `assist/hunter-assist.exe`)

### 1. Clone and Build
```cmd
git clone <your-repo-url>
cd theHunter-Offline
build.cmd
```
`build.cmd` compiles all Java sources (`--release 8`), compiles `assist/hunter-assist.exe` if `gcc` is on `PATH`, and runs all Java (76 groups) and Python regression suites.

### 2. Launch
```cmd
Play Offline.cmd
```
*(Or run `build.cmd run`.)*

On first launch, press **Play offline** and approve the single Windows UAC prompt to configure the local `hosts` entries and install your machine's locally-generated root CA. Keep the launcher window open while playing.

### 3. Build a Standalone Redistributable `.exe` (Optional)
If you want a self-contained folder with `theHunter Offline.exe` and a private stripped Java runtime (no Java install needed on the target PC; requires JDK 17+):

```cmd
:: Build dist\theHunter-Offline-<version>.zip
build.cmd package

:: Or build AND install "theHunter Offline.exe" directly into this folder
build.cmd install
```

---

## Project Structure

```text
├── build.cmd                 # One-step build, test, run, and package entry point
├── Play Offline.cmd          # Launch from compiled Java classes (auto-builds if needed)
├── START HERE.txt            # Plain-language guide bundled with standalone releases
├── java/
│   ├── src/offline/          # Emulator (EmuServer, ClientUi), Launcher (PlayerApp, App),
│   │                         # Profile/Mod engine (Unlocker, Mods, Harvest, SessionState),
│   │                         # Certificates & Setup (CertGen, HostsFile, SystemSetup)
│   ├── test/offline/         # 5 standalone Java test suites (76 regression groups)
│   └── build.cmd / test.cmd / run.cmd
├── assist/
│   ├── hunter_assist.c       # External read-only ESP / aim assist (offline-only)
│   └── build.cmd             # MinGW build script
├── mods/
│   ├── README.md             # Mod authoring guide
│   ├── mod.schema.json       # JSON schema for mod manifests
│   └── */mod.json            # 5 bundled example/trainer mods (disabled by default)
├── trainer/
│   ├── install.py            # Install/uninstall the in-game Python 2.7 trainer menu
│   ├── helper.py             # External Python 3 memory-patch helper
│   ├── py/trainer/           # In-game overlay menu, free-fly, and binary signatures
│   └── tools/                # Signature scanner, validator, and automated test harnesses
├── scripts/                  # Packaging (package_player.ps1, package_release.ps1)
│                             # and Windows hosts/cert helper scripts
├── certs/                    # OpenSSL SAN template + fallback cert generator (no keys committed)
├── data/                     # Local profiles, reserve packs, and caches (git-ignored)
├── logs/                     # Runtime emulator logs (git-ignored)
└── docs/
    ├── PROTOCOL.md           # Reverse-engineered HTTP/HTTPS/JWT/CEF/RakNet protocol notes
    ├── DEVELOPMENT.md        # Architecture, technical changelog, and roadmap
    ├── TRAINER.md            # In-game trainer & external helper documentation
    └── CONTRIBUTING.md       # Contribution and privacy guidelines
```

---

## How It Works

```text
┌──────────────────────────── your PC ────────────────────────────┐
│                                                                 │
│  theHunter.exe ──► Windows hosts file                           │
│      www.thehunter.com / gameserver.thehunter.com → 127.0.0.1   │
│                     │                                           │
│                     ▼                                           │
│  Local Emulator (EmuServer on 127.0.0.1:80 & :443)              │
│      • POST /auth/jwt/refresh → locally minted HS256 JWT        │
│      • POST /v1/json/hunter_gameclient/connect → profile JSON   │
│      • POST /v1/json/hunter_gameclient/heartbeat → saves pos    │
│      • GET  /client → built-in offline pause/map/harvest UI     │
│                                                                 │
│  theHunter.exe ──► simulates the hunt locally                   │
│      (client-hosted RakNet UDP 32303, local animal AI & physics)│
└─────────────────────────────────────────────────────────────────┘
```

---

## Troubleshooting

- **Grass and distant trees look like solid rectangular PNG cards (Intel Iris Xe / integrated GPUs)**:
  Open **theHunter Offline → Graphics** and set **MSAA** to **Off (`0`)**. Intel's D3D9on12 driver breaks alpha-tested foliage when MSAA is enabled. (Alternatively, placing 32-bit [DXVK](https://github.com/doitsujin/dxvk) `d3d9.dll` next to `theHunter.exe` renders DX9 over Vulkan.)
- **Ports 80 or 443 already in use**:
  Stop IIS, Docker Desktop, or local web servers occupying ports 80/443. Check with `netstat -ano | findstr ":80 "`.
- **In-game trainer menu (`UP + DOWN`)**:
  Enable it under **More... → In-game trainer menu** (or run `python trainer\install.py`). Hold **UP + DOWN arrow keys simultaneously** in-game to open/close; navigate with arrows and toggle with **Enter / Left / Right**.
- **Undo all PC changes**:
  Click **More... → Play online again (undo setup)** inside the launcher (or run `scripts\hosts_off.cmd` as Administrator) to remove the `hosts` block and local root CA.

---

## Documentation

- [docs/PROTOCOL.md](docs/PROTOCOL.md) — Reverse-engineered network, JWT, CEF, and RakNet protocol details
- [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md) — Developer architecture notes and history
- [docs/TRAINER.md](docs/TRAINER.md) — In-game trainer menu and external helper guide
- [mods/README.md](mods/README.md) — Creating custom data mods
- [docs/CONTRIBUTING.md](docs/CONTRIBUTING.md) — Building, testing, and contributing

## License

Released under the [MIT License](LICENSE).
