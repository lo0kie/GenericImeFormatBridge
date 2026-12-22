#!/usr/bin/env python3
"""Shared ADB helpers for verification scripts (uv-managed dependencies)."""

from __future__ import annotations

import argparse
import atexit
import hashlib
import json
import re
import shlex
import shutil
import subprocess
import sys
import time
from datetime import datetime
from pathlib import Path
from typing import Any, Iterable, Sequence

from adbutils import adb as adbutils_adb
from loguru import logger as loguru_logger

sys.dont_write_bytecode = True

PROJECT_ROOT = Path(__file__).resolve().parents[1]
DEFAULT_SERIAL = "1b1ef3c8"
DEFAULT_MODULE_PACKAGE = "io.github.lo0kie.genericime"
DEFAULT_TARGET_PACKAGE = "com.oplus.keyboard"
DEFAULT_KEYBOARD_PACKAGE = DEFAULT_TARGET_PACKAGE
DEFAULT_ACTION_PREFIX = DEFAULT_MODULE_PACKAGE + "."
DEFAULT_FORMAT = "ime.schema/1"
DEFAULT_LEGACY_FORMAT = "ime.schema/0"
DEFAULT_FORMAT_VERSION = "1"
LEGACY_TO_GENERIC_ACTIONS = {
    "IMPORT_SCHEMA": "IMPORT_FORMAT",
    "LIST_SCHEMES": "LIST_FORMATS",
    "SWITCH_SCHEME": "ACTIVATE_FORMAT",
    "DELETE_SCHEME": "DELETE_FORMAT",
    "RESTORE_DEFAULT_SCHEME": "RESTORE_DEFAULT_FORMAT",
    "Z_WILDCARD": "Z_WILDCARD",
}
ADB_FALLBACK = Path(
    r"C:\Users\Administrator\scoop\apps\android-clt\current\platform-tools\adb.exe"
)


def resolve_action_prefix(module_package: str | None, explicit: str | None = None) -> str:
    """Return the broadcast prefix, defaulting to the selected module package."""
    if explicit:
        return explicit.rstrip(".") + "."
    return (module_package or DEFAULT_MODULE_PACKAGE).rstrip(".") + "."


def resolve_broadcast_action(
    action: str,
    *,
    prefix: str = DEFAULT_ACTION_PREFIX,
    use_generic: bool = True,
) -> str:
    """Resolve a legacy or generic action suffix into a full broadcast action.

    Generic format commands are the default; legacy action aliases are opt-in.
    """
    resolved = LEGACY_TO_GENERIC_ACTIONS.get(action, action) if use_generic else action
    if "." in resolved:
        return resolved
    return prefix.rstrip(".") + "." + resolved


def format_extras(
    format_id: str | None = None,
    format_version: str | int | None = None,
) -> list[str]:
    """Build optional import extras for generic format selection."""
    extras: list[str] = []
    if format_id:
        extras.extend(["--es", "format", str(format_id)])
    if format_version is not None and str(format_version).strip():
        extras.extend(["--es", "formatVersion", str(format_version)])
    return extras


def resolve_adb(explicit: str | None = None) -> str:
    if explicit:
        return explicit
    found = shutil.which("adb")
    if found:
        return found
    if ADB_FALLBACK.is_file():
        return str(ADB_FALLBACK)
    raise RuntimeError("adb not found in PATH or Scoop fallback")


def utc_stamp() -> str:
    return datetime.now().strftime("%Y%m%d_%H%M%S")


def log_stamp() -> str:
    return datetime.now().strftime("%Y-%m-%d %H:%M:%S.%f")[:-3]


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


