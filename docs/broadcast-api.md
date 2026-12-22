# Runtime broadcast API

This document holds the runtime handoff and broadcast command details moved out of `README.md`. The module app has no launcher UI; the Wubi settings page is injected into `com.oplus.keyboard`. All broadcast actions use the prefix `io.github.lo0kie.genericime.`.

## Handoff directory trigger

Trigger by pushing the file into the shared handoff directory and restarting the keyboard app:

```powershell
adb -s 1b1ef3c8 shell 'su -c "mkdir -p /data/local/tmp/genericime_format_import; chmod 0777 /data/local/tmp/genericime_format_import"'
adb -s 1b1ef3c8 push custom.txt /data/local/tmp/genericime_format_import/active.txt
adb -s 1b1ef3c8 shell 'am force-stop com.oplus.keyboard'
adb -s 1b1ef3c8 shell 'am start -n com.oplus.keyboard/.settings.SettingsActivity'
```

For ZIP, push to `active.zip` instead. For TXT, pass `format=baidu-txt` or `format=canonical-tsv` when broadcasting; for manifests pass `format=ime.schema/1`, or neutral legacy `format=ime.schema/0` / `*.schema/1` (and optional `formatVersion`).

Alternatively, while the keyboard process is running:

```powershell
adb -s 1b1ef3c8 push custom.txt /data/local/tmp/custom.txt
adb -s 1b1ef3c8 shell 'am broadcast -a io.github.lo0kie.genericime.IMPORT_FORMAT --es path /data/local/tmp/custom.txt --es format baidu-txt'
```

- The runtime receiver in the keyboard process imports, rebuilds, and stages immediately. State is written to `$appDataRoot/files/genericime/schema_state.json`; previous `wb.bin`/`wb_down.bin` are backed up to `.bak`.
- Up to `capacity` custom formats (3 in the current profile) are stored in `$appDataRoot/files/genericime/schemes/slot1..3`, registered in `registry.json`, and exposed through the Wubi settings page in the keyboard app.
- The private module import root is `/data/user/0/io.github.lo0kie.genericime/files/format_import`; the file provider authority is `io.github.lo0kie.genericime.format_import`.

## Manage custom formats

入口位于小布输入法设置 -> 五笔设置 -> 五笔方案，模块本身无界面；默认使用通用广播命令，同时兼容旧动作别名。

Default generic broadcast commands:

```powershell
adb -s 1b1ef3c8 shell 'am broadcast -a io.github.lo0kie.genericime.IMPORT_FORMAT --es path /data/local/tmp/custom.txt --ei slot 1 --es name 方案一'
adb -s 1b1ef3c8 shell 'am broadcast -a io.github.lo0kie.genericime.LIST_FORMATS'
adb -s 1b1ef3c8 shell 'am broadcast -a io.github.lo0kie.genericime.ACTIVATE_FORMAT --ei slot 2'
adb -s 1b1ef3c8 shell 'am broadcast -a io.github.lo0kie.genericime.DELETE_FORMAT --ei slot 2'
adb -s 1b1ef3c8 shell 'am broadcast -a io.github.lo0kie.genericime.RESTORE_DEFAULT_FORMAT'
```

Legacy action aliases (`IMPORT_SCHEMA`, `LIST_SCHEMES`, `SWITCH_SCHEME`, `DELETE_SCHEME`, `RESTORE_DEFAULT_SCHEME`) remain accepted under the same `io.github.lo0kie.genericime.` prefix for scripts using `--legacy-actions`.

- `slot` accepts `1..3`; omitting it on import auto-allocates the next free slot.
- A fourth auto-import is rejected with `FAIL`; explicit `slot=1..3` replaces that slot.
- `LIST_FORMATS` / `LIST_SCHEMES` writes the export JSON to `/data/local/tmp/genericime_format_import/schemes.json`, containing both legacy keys (`schemes`, `activeSlot`, `fstPair`, `inputPaths`) and generic keys (`formats`, `activeFormatId`, `capacity`, `format`, `builderAdapter`, `resources`, `tables`, `targetIds`, `formatParams`); the module app has no UI.
- Command logs keep `SCHEME_COMMAND` for legacy scripts and add `FORMAT_COMMAND` with `action=<ACTION> slot=<slot> result=<OK|FAIL> detail=<...>`.
- Active format output is staged to the profile's target dictionary files (`wb.bin` and `wb_down.bin` in the current profile).

## Z wildcard switch

The `Z 键通配符` toggle is exposed in `五笔设置` and also controllable by broadcast in the running keyboard process:

```powershell
adb -s 1b1ef3c8 shell 'am broadcast -a io.github.lo0kie.genericime.SET_Z_WILDCARD --ez enabled false -p com.oplus.keyboard'
adb -s 1b1ef3c8 shell 'am broadcast -a io.github.lo0kie.genericime.SET_Z_WILDCARD --ez enabled true -p com.oplus.keyboard'
```

State is stored in the target app's private `genericime_settings/z_wildcard_enabled` file and restored on `Engine.startUp`. Logs use the `GenericIme` / `GenericImeNative` tags and `FORMAT_COMMAND action=io.github.lo0kie.genericime.SET_Z_WILDCARD ...`. Settings preference keys are `genericime_import_format`, `genericime_format_slot_1..3`, `genericime_restore_default_format`, and `genericime_z_wildcard`.
