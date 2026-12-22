#!/usr/bin/env python3
"""Build/install and verify generic format management + inline Wubi UI.

Constraints preserved: never reboot/soft-reboot system or lspd, never simulate
taps, and write all temporary artifacts under the project root `.temp/`.
Generic format commands, paths, tags, and field assertions are the default;
legacy action aliases remain opt-in.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import math
import re
import shlex
import subprocess
import sys
import time
import zipfile
from dataclasses import dataclass
from pathlib import Path

from jsonschema import Draft202012Validator

sys.dont_write_bytecode = True
if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")

from adb_helper import (
    DEFAULT_FORMAT,
    DEFAULT_LEGACY_FORMAT,
    DEFAULT_MODULE_PACKAGE,
    DEFAULT_SERIAL,
    DEFAULT_TARGET_PACKAGE,
    PROJECT_ROOT,
    AdbRunner,
    Logger,
    add_argparse_defaults,
    find_json_value,
    format_extras,
    parse_json_safe,
    resolve_action_prefix,
    resolve_broadcast_action,
    run_external,
    scheme_count_from_text,
    utc_stamp,
)
from sync_lsposed_cache import sync_lsposed_cache

EXPORT_DIR = "/data/local/tmp/genericime_format_import"
EXPORT_FILE = f"{EXPORT_DIR}/schemes.json"
UI_DUMP_PATH = "/data/local/tmp/wubi_settings.xml"
OEM_ASSET_ENTRY = "assets/resources/wb.bin"
POLL_READY_MARK = "__GENERICIME_POLL_READY__"
POLL_TIMEOUT_MARK = "__GENERICIME_POLL_TIMEOUT__"
POLL_INTERVAL = 0.25
DEFAULT_BUILDER_ADAPTER = "okim.res-wubi-builder/3-stream"
DEFAULT_RESOURCES = (3, 4)
DEFAULT_TABLE_ROLES = ("primary", "secondary", "aux")
DEFAULT_TARGET_IDS = ("dictionary/primary", "dictionary/secondary")
LEGACY_TABLE_KEYS = {"wb86", "wb98", "wbnew"}
LEGACY_TARGET_IDS = {"wb.bin", "wb_down.bin"}
STATE_FORMAT_FIELDS = (
    "format", "builderAdapter", "resources", "tables", "targetIds", "formatParams",
)
EXPORT_FORMAT_FIELDS = ("formats", "activeFormatId", "capacity")
EXPORT_SCHEMA = {
    "type": "object",
    "properties": {
        "formats": {"type": "array", "items": {"type": "object"}},
        "schemes": {"type": "array", "items": {"type": "object"}},
        "activeFormatId": {"type": ["string", "null"]},
        "capacity": {"type": ["integer", "string"]},
    },
}


def _q(value: str) -> str:
    return shlex.quote(value)


def _device_shell(
    adb: AdbRunner,
    script: str,
    *,
    as_root: bool = True,
) -> subprocess.CompletedProcess[str]:
    if as_root:
        return adb.su(script, allow_failure=True)
    escaped = script.replace("'", "'\"'\"'")
    return adb.shell("sh -c '" + escaped + "'", allow_failure=True)


def _device_poll(
    adb: AdbRunner,
    body: str,
    timeout: float,
    *,
    interval: float = POLL_INTERVAL,
    as_root: bool = True,
) -> str | None:
    """Run one device shell command polling until ``body`` prints READY + payload."""
    deadline = max(1, int(math.ceil(max(0.0, timeout))))
    script = "\n".join(
        [
            "SECONDS=0",
            f'while [ "$SECONDS" -lt {deadline} ]; do',
            body,
            f"  sleep {interval}",
            "done",
            f"echo {POLL_TIMEOUT_MARK}",
        ]
    )
    stdout = _device_shell(adb, script, as_root=as_root).stdout
    lines = stdout.splitlines()
    for index, line in enumerate(lines):
        if line == POLL_READY_MARK or line.startswith(POLL_READY_MARK + " "):
            return "\n".join(lines[index + 1:])
    return None


def device_paths(target_package: str) -> dict[str, str]:
    files_dir = f"/data/user/0/{target_package}/files"
    resources = f"{files_dir}/resources"
    return {
        "registry": f"{files_dir}/genericime/schemes/registry.json",
        "state": f"{files_dir}/genericime/schema_state.json",
        "resources": resources,
        "wb_bin": f"{resources}/wb.bin",
        "wb_down_bin": f"{resources}/wb_down.bin",
        "wb_custom_bin": f"{resources}/wb_custom.bin",
    }


REGISTRY_PATH = device_paths(DEFAULT_TARGET_PACKAGE)["registry"]
STATE_PATH = device_paths(DEFAULT_TARGET_PACKAGE)["state"]
RESOURCES = device_paths(DEFAULT_TARGET_PACKAGE)["resources"]
WB_BIN = device_paths(DEFAULT_TARGET_PACKAGE)["wb_bin"]
WB_DOWN_BIN = device_paths(DEFAULT_TARGET_PACKAGE)["wb_down_bin"]
WB_CUSTOM_BIN = device_paths(DEFAULT_TARGET_PACKAGE)["wb_custom_bin"]
SETTINGS_ACTIVITY = f"{DEFAULT_TARGET_PACKAGE}/.settings.SettingsActivity"
SETTINGS_ACTION = f"{DEFAULT_TARGET_PACKAGE}.action.setting_input_wubi"


@dataclass(frozen=True)
class VerifyProfile:
    restore_default_size: int | None = None
    restore_default_sha256: str | None = None
    format_id: str = DEFAULT_FORMAT
    builder_adapter: str = DEFAULT_BUILDER_ADAPTER
    resources: tuple[int, ...] = DEFAULT_RESOURCES
    table_roles: tuple[str, ...] = DEFAULT_TABLE_ROLES
    target_ids: tuple[str, ...] = DEFAULT_TARGET_IDS
    capacity: int = 3


def _parse_csv(value: str) -> tuple[str, ...]:
    return tuple(item.strip() for item in str(value).split(",") if item.strip())


def _parse_int_csv(value: str) -> tuple[int, ...]:
    return tuple(int(item.strip()) for item in str(value).split(",") if item.strip())


def load_profile(args: argparse.Namespace) -> VerifyProfile:
    data: dict[str, object] = {}
    if args.profile_file is not None:
        loaded = json.loads(args.profile_file.read_text(encoding="utf-8"))
        if not isinstance(loaded, dict):
            raise ValueError(f"profile file must contain a JSON object: {args.profile_file}")
        data = loaded

    def pick(*names: str) -> object:
        for name in names:
            if name in data and data[name] is not None:
                return data[name]
        return None

    raw_size = args.restore_size if args.restore_size is not None else pick(
        "restore_default_size", "restoreDefaultSize", "restoreSize",
    )
    restore_size = int(raw_size) if raw_size not in (None, "") else None
    raw_sha = args.restore_sha256 if args.restore_sha256 is not None else pick(
        "restore_default_sha256", "restoreDefaultSha256", "restoreSha256",
    )
    restore_sha = str(raw_sha).strip().lower() if raw_sha not in (None, "") else None
    format_id = args.expected_format or pick("format", "formatId") or DEFAULT_FORMAT
    builder_adapter = args.builder_adapter or pick("builder_adapter", "builderAdapter") or DEFAULT_BUILDER_ADAPTER
    raw_resources = args.resources or pick("resources", "defaultBuilderResources")
    resources = (
        _parse_int_csv(",".join(str(v) for v in raw_resources))
        if isinstance(raw_resources, list)
        else _parse_int_csv(str(raw_resources))
    ) if raw_resources is not None else DEFAULT_RESOURCES
    raw_tables = args.table_roles or pick("table_roles", "tableRoles", "roleOrder")
    table_roles = (
        tuple(str(v).strip() for v in raw_tables)
        if isinstance(raw_tables, list)
        else _parse_csv(str(raw_tables))
    ) if raw_tables is not None else DEFAULT_TABLE_ROLES
    raw_targets = args.target_ids or pick("target_ids", "targetIds", "dictionaryNames")
    target_ids = (
        tuple(str(v).strip() for v in raw_targets)
        if isinstance(raw_targets, list)
        else _parse_csv(str(raw_targets))
    ) if raw_targets is not None else DEFAULT_TARGET_IDS
    capacity = (
        args.capacity if args.capacity is not None
        else (pick("capacity", "maxSlots") or 3)
    )
    return VerifyProfile(
        restore_default_size=restore_size,
        restore_default_sha256=restore_sha,
        format_id=str(format_id),
        builder_adapter=str(builder_adapter),
        resources=resources,
        table_roles=table_roles,
        target_ids=target_ids,
        capacity=int(capacity),
    )


def _slot_from_format_id(value: object) -> int | None:
    text = str(value).strip()
    if text.isdigit():
        return int(text)
    match = re.fullmatch(r"slot(\d+)", text, re.IGNORECASE)
    return int(match.group(1)) if match else None


def _is_supported_format(value: object, expected: str) -> bool:
    """Accept the generic format, neutral legacy format, or neutral *.schema/1 alias."""
    text = str(value).strip()
    if text in (expected, DEFAULT_FORMAT, DEFAULT_LEGACY_FORMAT):
        return True
    return re.fullmatch(r"[A-Za-z0-9_.-]+\.schema/1", text) is not None

SCHEME_FIXTURES = {
    1: "a 测试\nbb 示例\ncc 样例\n",
    2: "a 测试二\nbb 示例二\ncc 样例二\n",
    3: "a 测试三\nbb 示例三\ncc 样例三\n",
}
SCHEME_NAMES = {1: "方案一", 2: "方案二", 3: "方案三"}


class Verifier:
    def __init__(self, args: argparse.Namespace) -> None:
        self.args = args
        self.project_dir: Path = args.project_dir.resolve()
        self.work_dir: Path = args.work_dir.resolve()
        self.apk_path: Path = args.apk_path.resolve()
        self.run_tag = args.run_tag or utc_stamp()
        self.run_dir = self.work_dir / f"run_{self.run_tag}"
        self.logger = Logger(self.run_dir)
        self.adb = AdbRunner(self.logger, args.serial, args.adb)
        self.failures: list[str] = []
        self.target_package = args.keyboard_package or args.target_package
        self.paths = device_paths(self.target_package)
        self.settings_activity = args.settings_activity or f"{self.target_package}/.settings.SettingsActivity"
        self.settings_action = f"{self.target_package}.action.setting_input_wubi"
        self.action_prefix = resolve_action_prefix(args.module_package, args.action_prefix)
        self.profile = load_profile(args)
        self.use_generic_actions = args.use_generic_actions
        self.require_format_fields = args.require_format_fields or args.use_generic_actions
        self.import_format = args.format or (self.profile.format_id if self.use_generic_actions else None)

    def log(self, message: str) -> None:
        self.logger.log(message)

    def fail(self, message: str) -> None:
        self.log("CHECK_FAILED: " + message)
        self.failures.append(message)

    def ensure_fixtures(self) -> None:
        self.work_dir.mkdir(parents=True, exist_ok=True)
        for slot, content in SCHEME_FIXTURES.items():
            path = self.work_dir / f"scheme{slot}.txt"
            if not path.is_file():
                path.write_text(content, encoding="utf-8", newline="\n")
                self.log(f"FIXTURE_CREATED: {path}")
            else:
                self.log(f"FIXTURE_EXISTS: {path}")

    def build(self) -> None:
        if self.args.skip_build or self.args.skip_install:
            self.log("SKIP_BUILD")
            return
        gradlew = self.project_dir / "gradlew.bat"
        if not gradlew.is_file():
            gradlew = self.project_dir / "gradlew"
        if not gradlew.is_file():
            raise FileNotFoundError(f"gradlew not found under {self.project_dir}")
        run_external(
            self.logger,
            [str(gradlew), "-p", str(self.project_dir), ":app:assembleDebug", "--no-daemon"],
            cwd=self.project_dir,
        )
        if not self.apk_path.is_file():
            raise FileNotFoundError(f"APK not found after build: {self.apk_path}")

    def install(self) -> None:
        if self.args.skip_install:
            self.log("SKIP_INSTALL")
            return
        if not self.apk_path.is_file():
            raise FileNotFoundError(f"APK not found: {self.apk_path}")
        self.adb.run(["install", "-r", str(self.apk_path)])

    def prepare_export_file(self) -> None:
        script = "; ".join(
            [
                f"mkdir -p {shlex.quote(EXPORT_DIR)}",
                f"chmod 777 {shlex.quote(EXPORT_DIR)}",
                f": > {shlex.quote(EXPORT_FILE)}",
                f"chmod 666 {shlex.quote(EXPORT_FILE)}",
            ]
        )
        self.adb.su(script)

    def prepare_keyboard(self) -> None:
        self.prepare_export_file()
        self.adb.shell(f"am force-stop {shlex.quote(self.target_package)}")
        self.adb.shell(f"am start -n {shlex.quote(self.settings_activity)}")
        body = (
            f"  pid=$(pidof {_q(self.target_package)} 2>/dev/null || true)\n"
            '  if [ -n "$pid" ]; then\n'
            f"    echo {POLL_READY_MARK}\n"
            "    printf '%s\\n' \"$pid\"\n"
            "    exit 0\n"
            "  fi"
        )
        payload = _device_poll(self.adb, body, 10.0, as_root=False)
        pids = payload.split() if payload else []
        if not pids:
            self.fail(f"{self.target_package} is not running after SettingsActivity launch")
        else:
            self.log("KEYBOARD_RUNNING: " + " ".join(pids))

    def send_broadcast(self, action: str, extras: list[str] | None = None) -> None:
        full_action = resolve_broadcast_action(
            action,
            prefix=self.action_prefix,
            use_generic=self.use_generic_actions,
        )
        self.adb.broadcast(full_action, extras or [])

    def import_extras(self, slot: int, remote_txt: str) -> list[str]:
        extras = [
            "--es", "path", remote_txt,
            "--ei", "slot", str(slot),
            "--es", "name", SCHEME_NAMES[slot],
        ]
        extras.extend(format_extras(self.import_format, self.args.format_version))
        return extras

    def wait_registry(self, timeout: float) -> bool:
        body = "\n".join(
            [
                f"  sz=$(stat -c %s {_q(self.paths['registry'])} 2>/dev/null || echo 0)",
                '  if [ "${sz:-0}" -gt 0 ]; then',
                f"    echo {POLL_READY_MARK} size=$sz",
                "    exit 0",
                "  fi",
            ]
        )
        return _device_poll(self.adb, body, timeout) is not None

    def wait_export(self, timeout: float = 30.0) -> str | None:
        body = "\n".join(
            [
                f"  text=$(cat {_q(EXPORT_FILE)} 2>/dev/null || true)",
                "  if printf '%s\\n' \"$text\" | grep -q '\"schemes\"' "
                "&& printf '%s\\n' \"$text\" | grep -q '\"activeSlot\"'; then",
                f"    echo {POLL_READY_MARK}",
                "    printf '%s\\n' \"$text\"",
                "    exit 0",
                "  fi",
                "  if printf '%s\\n' \"$text\" | grep -q '\"formats\"' "
                "&& (printf '%s\\n' \"$text\" | grep -q '\"activeFormatId\"' "
                "|| printf '%s\\n' \"$text\" | grep -q '\"capacity\"'); then",
                f"    echo {POLL_READY_MARK}",
                "    printf '%s\\n' \"$text\"",
                "    exit 0",
                "  fi",
            ]
        )
        return _device_poll(self.adb, body, timeout)

    def save_device_text(self, path: str, local_name: str, *, as_root: bool = True) -> str:
        return self.adb.save_device_text(path, local_name, as_root=as_root)

    def assert_scheme_count(self, text: str, max_allowed: int, label: str, expected: int = -1) -> None:
        count = scheme_count_from_text(text)
        if count is None:
            self.fail(f"{label}: cannot parse scheme count from schemes.json")
            return
        self.log(f"CHECK {label}: schemeCount={count} maxAllowed={max_allowed}")
        if count > self.profile.capacity:
            self.fail(f"{label}: schemeCount={count} exceeds hard cap {self.profile.capacity}")
        if count > max_allowed:
            self.fail(f"{label}: schemeCount={count} exceeds expected max {max_allowed}")
        if expected >= 0 and count != expected:
            self.fail(f"{label}: schemeCount={count} expected {expected}")

    def assert_active_slot(self, registry_text: str, expected_slot: int, label: str) -> None:
        value = find_json_value(parse_json_safe(registry_text), "activeSlot")
        if value is None:
            self.fail(f"{label}: activeSlot missing in registry.json")
            return
        self.log(f"CHECK {label}: activeSlot={value} expected={expected_slot}")
        if str(value) != str(expected_slot):
            self.fail(f"{label}: activeSlot={value} expected {expected_slot}")

    def _assert_resources(self, value: object, label: str) -> None:
        if not isinstance(value, list) or not all(
            isinstance(item, int) and not isinstance(item, bool) for item in value
        ):
            self.fail(f"{label}: resources must be an int list, got {value!r}")
            return
        if value != list(self.profile.resources):
            self.fail(f"{label}: resources={value} expected {list(self.profile.resources)}")

    def _assert_entry_format_fields(self, entry: object, label: str) -> None:
        if not isinstance(entry, dict):
            return
        for field in STATE_FORMAT_FIELDS:
            if field not in entry:
                continue
            value = entry[field]
            if field == "format":
                if not _is_supported_format(value, self.profile.format_id):
                    self.fail(f"{label}: entry format={value!r} expected {self.profile.format_id!r}")
            elif field == "builderAdapter":
                if value != self.profile.builder_adapter:
                    self.fail(f"{label}: builderAdapter={value!r} expected {self.profile.builder_adapter!r}")
            elif field == "resources":
                self._assert_resources(value, label)
            elif field == "tables" and (not isinstance(value, dict) or not value):
                self.fail(f"{label}: tables must be a non-empty object")
            elif field == "targetIds" and not isinstance(value, list):
                self.fail(f"{label}: targetIds must be a list")
            elif field == "formatParams" and not isinstance(value, dict):
                self.fail(f"{label}: formatParams must be an object")

    def assert_state_format_fields(self, state_text: str, label: str) -> None:
        parsed = parse_json_safe(state_text)
        if not isinstance(parsed, dict):
            if self.require_format_fields:
                self.fail(f"{label}: schema_state.json is not a JSON object")
            else:
                self.log(f"GENERIC_STATE_FIELDS_ABSENT {label}: schema_state.json not parseable (legacy mode)")
            return
        present = [key for key in STATE_FORMAT_FIELDS if key in parsed]
        if not present:
            if self.require_format_fields:
                self.fail(f"{label}: missing generic state fields {STATE_FORMAT_FIELDS}")
            else:
                self.log(f"GENERIC_STATE_FIELDS_ABSENT {label}: {STATE_FORMAT_FIELDS} (legacy mode)")
            return
        self.log(f"CHECK {label}: genericStateFields={','.join(present)}")

        for field in STATE_FORMAT_FIELDS:
            if field not in parsed:
                if self.require_format_fields:
                    self.fail(f"{label}: {field} missing in schema_state.json")
                continue
            value = parsed[field]
            if field == "format":
                self.log(f"CHECK {label}: format={value!r}")
                if not _is_supported_format(value, self.profile.format_id):
                    self.fail(f"{label}: format={value!r} expected {self.profile.format_id!r}")
            elif field == "builderAdapter":
                self.log(f"CHECK {label}: builderAdapter={value!r}")
                if value != self.profile.builder_adapter:
                    self.fail(f"{label}: builderAdapter={value!r} expected {self.profile.builder_adapter!r}")
            elif field == "resources":
                self.log(f"CHECK {label}: resources={value!r}")
                self._assert_resources(value, label)
            elif field == "tables":
                self.log(f"CHECK {label}: tables={value!r}")
                if not isinstance(value, dict) or not value:
                    self.fail(f"{label}: tables must be a non-empty object")
                else:
                    allowed_roles = set(self.profile.table_roles) | LEGACY_TABLE_KEYS
                    keys = {str(key).lower() for key in value}
                    if not keys.issubset(allowed_roles):
                        self.fail(f"{label}: unknown table roles {sorted(keys - allowed_roles)}")
                    if not ({"primary", "wb86"} & keys):
                        self.fail(f"{label}: primary table role missing in tables={sorted(keys)}")
            elif field == "targetIds":
                self.log(f"CHECK {label}: targetIds={value!r}")
                if not isinstance(value, list):
                    self.fail(f"{label}: targetIds must be a list")
                else:
                    allowed_targets = (
                        set(self.profile.target_ids)
                        | LEGACY_TARGET_IDS
                        | {"dictionary/wb.bin", "dictionary/wb_down.bin"}
                    )
                    unknown = [str(item) for item in value if str(item) not in allowed_targets]
                    if unknown:
                        self.fail(f"{label}: unknown targetIds {unknown}")
                    elif self.require_format_fields and not value:
                        self.fail(f"{label}: targetIds is empty")
            elif field == "formatParams":
                self.log(f"CHECK {label}: formatParams={value!r}")
                if not isinstance(value, dict):
                    self.fail(f"{label}: formatParams must be an object")

    def assert_export_format_fields(
        self,
        export_text: str,
        label: str,
        expected_slot: int | None = None,
    ) -> None:
        parsed = parse_json_safe(export_text)
        if not isinstance(parsed, dict):
            if self.require_format_fields:
                self.fail(f"{label}: export schemes.json is not a JSON object")
            else:
                self.log(f"GENERIC_EXPORT_FIELDS_ABSENT {label}: schemes.json not parseable (legacy mode)")
            return
        schema_errors = sorted(
            Draft202012Validator(EXPORT_SCHEMA).iter_errors(parsed),
            key=lambda error: [str(part) for part in error.path],
        )
        if schema_errors:
            detail = "; ".join(
                f"{'.'.join(str(part) for part in error.path) or '<root>'}: {error.message}"
                for error in schema_errors[:3]
            )
            if self.require_format_fields:
                self.fail(f"{label}: export schema invalid: {detail}")
            else:
                self.log(f"GENERIC_EXPORT_SCHEMA_INVALID {label}: {detail} (legacy mode)")
        present = [key for key in EXPORT_FORMAT_FIELDS if key in parsed]
        if not present:
            if self.require_format_fields:
                self.fail(f"{label}: missing generic export fields {EXPORT_FORMAT_FIELDS}")
            else:
                self.log(f"GENERIC_EXPORT_FIELDS_ABSENT {label}: {EXPORT_FORMAT_FIELDS} (legacy mode)")
            return
        self.log(f"CHECK {label}: genericExportFields={','.join(present)}")
        for field in EXPORT_FORMAT_FIELDS:
            if field not in parsed and self.require_format_fields:
                self.fail(f"{label}: {field} missing in export")

        formats = parsed.get("formats")
        if formats is not None:
            if not isinstance(formats, list):
                self.fail(f"{label}: formats must be a list")
            else:
                self.log(f"CHECK {label}: formats={len(formats)}")
                schemes = parsed.get("schemes")
                if isinstance(schemes, list) and len(formats) != len(schemes):
                    self.fail(f"{label}: formats={len(formats)} differs from schemes={len(schemes)}")
                for entry in formats:
                    self._assert_entry_format_fields(entry, label)

        capacity = parsed.get("capacity")
        if capacity is not None:
            self.log(f"CHECK {label}: capacity={capacity!r}")
            if str(capacity) != str(self.profile.capacity):
                self.fail(f"{label}: capacity={capacity} expected {self.profile.capacity}")

        active_format_id = (
            parsed.get("activeFormatId")
            if "activeFormatId" in parsed
            else find_json_value(parsed, "activeFormatId")
        )
        if active_format_id is not None:
            self.log(f"CHECK {label}: activeFormatId={active_format_id!r}")
            if expected_slot is not None:
                slot = _slot_from_format_id(active_format_id)
                if slot is not None and slot != expected_slot:
                    self.fail(f"{label}: activeFormatId={active_format_id!r} expected slot {expected_slot}")
                elif slot is None and active_format_id not in (
                    self.profile.format_id, DEFAULT_LEGACY_FORMAT
                ):
                    self.fail(f"{label}: activeFormatId={active_format_id!r} unexpected")

    def assert_registry_and_state_absent(self, label: str) -> None:
        script = "for p in %s %s; do sz=$(stat -c %%s \"$p\" 2>/dev/null || echo -1); echo \"$p $sz\"; done" % (
            _q(self.paths["registry"]),
            _q(self.paths["state"]),
        )
        sizes: dict[str, int] = {}
        for line in _device_shell(self.adb, script).stdout.splitlines():
            parts = line.rsplit(" ", 1)
            if len(parts) == 2 and re.fullmatch(r"-?\d+", parts[1]):
                sizes[parts[0]] = int(parts[1])
        for key, name in (("registry", "registry.json"), ("state", "schema_state.json")):
            size = sizes.get(self.paths[key], -1)
            if size in (-1, 0):
                self.log(f"CHECK {label}: {name} absent (size={size})")
            else:
                self.fail(f"{label}: {name} still exists with size={size}")

    def oem_default_digest(self) -> tuple[int | None, str | None]:
        """Derive the target keyboard's built-in OEM wb.bin (size, sha256)."""
        pm = self.adb.shell(f"pm path {_q(self.target_package)}", allow_failure=True).stdout
        apk = next(
            (line.strip().split(":", 1)[1] for line in pm.splitlines()
             if line.strip().startswith("package:")),
            None,
        )
        if not apk:
            return None, None
        script = (
            f"APK={_q(apk)}; ENTRY={_q(OEM_ASSET_ENTRY)}; "
            'HASH=$(unzip -p "$APK" "$ENTRY" 2>/dev/null | sha256sum | cut -d" " -f1); '
            'SIZE=$(unzip -p "$APK" "$ENTRY" 2>/dev/null | wc -c | tr -d "[:space:]"); '
            'echo "OEM_HASH=$HASH"; echo "OEM_SIZE=$SIZE"'
        )
        out = _device_shell(self.adb, script).stdout
        size_match = re.search(r"OEM_SIZE=(\d+)", out)
        hash_match = re.search(r"OEM_HASH=([0-9a-fA-F]{64})", out)
        size = int(size_match.group(1)) if size_match else None
        digest = hash_match.group(1).lower() if hash_match else None
        if size and digest:
            return size, digest
        local_apk = self.work_dir / "target_base.apk"
        self.adb.pull(apk, local_apk, allow_failure=True)
        if local_apk.is_file():
            try:
                with zipfile.ZipFile(local_apk) as archive:
                    data = archive.read(OEM_ASSET_ENTRY)
                return len(data), hashlib.sha256(data).hexdigest()
            except (OSError, KeyError, zipfile.BadZipFile) as exc:
                self.log(f"WARN: cannot read OEM asset from local APK: {exc}")
        return None, None

    def assert_restore_default(self) -> None:
        """Assert default restore matches the target keyboard's OEM built-in dictionary."""
        expected_size = self.profile.restore_default_size
        expected_sha = self.profile.restore_default_sha256
        if expected_size is None or expected_sha is None:
            oem_size, oem_sha = self.oem_default_digest()
            if expected_size is None:
                expected_size = oem_size
            if expected_sha is None and self.profile.restore_default_size is None:
                expected_sha = oem_sha
        self.log(f"RESTORE_EXPECTED: size={expected_size} sha256={expected_sha}")

        size_rule = (
            f'[ "${{s1:-0}}" -eq {expected_size} ] && '
            f'[ "${{s2:-0}}" -eq {expected_size} ] && '
            f'( [ "${{s3:-0}}" -eq 0 ] || [ "${{s3:-0}}" -eq {expected_size} ] )'
            if expected_size is not None
            else '[ "${s1:-0}" -gt 0 ] && [ "${s1:-0}" -eq "${s2:-0}" ] '
            '&& ( [ "${s3:-0}" -eq 0 ] || [ "${s3:-0}" -eq "${s1:-0}" ] )'
        )
        body = "\n".join(
            [
                f"  p1={_q(self.paths['wb_bin'])}",
                f"  p2={_q(self.paths['wb_down_bin'])}",
                f"  p3={_q(self.paths['wb_custom_bin'])}",
                '  s1=$(stat -c %s "$p1" 2>/dev/null || echo 0)',
                '  s2=$(stat -c %s "$p2" 2>/dev/null || echo 0)',
                '  s3=$(stat -c %s "$p3" 2>/dev/null || echo 0)',
                f"  if {size_rule}; then",
                f"    echo {POLL_READY_MARK}",
                '    printf "STAT wb.bin %s\\n" "$s1"',
                '    printf "STAT wb_down.bin %s\\n" "$s2"',
                '    printf "STAT wb_custom.bin %s\\n" "$s3"',
                '    sha256sum "$p1" "$p2" 2>/dev/null || true',
                '    if [ "${s3:-0}" -gt 0 ]; then sha256sum "$p3" 2>/dev/null || true; fi',
                "    exit 0",
                "  fi",
            ]
        )
        payload = _device_poll(self.adb, body, self.args.poll_timeout_sec)
        if payload is None:
            self.fail(
                f"RESTORE_DEFAULT_SCHEME: OEM default dictionaries did not settle "
                f"within {self.args.poll_timeout_sec}s"
            )
            return
        sizes: dict[str, int] = {}
        hashes: dict[str, str] = {}
        for line in payload.splitlines():
            stat_match = re.match(r"STAT (wb\.bin|wb_down\.bin|wb_custom\.bin) (\d+)", line)
            if stat_match:
                sizes[stat_match.group(1)] = int(stat_match.group(2))
                continue
            sha_match = re.match(r"\s*([0-9a-fA-F]{64})\s+(\S+)", line)
            if sha_match:
                name = Path(sha_match.group(2)).name
                if name in ("wb.bin", "wb_down.bin", "wb_custom.bin"):
                    hashes[name] = sha_match.group(1).lower()

        for name in ("wb.bin", "wb_down.bin", "wb_custom.bin"):
            size = sizes.get(name, 0)
            self.log(f"RESTORE_STAGED_SIZE {name}: {size} sha256={hashes.get(name, 'none')}")

        reference_sha = expected_sha or hashes.get("wb.bin")
        for name in ("wb.bin", "wb_down.bin"):
            size = sizes.get(name, 0)
            digest = hashes.get(name)
            if expected_size is not None and size != expected_size:
                self.fail(f"RESTORE_DEFAULT_SCHEME: {name} size={size} expected {expected_size}")
            elif size <= 0:
                self.fail(f"RESTORE_DEFAULT_SCHEME: {name} missing or empty")
            if expected_sha is not None and digest != expected_sha:
                self.fail(f"RESTORE_DEFAULT_SCHEME: {name} sha256={digest} expected {expected_sha}")
            elif expected_sha is None and reference_sha is not None and digest != reference_sha:
                self.fail(f"RESTORE_DEFAULT_SCHEME: {name} sha256={digest} differs from OEM default {reference_sha}")
            else:
                self.log(f"CHECK RESTORE_DEFAULT: {name} matches OEM default")

        custom_size = sizes.get("wb_custom.bin", 0)
        if custom_size == 0:
            self.log("CHECK RESTORE_DEFAULT: wb_custom.bin absent (OEM default staged directly)")
        else:
            custom_sha = hashes.get("wb_custom.bin")
            if expected_size is not None and custom_size != expected_size:
                self.fail(
                    f"RESTORE_DEFAULT_SCHEME: wb_custom.bin size={custom_size} expected {expected_size}"
                )
            if expected_sha is not None and custom_sha != expected_sha:
                self.fail(
                    f"RESTORE_DEFAULT_SCHEME: wb_custom.bin sha256={custom_sha} expected {expected_sha}"
                )
            elif expected_sha is None and reference_sha is not None and custom_sha != reference_sha:
                self.fail(
                    f"RESTORE_DEFAULT_SCHEME: wb_custom.bin sha256={custom_sha} "
                    f"differs from OEM default {reference_sha}"
                )
            else:
                self.log("CHECK RESTORE_DEFAULT: wb_custom.bin matches OEM default")

    def verify_backend(self) -> None:
        step_delay = max(self.args.step_delay_ms, 100) / 1000.0
        wait_delay = max(self.args.wait_delay_ms, 100) / 1000.0

        for slot in (1, 2, 3):
            local_txt = self.work_dir / f"scheme{slot}.txt"
            if not local_txt.is_file():
                raise FileNotFoundError(f"Scheme fixture missing: {local_txt}")
            remote_txt = f"/data/local/tmp/scheme{slot}.txt"
            self.adb.push(local_txt, remote_txt)
            self.send_broadcast(
                "IMPORT_SCHEMA",
                self.import_extras(slot, remote_txt),
            )
            if not self.wait_registry(self.args.poll_timeout_sec):
                self.fail(f"IMPORT_SCHEMA slot={slot}: registry.json did not appear within {self.args.poll_timeout_sec}s")
            time.sleep(step_delay)
            reg = self.save_device_text(self.paths["registry"], f"registry_after_import_{slot}.json")
            state_text = self.save_device_text(self.paths["state"], f"schema_state_after_import_{slot}.json")
            self.assert_state_format_fields(state_text, f"IMPORT_STATE_SLOT_{slot}")
            self.log(f"IMPORT_REGISTRY_SNAPSHOT slot={slot} bytes={len(reg.encode('utf-8'))}")

        self.prepare_export_file()
        self.send_broadcast("LIST_SCHEMES")
        export_after_import = self.wait_export(30.0)
        if export_after_import is None:
            self.fail("LIST_SCHEMES: export schemes.json did not appear within 30s")
        list_text = export_after_import or ""
        self.logger.write("schemes_after_import.json", list_text)
        self.assert_scheme_count(list_text, 3, "LIST_AFTER_IMPORT", expected=3)
        self.assert_export_format_fields(list_text, "LIST_AFTER_IMPORT")

        for slot in (1, 2, 3):
            self.send_broadcast("SWITCH_SCHEME", ["--ei", "slot", str(slot)])
            time.sleep(wait_delay)
            reg = self.save_device_text(self.paths["registry"], f"registry_after_switch_{slot}.json")
            state_text = self.save_device_text(self.paths["state"], f"schema_state_after_switch_{slot}.json")
            self.assert_active_slot(reg, slot, f"SWITCH_TO_{slot}")
            self.assert_state_format_fields(state_text, f"SWITCH_STATE_SLOT_{slot}")

        self.send_broadcast("DELETE_SCHEME", ["--ei", "slot", "2"])
        time.sleep(wait_delay)
        self.prepare_export_file()
        self.send_broadcast("LIST_SCHEMES")
        export_after_delete = self.wait_export(30.0)
        if export_after_delete is None:
            self.fail("LIST_AFTER_DELETE_SLOT2: export schemes.json did not appear within 30s")
        list_text = export_after_delete or ""
        self.logger.write("schemes_after_delete_slot2.json", list_text)
        self.assert_scheme_count(list_text, 2, "LIST_AFTER_DELETE_SLOT2", expected=2)
        self.assert_export_format_fields(list_text, "LIST_AFTER_DELETE_SLOT2")

        self.send_broadcast("SWITCH_SCHEME", ["--ei", "slot", "1"])
        time.sleep(wait_delay)
        reg_before = self.save_device_text(self.paths["registry"], "registry_before_active_delete.json")
        self.assert_active_slot(reg_before, 1, "BEFORE_ACTIVE_DELETE")

        self.send_broadcast("DELETE_SCHEME", ["--ei", "slot", "1"])
        time.sleep(wait_delay)
        self.prepare_export_file()
        self.send_broadcast("LIST_SCHEMES")
        export_after_active_delete = self.wait_export(30.0)
        if export_after_active_delete is None:
            self.fail("LIST_AFTER_ACTIVE_DELETE: export schemes.json did not appear within 30s")
        list_text = export_after_active_delete or ""
        self.logger.write("schemes_after_active_delete.json", list_text)
        self.assert_scheme_count(list_text, 1, "LIST_AFTER_ACTIVE_DELETE", expected=1)
        self.assert_export_format_fields(list_text, "LIST_AFTER_ACTIVE_DELETE")
        reg_after = self.save_device_text(self.paths["registry"], "registry_after_active_delete.json")
        active_value = find_json_value(parse_json_safe(reg_after), "activeSlot")
        if str(active_value) == "1":
            self.fail("ACTIVE_DELETE: activeSlot still points to deleted slot 1")
        else:
            self.log(f"CHECK ACTIVE_DELETE: activeSlot={active_value} (deleted slot 1 is not active)")

        self.send_broadcast("SWITCH_SCHEME", ["--ei", "slot", "3"])
        time.sleep(wait_delay)
        reg = self.save_device_text(self.paths["registry"], "registry_after_switch_remaining.json")
        self.assert_active_slot(reg, 3, "SWITCH_REMAINING_SLOT3")

        self.send_broadcast("RESTORE_DEFAULT_SCHEME")
        self.assert_restore_default()
        self.save_device_text(self.paths["registry"], "registry_after_restore.json")
        self.save_device_text(self.paths["state"], "schema_state_after_restore.json")
        self.assert_registry_and_state_absent("RESTORE_DEFAULT")
        self.prepare_export_file()
        self.send_broadcast("LIST_SCHEMES")
        export_after_restore = self.wait_export(30.0)
        if export_after_restore is None:
            if self.require_format_fields:
                self.fail("LIST_AFTER_RESTORE: export schemes.json did not appear within 30s")
            else:
                self.log("LIST_AFTER_RESTORE: export schemes.json did not appear (legacy mode)")
        else:
            self.logger.write("schemes_after_restore.json", export_after_restore)
            self.assert_scheme_count(export_after_restore, 0, "LIST_AFTER_RESTORE", expected=0)
            self.assert_export_format_fields(export_after_restore, "LIST_AFTER_RESTORE")

    def verify_inline_ui(self) -> None:
        self.adb.shell(f"am force-stop {shlex.quote(self.target_package)}")
        self.adb.shell(f"am start -n {shlex.quote(self.settings_activity)} -a {shlex.quote(self.settings_action)}")
        self.adb.shell(f"rm -f {_q(UI_DUMP_PATH)}", allow_failure=True)
        body = "\n".join(
            [
                f"  uiautomator dump {_q(UI_DUMP_PATH)} >/dev/null 2>&1 || true",
                f"  sz=$(stat -c %s {_q(UI_DUMP_PATH)} 2>/dev/null || echo 0)",
                '  if [ "${sz:-0}" -gt 0 ]; then',
                f"    echo {POLL_READY_MARK} size=$sz",
                "    exit 0",
                "  fi",
            ]
        )
        dump_info = _device_poll(self.adb, body, 10.0, interval=0.25, as_root=False)
        if dump_info is None:
            self.fail("inline UI: uiautomator dump did not appear within 10s")
        local_xml = self.run_dir / "wubi_settings.xml"
        self.adb.pull(UI_DUMP_PATH, local_xml, allow_failure=True)
        xml_text = local_xml.read_text(encoding="utf-8", errors="replace") if local_xml.is_file() else ""
        visible = sorted(set(re.findall(r'text="([^"]+)"', xml_text)))
        required = [
            "五笔方案",
            "导入自定义方案",
            "TXT/ZIP，最多 3 个",
        ]
        for item in required:
            if item in visible:
                self.log(f"CHECK UI_TEXT: {item}")
            else:
                self.fail(f"inline UI text missing: {item}")
        summaries = [text for text in visible if re.search(r"\d+ 条编码", text)]
        if summaries:
            self.log("CHECK UI_TEXT: " + " / ".join(summaries))
        else:
            self.fail("inline UI scheme summary missing: expected file size and entry count")
        empty_slots = [
            f"自定义方案 {slot}" for slot in (2, 3)
            if any(text.startswith(f"自定义方案 {slot}") for text in visible)
        ]
        if not empty_slots:
            self.log("CHECK UI_TEXT: empty custom slots hidden")
        else:
            self.fail(f"inline UI still shows empty custom slots: {empty_slots}")
        if "恢复默认方案" not in visible:
            self.log("CHECK UI_TEXT: restore default preference removed")
        else:
            self.fail("inline UI still shows 恢复默认方案")
        self.logger.write("ui_texts.txt", "\n".join(visible) + "\n")

        resolver = self.adb.shell(
            f"cmd package resolve-activity --brief {shlex.quote(self.args.module_package)}",
            allow_failure=True,
        ).stdout.strip()
        if "No activity found" in resolver or not resolver:
            self.log("CHECK NO_MODULE_UI: No activity found")
        else:
            self.fail(f"module still exposes launcher/activity: {resolver}")

    def save_logcat(self) -> None:
        raw = self.adb.run(
            ["logcat", "-d", "-v", "time", "-s", "GenericIme:*", "GenericImeNative:*", "-t", "4000"],
            allow_failure=True,
        ).stdout
        raw_path = self.logger.write("logcat_raw.txt", raw)
        filtered = [
            line for line in raw.splitlines()
            if any(key in line for key in ("GenericIme", "SCHEME", "FORMAT", "addPreference"))
        ]
        filtered_path = self.logger.write("logcat_filtered.txt", "\n".join(filtered) + "\n")
        self.log(f"LOG_FILTERED: {filtered_path} lines={len(filtered)} raw={raw_path}")
        for line in filtered[-120:]:
            self.log("LOG> " + line)
        required_keys = [
            "genericime_import_format",
            "genericime_format_slot_1",
        ]
        for key in required_keys:
            if any(f"addPreference key={key}" in line for line in filtered):
                self.log(f"CHECK UI_HOOK: {key}")
            else:
                self.fail(f"inline UI hook log missing: addPreference key={key}")
        add_order = [
            line.split("addPreference key=", 1)[1].split()[0]
            for line in filtered if "addPreference key=" in line
        ]
        slot_positions = [add_order.index(f"genericime_format_slot_{i}") for i in (1, 2, 3)
                          if f"genericime_format_slot_{i}" in add_order]
        empty_hook_keys = [f"genericime_format_slot_{i}" for i in (2, 3)
                           if f"genericime_format_slot_{i}" in add_order]
        if empty_hook_keys:
            self.fail(f"inline UI still installs empty custom slots: {empty_hook_keys}")
        if "genericime_import_format" in add_order and len(slot_positions) == 1 and \
                add_order.index("genericime_import_format") > max(slot_positions):
            self.log("CHECK UI_ORDER: import preference is last")
        else:
            self.fail(f"inline UI order wrong: {add_order}")
        if "genericime_restore_default_format" not in add_order:
            self.log("CHECK UI_HOOK: restore default preference absent")
        else:
            self.fail("inline UI still installs genericime_restore_default_format")
        if any("GenericIme" in line for line in filtered):
            self.log("CHECK UI_HOOK_TAG: GenericIme")
        else:
            self.fail("inline UI hook log missing: GenericIme tag")

    def run(self) -> int:
        self.log(f"RUN_DIR: {self.run_dir}")
        self.log(f"PROJECT_DIR: {self.project_dir}")
        self.log(f"SERIAL: {self.args.serial}")
        self.log(
            f"PROFILE: target={self.target_package} module={self.args.module_package} "
            f"format={self.profile.format_id} capacity={self.profile.capacity} "
            f"restore_size={self.profile.restore_default_size} "
            f"restore_sha256={self.profile.restore_default_sha256} "
            f"generic_actions={self.use_generic_actions} require_fields={self.require_format_fields}"
        )
        self.log(
            "FLAGS: SkipBuild="
            + str(self.args.skip_build)
            + " SkipInstall="
            + str(self.args.skip_install)
            + " SkipTrigger="
            + str(self.args.skip_trigger)
            + " NoClearLogcat="
            + str(self.args.no_clear_logcat)
            + " SyncCache="
            + str(not self.args.no_sync_cache)
        )
        self.adb.ensure_device()
        self.ensure_fixtures()
        self.build()
        self.install()

        if self.args.skip_trigger:
            self.log("SKIP_TRIGGER")
            return 0

        if not self.args.no_sync_cache:
            sync_lsposed_cache(
                self.adb,
                self.logger,
                apk_path=self.apk_path,
                package=self.args.module_package,
                target_package=self.target_package,
                work_dir=self.work_dir / "cache_sync",
                force_stop_keyboard=True,
            )

        if not self.args.no_clear_logcat:
            self.adb.run(["logcat", "-c"], allow_failure=True)
        self.prepare_keyboard()
        self.verify_backend()
        self.verify_inline_ui()
        self.save_logcat()

        self.log(f"SUMMARY_ARTIFACTS: {self.run_dir}")
        if self.failures:
            self.log(f"SUMMARY_RESULT: FAIL failures={len(self.failures)}")
            for failure in self.failures:
                self.log("  - " + failure)
            self.logger.close()
            return 1
        self.log("SUMMARY_RESULT: PASS")
        self.logger.close()
        return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__)
    add_argparse_defaults(parser)
    parser.add_argument("--work-dir", type=Path, default=None)
    parser.add_argument("--apk-path", type=Path, default=None)
    parser.add_argument("--run-tag", default="")
    parser.add_argument("--keyboard-package", default=None,
                        help="Legacy alias for --target-package")
    parser.add_argument("--settings-activity", default=None)
    parser.add_argument("--format", default=None,
                        help="Import format/sourceFormat extra, e.g. baidu-txt, canonical-tsv, ime.schema/1")
    parser.add_argument("--format-version", default=None)
    parser.add_argument("--expected-format", default=None,
                        help="Expected manifest format in state JSON (default ime.schema/1)")
    parser.add_argument("--action-prefix", default=None)
    parser.add_argument("--use-generic-actions", action="store_true", default=True,
                        help="Keep generic format command names (default)")
    parser.add_argument("--legacy-actions", action="store_false", dest="use_generic_actions",
                        help="Use legacy action names instead of generic format commands")
    parser.add_argument("--require-format-fields", action="store_true",
                        help="Fail when generic state/export fields are absent")
    parser.add_argument("--profile-file", type=Path, default=None,
                        help="JSON file with restore_default_size/restore_default_sha256/format/builderAdapter/resources/tableRoles/targetIds/capacity")
    parser.add_argument("--restore-size", type=int, default=None,
                        help="Expected restored dictionary size for the selected profile")
    parser.add_argument("--restore-sha256", default=None,
                        help="Expected restored dictionary SHA256 (overrides profile JSON)")
    parser.add_argument("--builder-adapter", default=None)
    parser.add_argument("--resources", default=None, help="Comma-separated builder resource IDs")
    parser.add_argument("--table-roles", default=None, help="Comma-separated allowed table roles")
    parser.add_argument("--target-ids", default=None, help="Comma-separated allowed logical target IDs")
    parser.add_argument("--capacity", type=int, default=None)
    parser.add_argument("--skip-build", action="store_true")
    parser.add_argument("--skip-install", action="store_true")
    parser.add_argument("--skip-trigger", action="store_true")
    parser.add_argument("--no-clear-logcat", action="store_true")
    parser.add_argument("--no-sync-cache", action="store_true")
    parser.add_argument("--poll-timeout-sec", type=int, default=90)
    parser.add_argument("--step-delay-ms", type=int, default=400)
    parser.add_argument("--wait-delay-ms", type=int, default=800)
    return parser


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    args.work_dir = args.work_dir or (args.project_dir / ".temp/agents/scheme-verify")
    args.apk_path = args.apk_path or (args.project_dir / "app/build/outputs/apk/debug/app-debug.apk")
    return Verifier(args).run()


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception as exc:
        import traceback
        traceback.print_exc()
        print(f"ERROR: {exc}", file=sys.stderr)
        sys.exit(1)
