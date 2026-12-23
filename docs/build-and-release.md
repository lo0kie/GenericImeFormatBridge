# Build and release

Product: `Generic IME Format Bridge` (Gradle root project `GenericImeFormatBridge`).

## Local build

Requirements:

- Android SDK Platform 37 with minor API level 2
- Android NDK 28.2.13676358
- CMake 3.22.1
- JDK 21

Build the debug APK:

```powershell
.\\gradlew.bat :app:assembleDebug
```

Build the release APK:

```powershell
.\\gradlew.bat :app:assembleRelease
```

The stripped native library asset is generated into `app/build/generated/genericime-assets/{debug,release}/genericime_native.so` by the `prepare${suffix}GenericImeNativeAsset` task and merged into the APK assets; nothing is written into `app/src/main/assets`.

## Signing

Release builds require a production signing configuration in `app/build.gradle.kts`. Provide these values via `local.properties` (git-ignored) or environment variables before building:

```powershell
$env:GENERICIME_KEYSTORE = "C:\\path\\to\\genericime-release-2026.jks"
$env:GENERICIME_KEYSTORE_PASSWORD = "..."
$env:GENERICIME_KEY_ALIAS = "genericime"
$env:GENERICIME_KEY_PASSWORD = "..."
```

The release build fails if any of these values are missing; it no longer falls back to the Android debug keystore. The local production keystore is referenced by `GENERICIME_KEYSTORE` in `local.properties` (or environment variables); on this workstation it is `%USERPROFILE%\.android\genericime-release-2026.jks` with alias `genericime`, certificate `CN=Generic IME Format Bridge, OU=Module, O=GenericIme, L=Shanghai, ST=Shanghai, C=CN` (SHA-256 `c8af3e916fbf612cdfa3614cd7dcd2dee3b86d00df03c3b3377bc7638d59feae`). The previous `CN=HumaWubi` keystore remains at `%USERPROFILE%\.android\humawubi-release.jks` for rollback. Back up both the keystore and `local.properties` before publishing; never commit them.

Verify the signed release APK:

```powershell
& "$env:ANDROID_HOME\\build-tools\\36.0.0\\apksigner.bat" verify --verbose --print-certs app\\build\\outputs\\apk\\release\\app-release.apk
```

## CI workflows

`.github/workflows/build.yml` runs on pushes to `main`/`master`, pull requests, and `workflow_dispatch`:

- `./gradlew gate` (unit tests, lint, debug APK)
- ephemeral one-day CI keystore + `./gradlew :app:assembleRelease` smoke build
- `apksigner verify` and `aapt2 dump badging` on the release smoke APK
- upload debug APK, release smoke APK, lint/problem reports as artifacts

`.github/workflows/release.yml` runs on `v*` tags (and manual `workflow_dispatch` with an existing tag):

- checks `GITHUB_REF_NAME` (`v<versionName>`) against `versionName` in `app/build.gradle.kts`
- runs `./gradlew gate`
- decodes the production keystore from secrets and builds the signed release APK
- verifies signature, package name, and versionName; writes `GenericImeFormatBridge-<versionName>.apk.sha256`
- generates release notes from commit history plus checksum, then publishes the GitHub Release

Configure these repository Actions secrets before tagging:

```text
GENERICIME_KEYSTORE_BASE64     base64 of the production JKS keystore
GENERICIME_KEYSTORE_PASSWORD
GENERICIME_KEY_ALIAS
GENERICIME_KEY_PASSWORD
```

## Publish a GitHub Release

1. Update `versionCode` and `versionName` in `app/build.gradle.kts`.
2. Commit and push to `main`/`master`; ensure `.github/workflows/build.yml` passes.
3. Create and push tag `v<versionName>`; `.github/workflows/release.yml` builds, verifies, and publishes `GenericImeFormatBridge-<versionName>.apk` plus its SHA256.
4. Submit the module package to the LSPosed module repository using the package name `io.github.lo0kie.genericime`.

