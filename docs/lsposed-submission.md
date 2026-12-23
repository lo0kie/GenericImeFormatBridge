# LSPosed module repository submission

This module follows the LSPosed module repository conventions used by OFont:

- Product name: `Generic IME Format Bridge` (Gradle root project `GenericImeFormatBridge`)
- Package name / applicationId: `io.github.lo0kie.genericime`
- Namespace: `com.lookie.genericime`
- Module entry: `com.lookie.genericime.GenericImeHookEntry` (YukiHook 1.5.2, `@YukiHookLibXposedEntry(targetApiVersion=102, scope=["com.oplus.keyboard"], staticScope=true, hotReload=AUTO)`); KSP generates `com.lookie.genericime.GenericImeHookEntry_YukiHookXposedInit` and `META-INF/xposed/java_init.list`
- Module metadata: KSP-generated `META-INF/xposed/module.prop` with `minApiVersion=101`, `targetApiVersion=102`, `staticScope=true`, `autoHotReload=true`
- Scope: `com.oplus.keyboard` declared in KSP-generated `META-INF/xposed/scope.list`
- Native asset/lib: `assets/genericime_native.so` / `libgenericime_native.so`; JNI prefix `Java_com_lookie_genericime_core_NativeBridge_`; CMake project `genericime`
- Log tags: `GenericIme`, `GenericImeNative`; native debug property `persist.genericime.native.debug`
- Repository metadata: `README.md`, `LICENSE`, `docs/architecture.md`, `docs/format-spec.md`, `docs/broadcast-api.md`, `docs/build-and-release.md`, `.github/workflows/release.yml`

## Format compatibility notes for submission

The module identity above is fully generic. Import formats are generalized behind it:

- `ime.schema/1` is the generic manifest format; neutral legacy `ime.schema/0` / `*.schema/1` layouts remain supported through `LegacyV1ManifestAdapter`.
- TXT tables may declare `sourceFormat: "baidu-txt"` or `"canonical-tsv"`; the builder adapter is `okim.res-wubi-builder/3-stream`.
- Logical target IDs (`dictionary/primary`, `dictionary/secondary`) map to the active profile's dictionary files; version-specific values stay in `KeyboardProfiles.kt`.
- Broadcast actions use the `io.github.lo0kie.genericime.` prefix, with generic command names (`IMPORT_FORMAT`, `LIST_FORMATS`, `ACTIVATE_FORMAT`, `DELETE_FORMAT`, `RESTORE_DEFAULT_FORMAT`, `SET_Z_WILDCARD`) as the default chain and legacy action aliases accepted for compatibility. The export path is `/data/local/tmp/genericime_format_import/schemes.json`.
- Private paths: module import root `/data/user/0/io.github.lo0kie.genericime/files/format_import`, keyboard private dir `$appDataRoot/files/genericime`, settings dir `$appDataRoot/files/genericime_settings`, provider authority `io.github.lo0kie.genericime.format_import`.
- The module has no launcher UI; device verification scripts do not restart `system_server` or `lspd` and do not simulate taps.

Submission steps:

1. Publish the source repository publicly.
2. Publish the signed APK on a GitHub Release.
3. Open `README.md` and set the repository description and homepage.
4. Submit the package name at <https://modules.lsposed.org/submission>.
5. Store the repository token as the GitHub Actions secret `MODULES_REPO_TOKEN` when enabling module repository updates.