class Logger:
    """Console + file logger backed by loguru sinks."""

    def __init__(self, run_dir: Path, name: str = "verify_console.log", buffer_size: int = 1024 * 1024) -> None:
        del buffer_size  # loguru manages its own buffering
        self.run_dir = run_dir
        self.run_dir.mkdir(parents=True, exist_ok=True)
        self.log_path = self.run_dir / name
        log_format = "{time:YYYY-MM-DD HH:mm:ss.SSS} | {message}"
        loguru_logger.remove()
        self._console_id = loguru_logger.add(sys.stdout, level="INFO", format=log_format)
        self._file_id = loguru_logger.add(self.log_path, level="INFO", format=log_format, encoding="utf-8")
        self._closed = False
        atexit.register(self.close)

    def log(self, message: str) -> None:
        loguru_logger.info(message)

    def log_batch(self, messages: Iterable[str]) -> None:
        for message in messages:
            loguru_logger.info(message)

    def flush(self) -> None:
        # loguru sinks flush on emit; kept for API compatibility.
        return

    def close(self) -> None:
        if self._closed:
            return
        self._closed = True
        try:
            loguru_logger.remove(self._console_id)
            loguru_logger.remove(self._file_id)
        except ValueError:
            pass

    def __enter__(self) -> "Logger":
        return self

    def __exit__(self, exc_type, exc, tb) -> None:
        self.close()

    def write(self, name: str, text: str) -> Path:
        path = self.run_dir / name
        path.write_text(text, encoding="utf-8", newline="\n")
        return path


class AdbRunner:
    def __init__(self, logger: Logger, serial: str = DEFAULT_SERIAL, adb: str | None = None) -> None:
        self.logger = logger
        self.serial = serial
        self.adb = resolve_adb(adb)

    def run(
        self,
        args: Sequence[str],
        *,
        allow_failure: bool = False,
        cwd: Path | None = None,
    ) -> subprocess.CompletedProcess[str]:
        command = [self.adb, "-s", self.serial, *args]
        return run_external(self.logger, command, allow_failure=allow_failure, cwd=cwd)

    def shell(self, command: str, *, allow_failure: bool = False) -> subprocess.CompletedProcess[str]:
        return self.run(["shell", command], allow_failure=allow_failure)

    def su(self, script: str, *, allow_failure: bool = False) -> subprocess.CompletedProcess[str]:
        escaped = script.replace("'", "'\"'\"'")
        return self.shell("su -c '" + escaped + "'", allow_failure=allow_failure)

    def push(self, local: Path, remote: str, *, allow_failure: bool = False) -> subprocess.CompletedProcess[str]:
        return self.run(["push", str(local), remote], allow_failure=allow_failure)

    def pull(self, remote: str, local: Path, *, allow_failure: bool = False) -> subprocess.CompletedProcess[str]:
        local.parent.mkdir(parents=True, exist_ok=True)
        return self.run(["pull", remote, str(local)], allow_failure=allow_failure)

    def broadcast(
        self,
        action: str,
        extras: Iterable[str] = (),
        *,
        prefix: str = DEFAULT_ACTION_PREFIX,
    ) -> subprocess.CompletedProcess[str]:
        full_action = resolve_broadcast_action(action, prefix=prefix)
        args = ["shell", "am", "broadcast", "-a", full_action, *extras]
        result = self.run(args)
        self.logger.log("BROADCAST_SENT: " + full_action + " " + " ".join(extras))
        return result

    def ensure_device(self) -> None:
        try:
            serials = {device.serial for device in adbutils_adb.device_list()}
        except Exception as exc:
            self.logger.log(f"adbutils device_list failed, fallback to adb devices: {exc}")
            result = self.run(["devices"])
            serials = set(re.findall(r"(?m)^(\S+)\s+device\b", result.stdout))
        if self.serial not in serials:
            raise RuntimeError(f"Device {self.serial} is not listed as device in `adb devices`")

    def remote_file_size(self, path: str, *, as_root: bool = True) -> int | None:
        cmd = f"stat -c %s {shlex.quote(path)}"
        result = self.su(cmd, allow_failure=True) if as_root else self.shell(cmd, allow_failure=True)
        for line in reversed(result.stdout.splitlines()):
            stripped = line.strip()
            if re.fullmatch(r"\d+", stripped):
                return int(stripped)
        return None

    def remote_sha256(self, path: str) -> str | None:
        result = self.su(f"sha256sum {shlex.quote(path)}", allow_failure=True)
        for line in result.stdout.splitlines():
            match = re.match(r"\s*([0-9a-fA-F]{64})\s+", line)
            if match:
                return match.group(1).lower()
        return None

    def save_device_text(
        self,
        path: str,
        local_name: str,
        *,
        as_root: bool = True,
    ) -> str:
        cmd = f"cat {shlex.quote(path)}"
        result = self.su(cmd, allow_failure=True) if as_root else self.shell(cmd, allow_failure=True)
        text = result.stdout
        self.logger.write(local_name, text)
        return text


