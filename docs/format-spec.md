# Custom format specification

This document holds the import format details moved out of `README.md`. For trigger commands and runtime API, see [broadcast-api.md](broadcast-api.md).

## Import a custom format

Two import paths are supported:

1. Plain TXT table (Baidu-style or canonical TSV):

```text
a 测试
bb 示例 样例
```

   In a generic manifest, each table declares `sourceFormat: "baidu-txt"` or `"canonical-tsv"`. `canonical-tsv` expects `word<TAB>code` lines; `baidu-txt` accepts `code word...` or `word... code` lines and converts them to canonical TSV.

2. ZIP package (`ime.schema/1` generic manifest, or neutral legacy `ime.schema/0` / `*.schema/1` layout) containing `manifest.json`, `checksums.sha256`, and the `tables/*.txt` files declared by the manifest.

Generic `ime.schema/1` manifest example:

```json
{
  "format": "ime.schema/1",
  "schemaId": "example-scheme",
  "name": "Example Scheme",
  "version": "1",
  "targetPackage": "com.oplus.keyboard",
  "mode": "build",
  "tables": [
    {"role": "primary", "path": "tables/custom_primary.txt", "sourceFormat": "baidu-txt", "encoding": "utf-8", "required": true},
    {"role": "secondary", "path": "tables/wb98.txt", "sourceFormat": "canonical-tsv", "required": false},
    {"role": "aux", "path": "tables/wbnew.txt", "sourceFormat": "canonical-tsv", "required": false}
  ],
  "builder": {
    "adapter": "okim.res-wubi-builder/3-stream",
    "inputs": ["primary", "secondary", "aux"],
    "inputMode": "ordered",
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

Role aliases (`primary`/`wb86`/`86`, `secondary`/`wb98`/`98`, `aux`/`wbnew`/`new`/`06`) are normalized by `FormatIds`; generic manifests may also declare arbitrary safe role names such as `extension`. Logical target IDs map to actual files through the active `KeyboardProfile`: for the current OPlus profile, `dictionary/primary` -> `files/resources/wb.bin` and `dictionary/secondary` -> `files/resources/wb_down.bin`; `wb_custom.bin` is the staging/output file. The builder adapter `okim.res-wubi-builder/3-stream` takes three table inputs and two `ResFst` resource IDs from the profile. `inputMode` supports `mirror` (one table replicated to all three inputs), `concat` (merge all normalized source tables into one coherent table and replicate it), and `ordered` (map declared roles in order; the current OKIM Wubi builder may reject incoherent streams).

Neutral legacy `ime.schema/0` / `*.schema/1` packages use `slots` (`wb86`/`wb98`/`wbnew`), `builder.fstPair`, and `activation.targets`; `LegacyV1ManifestAdapter` translates them to `ime.schema/1` without changing the module identity (`io.github.lo0kie.genericime`) or native bridge (`genericime_native`).