## Generic format pipeline

The module identity is `com.lookie.genericime` namespace, `io.github.lo0kie.genericime` applicationId, `com.oplus.keyboard` static scope, `assets/genericime_native.so` / `libgenericime_native.so`, CMake project `genericime`, and JNI prefix `Java_com_lookie_genericime_core_NativeBridge_`. Import formats are generic:

- `ime.schema/1` (`GenericV1ManifestAdapter`) is the default manifest format. It declares `tables[]`, `builder`, `targets[]`, and `output`.
- Neutral legacy `ime.schema/0` / `*.schema/1` (`LegacyV1ManifestAdapter`) maps `slots` (`wb86`/`wb98`/`wbnew`), `builder.fstPair`, and `activation.targets` into the same `FormatBuildPlan`.
- TXT `sourceFormat` is optional per table: `baidu-txt` (default legacy text parser) or `canonical-tsv` (`word<TAB>code`).
- The builder adapter is `okim.res-wubi-builder/3-stream`; `NativeBridge.buildTables(inputs, output, adapter, resources)` validates adapter, three coherent inputs, and two `ResFst` resource IDs. The older `build(input86, input98, inputNew, output, fst1, fst2)` remains a compatibility wrapper.
- Logical target IDs (`dictionary/primary`, `dictionary/secondary`) are resolved through the active `KeyboardProfile` to actual dictionary files (`wb.bin`, `wb_down.bin` in the current profile); `wb_custom.bin` is the staging/output file.
- `FormatRegistry.validator("owbd")` validates OWBD dictionaries; `FormatRegistry.planFromState(state, profile, stagingFile)` rebuilds a persisted custom format, and `FormatRegistry.defaultPlan(...)` remains for legacy/custom compatibility only.
- Restore default / built-in selection uses the target keyboard's built-in `assets/resources/wb.bin` (`KeyboardProfile.defaultOemAsset`): `SchemaImportCoordinator.restoreDefaultLocked` extracts and validates that OEM dictionary from the target APK and stages it directly to the profile's dictionary targets (`wb.bin`, `wb_down.bin`). Selecting a built-in Wubi scheme calls `activateBuiltIn(module)` (`clearCustom = false`), so saved custom slots remain while the active slot resets to 0; the removed UI restore action called `restoreDefault(module)` (`clearCustom = true`). No native build runs on default restore, and the module no longer bundles `wb86.txt`.

Generic code must not hardcode `wb86/wb98/wbnew`, `fstPair=3/4`, `wb.bin/wb_down.bin/wb_custom.bin`, or `word<TAB>code` semantics; those belong only to `KeyboardProfile`, the default plan, and the legacy adapter.

Example `ime.schema/1` manifest inside a ZIP with `checksums.sha256`:

```json
{
  "format": "ime.schema/1",
  "schemaId": "example-scheme",
  "name": "Example Scheme",
  "version": "1",
  "targetPackage": "com.oplus.keyboard",
  "mode": "build",
  "tables": [
    {"role": "primary", "path": "tables/custom_primary.txt", "sourceFormat": "baidu-txt"},
    {"role": "secondary", "path": "tables/wb98.txt", "sourceFormat": "canonical-tsv", "required": false},
    {"role": "aux", "path": "tables/wbnew.txt", "sourceFormat": "canonical-tsv", "required": false}
  ],
  "builder": {
    "adapter": "okim.res-wubi-builder/3-stream",
    "inputs": ["primary", "secondary", "aux"],
    "padWithFirst": true,
    "resources": [3, 4]
  },
  "output": {"path": "prebuilt/wb_custom.bin"},
  "targets": [
    {"id": "dictionary/primary", "backup": true, "required": true},
    {"id": "dictionary/secondary", "backup": true, "required": true}
  ]
}
```

### Verification scripts

