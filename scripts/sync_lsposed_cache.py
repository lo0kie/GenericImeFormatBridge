#!/usr/bin/env python3
"""Sync the installed module APK into the LSPosed daemon's cached APK path.

This works around stale daemon module paths after reinstalling a launcher-less
Xposed module without restarting system_server or lspd. No UI clicks are used.
Both the module package and the target application package are configurable.
"""

from __future__ import annotations

import argparse
import shlex
import sqlite3
import sys
from pathlib import Path

sys.dont_write_bytecode = True
if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")

from adb_helper import (
    DEFAULT_MODULE_PACKAGE,
    DEFAULT_SERIAL,
    DEFAULT_TARGET_PACKAGE,
    PROJECT_ROOT,
    AdbRunner,
    Logger,
    add_argparse_defaults,
    sha256_file,
    utc_stamp,
)

CONFIG_DB = "/data/adb/lspd/config/modules_config.db"
DEFAULT_APK = PROJECT_ROOT / "app/build/outputs/apk/debug/app-debug.apk"


def query_cached_apk_path(local_db: Path, package: str) -> str | None:
    if not local_db.is_file():
        return None
    with sqlite3.connect(str(local_db)) as conn:
        row = conn.execute(
            "SELECT apk_path FROM modules WHERE module_pkg_name = ?",
            (package,),
        ).fetchone()
    return row[0] if row and row[0] else None


def ensure_enabled(local_db: Path, package: str) -> bool:
    if not local_db.is_file():
        return False
    with sqlite3.connect(str(local_db)) as conn:
        tables = {
            name for (name,) in conn.execute("SELECT name FROM sqlite_master WHERE type='table'")
        }
        table = "modules_state" if "modules_state" in tables else "modules"
        row = conn.execute(
            f"SELECT enabled FROM {table} WHERE module_pkg_name = ?",
            (package,),
        ).fetchone()
    return bool(row and int(row[0]) == 1)


def sync_lsposed_cache(
    runner: AdbRunner,
    logger: Logger,
    *,
    apk_path: Path,
    package: str | None = None,
    target_package: str = DEFAULT_TARGET_PACKAGE,
    work_dir: Path | None = None,
    force_stop_keyboard: bool = True,
) -> str:
    package = package or DEFAULT_MODULE_PACKAGE
    work_dir = work_dir or (PROJECT_ROOT / ".temp/agents/lsposed-cache")
    work_dir.mkdir(parents=True, exist_ok=True)

    if not apk_path.is_file():
        raise FileNotFoundError(f"APK not found: {apk_path}")
    expected_sha = sha256_file(apk_path)
    logger.log(f"LOCAL_APK: {apk_path} sha256={expected_sha}")

    pm = runner.shell(f"pm path {shlex.quote(package)}")
    installed_path = ""
    for line in pm.stdout.splitlines():
        if line.strip().startswith("package:"):
            installed_path = line.strip().removeprefix("package:")
            break
    if not installed_path:
        raise RuntimeError(f"Package not installed: {package}")
    installed_sha = runner.remote_sha256(installed_path)
    logger.log(f"INSTALLED_APK: {installed_path} sha256={installed_sha}")
    if installed_sha != expected_sha:
        raise RuntimeError(
            f"Installed APK differs from local build: installed={installed_sha} local={expected_sha}"
        )

    local_db = work_dir / "modules_config.db"
    temp_remote_db = "/data/local/tmp/modules_config_sync.db"
    runner.su(
        f"cp {shlex.quote(CONFIG_DB)} {shlex.quote(temp_remote_db)}; chmod 666 {shlex.quote(temp_remote_db)}"
    )
    runner.pull(temp_remote_db, local_db)
    runner.shell(f"rm -f {shlex.quote(temp_remote_db)}", allow_failure=True)
    cached_path = query_cached_apk_path(local_db, package)
    if not cached_path:
        raise RuntimeError(f"No modules_config.db apk_path entry for {package}")
    logger.log(f"DAEMON_CACHE_PATH: {cached_path}")
    logger.log(f"MODULE_ENABLED_DB: {ensure_enabled(local_db, package)}")

    if cached_path == installed_path:
        cached_sha = installed_sha
    else:
        quoted_installed = shlex.quote(installed_path)
        quoted_cached = shlex.quote(cached_path)
        parent = str(Path(cached_path).parent)
        quoted_parent = shlex.quote(parent)
        script = "; ".join(
            [
                f"mkdir -p {quoted_parent}",
                f"cp {quoted_installed} {quoted_cached}",
                f"chown system:system {quoted_parent} {quoted_cached}",
                f"chmod 755 {quoted_parent}",
                f"chmod 644 {quoted_cached}",
                "command -v restorecon >/dev/null 2>&1 && restorecon -R " + quoted_parent + " || true",
            ]
        )
        runner.su(script)
        cached_sha = runner.remote_sha256(cached_path)
        logger.log(f"COPIED_TO_CACHE: {cached_path} sha256={cached_sha}")

    if cached_sha != expected_sha:
        raise RuntimeError(
            f"Cache APK sha256 mismatch: cached={cached_sha} expected={expected_sha}"
        )

    if force_stop_keyboard:
        runner.shell(f"am force-stop {shlex.quote(target_package)}")
        logger.log(f"TARGET_FORCE_STOPPED: {target_package} (no lspd/system restart)")
    return cached_path


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    add_argparse_defaults(parser)
    parser.add_argument("--apk-path", type=Path, default=DEFAULT_APK)
    parser.add_argument("--work-dir", type=Path, default=None)
    parser.add_argument("--no-force-stop-keyboard", action="store_true")
    args = parser.parse_args(argv)

    work_dir = args.work_dir or (args.project_dir / ".temp/agents/lsposed-cache")
    logger = Logger(work_dir / f"run_{utc_stamp()}", "sync_cache.log")
    runner = AdbRunner(logger, args.serial, args.adb)
    runner.ensure_device()
    cached = sync_lsposed_cache(
        runner,
        logger,
        apk_path=args.apk_path,
        package=args.module_package,
        target_package=args.target_package,
        work_dir=work_dir,
        force_stop_keyboard=not args.no_force_stop_keyboard,
    )
    logger.log(f"SUMMARY_RESULT: PASS cached_apk={cached}")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        sys.exit(1)
