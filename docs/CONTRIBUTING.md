# Contributing

Contributions to preserve and improve offline play for **theHunter Classic** are welcome.

## Ground Rules

1. **Preservation only — no copyrighted assets or Steam bypasses.**
   Never commit game binaries, `.arc`/`.tab` archives, mirrored CDN artwork, publisher JSON responses, or anything that bypasses Steam ownership checks.
2. **Never commit private keys, certificates, or personal captures.**
   Each installation mints its own local CA and wildcard server certificate at runtime. Keep `certs/*.key`, `certs/*.crt`, `certs/*.p12`, `data/`, `logs/`, and `private-backups/` untracked (enforced by `.gitignore` and CI).
3. **Keep shipped example mods disabled.**
   Any mod manifest under `mods/*/mod.json` must ship with `"enabled": false`.
4. **Stay Java 8 compatible for production code.**
   Compile with `--release 8` so anyone on Java 8 through Java 21+ can build and run the toolkit.

## Development Workflow

```cmd
:: Build Java (+ optional C assist helper) and run all Java & Python test suites
build.cmd

:: Run Java regression suites only (76 groups)
java\test.cmd

:: Run Python trainer harnesses
python -B trainer\tools\test_load.py
python -B trainer\tools\test_schema.py
python -B trainer\tools\test_remote.py
```

## Packaging a Standalone Release

Requires JDK 17+ (`jpackage` + `jlink`):

```cmd
build.cmd package
```

This compiles from a clean staging directory, runs every Java regression suite, smoke-tests certificate generation with the bundled runtime, removes the temporary certificates, and writes a redistributable ZIP + `.sha256` into `dist/`.