def run_external(
    logger: Logger,
    command: Sequence[str],
    *,
    allow_failure: bool = False,
    cwd: Path | None = None,
) -> subprocess.CompletedProcess[str]:
    display = shlex.join(str(item) for item in command)
    logger.log("CMD> " + display)
    result = subprocess.run(
        [str(item) for item in command],
        cwd=str(cwd) if cwd else None,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="utf-8",
        errors="replace",
        check=False,
    )
    if result.stdout:
        logger.log_batch("  " + line for line in result.stdout.splitlines())
    if result.returncode != 0 and not allow_failure:
        raise RuntimeError(f"Command failed with exit code {result.returncode}: {display}")
    return result


def wait_until(predicate, timeout_sec: float, interval_sec: float = 0.7) -> bool:
    deadline = time.monotonic() + max(0.0, timeout_sec)
    while time.monotonic() < deadline:
        value = predicate()
        if value:
            return True
        time.sleep(interval_sec)
    return bool(predicate())


def _normalize_json_key(key: Any) -> str:
    return str(key).lower().replace("_", "")


def find_json_value(node: Any, property_name: str) -> Any:
    """Find a JSON property case-insensitively, including activeFormatId."""
    wanted = _normalize_json_key(property_name)
    if isinstance(node, dict):
        for key, value in node.items():
            if _normalize_json_key(key) == wanted:
                return value
        for value in node.values():
            found = find_json_value(value, property_name)
            if found is not None:
                return found
    elif isinstance(node, list):
        for item in node:
            found = find_json_value(item, property_name)
            if found is not None:
                return found
    return None


def parse_json_safe(text: str) -> Any:
    try:
        return json.loads(text)
    except (ValueError, TypeError):
        return None


def scheme_count_from_text(text: str) -> int | None:
    parsed = parse_json_safe(text)
    if isinstance(parsed, dict):
        for key in ("formats", "schemes", "items", "entries", "list"):
            value = parsed.get(key)
            if isinstance(value, list):
                return len(value)
            if isinstance(value, dict) and "count" in value:
                try:
                    return int(value["count"])
                except (ValueError, TypeError):
                    pass
        if "count" in parsed:
            try:
                return int(parsed["count"])
            except (ValueError, TypeError):
                pass
    elif isinstance(parsed, list):
        return len(parsed)
    match = re.search(
        r"(?m)^(?:FORMATS|SCHEMES)\s+active(?:FormatId|Slot)=\S+\s+count=(\d+)\s+max=\d+",
        text,
    )
    if match:
        return int(match.group(1))
    return None


def add_argparse_defaults(parser: argparse.ArgumentParser) -> None:
    parser.add_argument("--project-dir", type=Path, default=PROJECT_ROOT)
    parser.add_argument("--serial", default=DEFAULT_SERIAL)
    parser.add_argument("--adb", default=None)
    parser.add_argument("--module-package", default=DEFAULT_MODULE_PACKAGE)
    parser.add_argument("--target-package", default=DEFAULT_TARGET_PACKAGE)