The scripts default to the generic broadcast chain (`IMPORT_FORMAT`, `LIST_FORMATS`, `ACTIVATE_FORMAT`, `DELETE_FORMAT`, `RESTORE_DEFAULT_FORMAT`), the `GenericIme` / `GenericImeNative` log tags, `__GENERICIME_*` markers, and the export path `/data/local/tmp/genericime_format_import/schemes.json`. Legacy action aliases (`--legacy-actions`) are opt-in:

```powershell
python scripts/build_verify.py --format canonical-tsv --format-version 1 --action-prefix io.github.lo0kie.genericime.
python scripts/sync_lsposed_cache.py --module-package io.github.lo0kie.genericime --target-package com.oplus.keyboard
python scripts/verify_schemes.py --skip-build --skip-install --require-format-fields --restore-size <profile-restore-size> --restore-sha256 <profile-restore-sha256>
```

`verify_schemes.py` checks `format`, `builderAdapter`, `resources`, `tables`, `targetIds`, `formatParams` in `$appDataRoot/files/genericime/schema_state.json` and `formats`, `activeFormatId`, `capacity` in the export, while retaining legacy count/active-slot checks, registry/state absence after restore, inline UI text (filename as primary title, file size + entry count as summary, empty custom slots hidden, no `恢复默认方案`), `addPreference key=genericime_*` hook order (imported slots before the last `genericime_import_format`), long-press delete confirmation, and `GenericIme` tag checks. Restore default asserts that `wb.bin`/`wb_down.bin` match the OEM default and `wb_custom.bin` is absent or matches it; expected size/SHA256 come from `--profile-file` (`restore_default_size` / `restore_default_sha256`) or CLI `--restore-size` / `--restore-sha256`, and otherwise are derived directly from the target APK's `assets/resources/wb.bin`. No dictionary size is hardcoded. `sync_lsposed_cache.py` reads `modules_config.db` only and never writes back to it.

## Native builder notes

The native bridge resolves OKIM symbols directly from the loaded library base because the module native library is loaded into Android's isolated native namespace. It uses the following OPlus keyboard ABI points:

- `EngineCreator::getEngine()` at `libengine_jni.so+0x11a04`
- `OKIMSdkImpl::get_session(int)` at `libokim_shared.so+0x25cdf8`
- initialized `ResourceModule` at `session+0x10`
- typed `ResFst` acquisition at `libokim_shared.so+0x2364b8`
- `ResWubiBuilder` constructor at `libokim_shared.so+0x21f488`
- `ResWubiBuilder::build(const char*, const char*, const char*)` at `libokim_shared.so+0x21f5b4`
- builder output buffer at `builder+0x150/+0x158/+0x160`

On the tested device the typed `ResFst` resources used by the Wubi builder are IDs `3` and `4` (`bd1.bin` and `bd2.bin`). The older `9/11` (`bh.bin`/`bl.bin`) values are not `ResFst` on this library version and must not be used.

All offsets above are stored in `app/src/main/java/com/lookie/genericime/compat/KeyboardProfiles.kt` and pushed into `native_bridge.cpp` by `NativeBridge.configure(...)` at runtime. When a new OPlus Keyboard version changes Java obfuscation or native ABI, add a new `KeyboardProfile` with the matching `versionName`/`versionCode` selector and override only the changed fields; keep the `oplus-keyboard-1.9.25.17` profile and the `oplus-keyboard-legacy` profile for older version numbers.

The generated `wb_custom.bin` starts with `OWBD` and ends with `OTLN` plus CRC32. The CRC is computed over all bytes before the 8-byte trailer.

For generic manifests, `NativeBridge.buildTables(inputs, output, adapter, resources)` routes the three resolved tables through the same `ResWubiBuilder` ABI with the profile's resource IDs; `build(...)` is kept as a compatibility wrapper. `inputMode=mirror` replicates one table, `inputMode=concat` merges all normalized tables before replication, and `inputMode=ordered` passes roles in declared order (the current OKIM Wubi builder rejects incoherent three-stream input).

Native debug logging is controlled by `persist.genericime.native.debug`; native logs use the `GenericImeNative` tag.
