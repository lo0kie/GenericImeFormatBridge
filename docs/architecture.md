# Architecture and internals

This document holds the developer-facing architecture notes moved out of `README.md`.

## Module identity and generic formats

Product: `Generic IME Format Bridge`; Gradle root project: `GenericImeFormatBridge`.

- Kotlin namespace/package: `com.lookie.genericime`; module applicationId: `io.github.lo0kie.genericime`; module entry: `com.lookie.genericime.GenericImeModule`; LSPosed scope: `com.oplus.keyboard`.
- Native target/asset/lib: `genericime_native` / `assets/genericime_native.so` / `libgenericime_native.so`; CMake project: `genericime`; JNI symbol prefix `Java_com_lookie_genericime_core_NativeBridge_`.
- Log tags: `GenericIme`, `GenericImeNative`; native debug property: `persist.genericime.native.debug`.
- Private module import root: `/data/user/0/io.github.lo0kie.genericime/files/format_import`; shared handoff dir: `/data/local/tmp/genericime_format_import`; provider authority: `io.github.lo0kie.genericime.format_import`; broadcast prefix: `io.github.lo0kie.genericime.`.
- Keyboard private dir: `$appDataRoot/files/genericime`; settings dir: `$appDataRoot/files/genericime_settings`; preference keys: `genericime_import_format`, `genericime_format_slot_1..3`, `genericime_restore_default_format`, `genericime_z_wildcard`.

`ime.schema/1` is the generic manifest format. Neutral legacy layouts (`ime.schema/0` and `*.schema/1` aliases) are accepted by the parser and adapted into the same build plan without retaining any old brand literal. Broadcast actions and command logs use the `io.github.lo0kie.genericime.` prefix and `GenericIme` tag, with generic format command names (`IMPORT_FORMAT`, `LIST_FORMATS`, `ACTIVATE_FORMAT`, `DELETE_FORMAT`, `RESTORE_DEFAULT_FORMAT`, `SET_Z_WILDCARD`) as the default verified chain.

## Dependencies

- Kotlin: `io.github.libxposed:api:102.0.0` (compile-only host API), `androidx.core:core-ktx:1.20.0`, `org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0` (with `org.jetbrains.kotlin.plugin.serialization:2.5.0`), and `junit:junit:4.13.2` for unit tests. `SchemaStateStore` uses kotlinx.serialization; `org.json`, `java.util.zip`, `java.security`, and reflection remain where Android/ABI integration makes them the lowest-risk choice.
- C++: no third-party native dependencies. `native_bridge.cpp` links only against Android NDK / libc (`<jni.h>`, `<dlfcn.h>`, `<android/log.h>`, `<sys/mman.h>`, `<sys/system_properties.h>`) and C++ stdlib. The `/proc/self/maps` resolution, ABI-offset JNI calls, and `/proc/self/mem` patching are platform-specific and intentionally dependency-free.

## Behaviour

- Hooks `Engine.startUp(String,String)` and `Engine.startUp(String,String,String)`.
- Hooks resource-copy / vocabulary-restart paths so custom dictionaries survive OPlus asset refresh and engine restarts.
- Default restore extracts `assets/resources/wb.bin` from the installed target keyboard APK, validates the OEM OWBD dictionary, and stages it directly to `files/resources/wb.bin` and `files/resources/wb_down.bin` without running the native builder. `files/genericime/wb86.txt` is not installed and `wb86.txt` is not packaged in the module APK.
- When a custom format is active, before `startUp` the module stages `wb_custom.bin` over both `files/resources/wb.bin` and `files/resources/wb_down.bin`, and calls `OKIM::ResWubiBuilder::build()` through the `okim.res-wubi-builder/3-stream` adapter to generate `wb_custom.bin` from the imported TXT/ZIP tables.
- The custom builder uses the keyboard's initialized `ResourceModule`, typed `ResFst` resources `3` and `4`, and the original builder's three-input path; other profiles can override these values.
- Generated custom dictionaries have the OWBD section layout and OTLN/CRC tail emitted by the original builder.
- Injects a `Z 键通配符` switch into the keyboard's `key_wubi_setting` (五笔设置) category. Off disables the native `z -> a..y` wildcard expansion in `OKIM::RetrieverWubi::itn_traverse_wubi` by runtime-patching `libokim_shared.so` (`/proc/self/mem` preferred, per-page `RWX -> RX` fallback); on restores the original instructions. State persists in the target app's private `genericime_settings/z_wildcard_enabled` file and is reapplied on `Engine.startUp`.

## Version isolation

Core format/registry/build logic is version-independent. Generic code does not hardcode `wb86/wb98/wbnew`, `fstPair=3/4`, `wb.bin/wb_down.bin/wb_custom.bin`, or `word<TAB>code` semantics; those live only in `KeyboardProfile`, the default plan, and the legacy adapter. All OPlus Keyboard version-specific values live in `app/src/main/java/com/lookie/genericime/compat/KeyboardProfiles.kt`:

- `KeyboardProfile`: target package, app data paths, dictionary file names, format identity (`formatId`, `legacyFormatId`, `builderAdapter`, `outputFormat`), table roles/mappings (`tableRoles`, `defaultTableRole`, `legacyTableKeys`, `defaultAsset`/`defaultOemAsset`), logical target IDs (`targetIds`, `legacyTargetIds`), builder resources (`defaultBuilderResources`, `formatParams`), default FST pair, Java hook class/method names, COUI preference classes/keys, and native ABI offsets/patch bytes.
- `KeyboardProfiles.detect(...)`: resolves the profile from the target `versionName` / `versionCode`, falling back to class layout detection when version fields cannot be read.
- `TargetRuntime`: installs the resolved profile before any hook runs; core modules read paths and capability descriptors through it.
- `NativeBridge.configure(...)`: pushes the profile's ABI offsets into `native_bridge.cpp` before native dictionary build or Z wildcard patching.

Profiles:

- `oplus-keyboard-1.9.25.17` (`versionCode=1519025`, `versionName` prefix `1.9.25.17`): current verified profile, `FST 3/4`, COUI card preferences, Z wildcard offsets.
- `oplus-keyboard-legacy` (`versionCode<1519025` or `versionName<1.9.25.17`): preserves the old-version adaptation, including legacy `FST 9/11` default; it is not selected on the current `1.9.25.17` library.

To support a new OPlus Keyboard version, add a `KeyboardProfile` entry with that version's selector and only the changed class/method/offset/format fields; core logic does not need to change. Neutral legacy `ime.schema/0` / `*.schema/1` packages are adapted by `LegacyV1ManifestAdapter` and remain importable.

## Helper scripts

All Python helper scripts live under `scripts/`; their temporary outputs stay under `.temp/`. Dependencies are managed by uv via `pyproject.toml` / `uv.lock`: `adbutils` for device enumeration, `loguru` for console/file logging, and `jsonschema` for export JSON shape validation. The `.venv/` directory is git-ignored; run scripts with `uv run python scripts/...` so the locked dependencies are used.

```powershell
uv run python scripts/build_verify.py --skip-install
uv run python scripts/sync_lsposed_cache.py
uv run python scripts/verify_schemes.py --skip-build --skip-install
```

- `scripts/build_verify.py` — refreshes the native asset from the built APK when C++ sources changed, builds `app-debug.apk`, installs, and optionally checks the basic `IMPORT_FORMAT` log.
- `scripts/sync_lsposed_cache.py` — copies the installed APK into the LSPosed daemon's cached APK path and verifies SHA256 without restarting `lspd` or `system_server`; the DB is read-only for this script.
- `scripts/verify_schemes.py` — full import/list/activate/delete/restore verification, generic state/export field assertions (`format`, `builderAdapter`, `resources`, `tables`, `targetIds`, `formatParams`, `formats`, `activeFormatId`, `capacity`), registry/state cleanup check, plus inline Wubi-scheme settings UI and no-launcher checks.
- `scripts/adb_helper.py` — shared ADB, logging, JSON, and wait helpers.

All scripts default to the generic command chain (`IMPORT_FORMAT`, `LIST_FORMATS`, `ACTIVATE_FORMAT`, `DELETE_FORMAT`, `RESTORE_DEFAULT_FORMAT`), the `GenericIme` log tag, `__GENERICIME_*` markers, and `/data/local/tmp/genericime_format_import/schemes.json`:

```powershell
uv run python scripts/build_verify.py --format canonical-tsv --format-version 1 --action-prefix io.github.lo0kie.genericime.
uv run python scripts/sync_lsposed_cache.py --module-package io.github.lo0kie.genericime --target-package com.oplus.keyboard
uv run python scripts/verify_schemes.py --skip-build --skip-install --require-format-fields --profile-file .temp/agents/format-generic/profile.json
```

Profile files supply `restore_default_size` (or `restoreDefaultSize`), `restore_default_sha256` (or `restoreDefaultSha256`), `format`, `builderAdapter`, `resources`, `tableRoles`, `targetIds`, and `capacity`; `--restore-size` and `--restore-sha256` override the expected restored dictionary size/SHA256. When omitted, `verify_schemes.py` derives the expected OEM default from the target APK's `assets/resources/wb.bin` and asserts `wb.bin`/`wb_down.bin` match it while `wb_custom.bin` is absent or matches it. No hardcoded dictionary size is assumed. No script restarts `lspd` or `system_server`, and no UI taps are simulated.

## Project layout

- `app` — LSPosed module APK, Kotlin hooks, native JNI bridge, and bundled native library asset (no `wb86.txt`).
- `docs` — architecture, format specification, broadcast API, build/release, and LSPosed module repository submission notes.
- `scripts` — Python helper scripts for build, cache sync, and device verification.
- `.github/workflows/release.yml` — release workflow that builds a signed APK and publishes it to GitHub Releases.
