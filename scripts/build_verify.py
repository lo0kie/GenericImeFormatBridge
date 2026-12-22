#!/usr/bin/env python3
"""Build / install / native asset refresh / basic format import log pipeline.

Python replacement for .temp/agents/impl-build-verify/build_verify.ps1.
Never reboots/soft-reboots system or lspd, never simulates taps, and writes
temporary artifacts only under the project root `.temp/`.
Defaults use the generic format/action chain, native asset name, and log tags.
"""

from __future__ import annotations

import argparse
import math
import shlex
import sys
import zipfile
from pathlib import Path

sys.dont_write_bytecode = True
if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")

from adb_helper import (
    DEFAULT_SERIAL,
    PROJECT_ROOT,
    AdbRunner,
    Logger,
    add_argparse_defaults,
    format_extras,
    resolve_action_prefix,
    resolve_broadcast_action,
    run_external,
    utc_stamp,
)
from sync_lsposed_cache import sync_lsposed_cache

NATIVE_ASSET = Path("app/build/generated/genericime-assets/debug/genericime_native.so")
DEFAULT_SAMPLE = "a 测试\nbb 示例\n"
DEFAULT_SAMPLE_BY_FORMAT = {
    "canonical-tsv": "测试\ta\n示例\tbb\n",
}


def refresh_native_asset(logger: Logger, apk: Path, asset_dest: Path) -> None:
    if not apk.is_file():
        logger.log(f"APK not found yet ({apk}); skip native asset refresh")
        return
    try:
        with zipfile.ZipFile(apk) as archive:
            entries = [
                name
                for name in archive.namelist()
                if re_native_lib(name)
            ]
    except (OSError, zipfile.BadZipFile) as exc:
        logger.log(f"WARN: cannot inspect APK {apk}: {exc}")
        return
    if not entries:
        logger.log("APK lib (libgenericime_native.so) not found; skip native asset refresh")
        return
    entry = entries[0]
    asset_dest.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(apk) as archive:
        asset_dest.write_bytes(archive.read(entry))
    logger.log(f"refreshed asset from APK entry: {entry} -> {asset_dest}")


def re_native_lib(name: str) -> bool:
    parts = name.split("/")
    return len(parts) == 3 and parts[0] == "lib" and parts[2] == "libgenericime_native.so"


def collect_filtered_logcat(
    runner: AdbRunner,
    *,
    wait_seconds: int,
    pattern: str,
    tags: str = "GenericIme:*",
    interval: float = 0.25,
) -> list[str]:
    """Poll device-side filtered logcat in one shell instead of pulling the full buffer."""
    tag_args = " ".join(f"-s {shlex.quote(tag.strip())}" for tag in tags.split(",") if tag.strip())
    loops = max(1, int(math.ceil(max(0, wait_seconds) / interval)))
    grep_pattern = shlex.quote(pattern)
    script = (
        "i=0\n"
        f"while [ \"$i\" -lt {loops} ]; do\n"
        f"  out=$(logcat -d -v time {tag_args} -t 4000 | grep -E {grep_pattern} || true)\n"
        "  if [ -n \"$out\" ]; then\n"
        "    echo \"__GENERICIME_LOG_READY__\"\n"
        "    printf '%s\\n' \"$out\"\n"
        "    exit 0\n"
        "  fi\n"
        f"  sleep {interval}\n"
        "  i=$((i + 1))\n"
        "done\n"
        "echo \"__GENERICIME_LOG_TIMEOUT__\"\n"
    )
    escaped = script.replace("'", "'\"'\"'")
    result = runner.shell("sh -c '" + escaped + "'", allow_failure=True)
    lines = result.stdout.splitlines()
    if "__GENERICIME_LOG_READY__" in lines:
        return lines[lines.index("__GENERICIME_LOG_READY__") + 1:]
    return []


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    add_argparse_defaults(parser)
    parser.add_argument("--apk-relative", default="app/build/outputs/apk/debug/app-debug.apk")
    parser.add_argument("--work-dir", type=Path, default=None)
    parser.add_argument("--sample-name", default="sample_custom.txt")
    parser.add_argument("--remote-sample", default="/data/local/tmp/sample_custom.txt")
    parser.add_argument("--sample-file", type=Path, default=None)
    parser.add_argument("--sample-text", default=None)
    parser.add_argument(
        "--format", default=None,
        help="Optional import format/sourceFormat, e.g. baidu-txt, canonical-tsv, ime.schema/1",
    )
    parser.add_argument("--format-version", default=None)
    parser.add_argument("--action-prefix", default=None)
    parser.add_argument("--use-generic-actions", action="store_true", default=True,
                        help="Keep generic format command names (default; legacy aliases mapped automatically)")
    parser.add_argument("--legacy-actions", action="store_false", dest="use_generic_actions",
                        help="Use legacy action names instead of generic format commands")
    parser.add_argument("--broadcast-action", default="IMPORT_FORMAT")
    parser.add_argument("--keyboard-package", default=None,
                        help="Legacy alias for --target-package")
    parser.add_argument("--settings-activity", default=None)
    parser.add_argument("--log-pattern", default="GenericIme|IMPORT|FORMAT|SCHEMA")
    parser.add_argument("--logcat-tags", default="GenericIme:*",
                        help="Comma-separated device-side logcat tag:level filters")
    parser.add_argument("--log-wait-seconds", type=int, default=6)
    parser.add_argument("--skip-install", action="store_true")
    parser.add_argument("--skip-trigger", action="store_true")
    parser.add_argument("--no-sync-cache", action="store_true")
    args = parser.parse_args(argv)

    project_dir = args.project_dir.resolve()
    target_package = args.keyboard_package or args.target_package
    settings_activity = args.settings_activity or f"{target_package}/.settings.SettingsActivity"
    action_prefix = resolve_action_prefix(args.module_package, args.action_prefix)
    broadcast_action = resolve_broadcast_action(
        args.broadcast_action,
        prefix=action_prefix,
        use_generic=args.use_generic_actions,
    )
    work_dir = (args.work_dir or (project_dir / ".temp/agents/impl-build-verify")).resolve()
    logger = Logger(work_dir / f"run_{utc_stamp()}", "build_verify.log")
    runner = AdbRunner(logger, args.serial, args.adb)
    apk = project_dir / args.apk_relative
    asset_dest = project_dir / NATIVE_ASSET
    sample_path = work_dir / args.sample_name

    cpp_dir = project_dir / "app/src/main/cpp"
    native_sources = list(cpp_dir.glob("*.cpp")) + list(cpp_dir.glob("*.h")) + [cpp_dir / "CMakeLists.txt"]
    native_dirty = (
        not apk.is_file()
        or not asset_dest.is_file()
        or any(src.is_file() and src.stat().st_mtime > asset_dest.stat().st_mtime for src in native_sources)
    )

    gradlew = project_dir / "gradlew.bat"
    if not gradlew.is_file():
        gradlew = project_dir / "gradlew"

    def assemble(label: str) -> None:
        logger.log(f"=== {label} gradlew :app:assembleDebug --no-daemon ===")
        run_external(
            logger,
            [str(gradlew), "-p", str(project_dir), ":app:assembleDebug", "--no-daemon"],
            cwd=project_dir,
        )

    if native_dirty:
        logger.log("=== a) native source changed: build first, then refresh asset from APK ===")
        assemble("a1)")
        refresh_native_asset(logger, apk, asset_dest)
        assemble("a2)")
    else:
        logger.log("=== a) refresh native asset from APK (only if APK lib exists) ===")
        refresh_native_asset(logger, apk, asset_dest)
        assemble("b)")
    if not apk.is_file():
        raise FileNotFoundError(f"APK not found after build: {apk}")
    logger.log("assembleDebug OK")

    if args.skip_install:
        logger.log("SkipInstall set: 跳过安装与后续设备操作。")
        logger.close()
        return 0

    runner.ensure_device()
    logger.log("=== c) adb install -r app-debug.apk ===")
    runner.run(["install", "-r", str(apk)])
    logger.log("adb install OK")

    if not args.no_sync_cache:
        sync_lsposed_cache(
            runner,
            logger,
            apk_path=apk,
            package=args.module_package,
            target_package=target_package,
            work_dir=work_dir / "cache_sync",
            force_stop_keyboard=True,
        )

    logger.log("=== d) adb push sample_custom.txt ===")
    work_dir.mkdir(parents=True, exist_ok=True)
    if args.sample_file is not None:
        sample_content = args.sample_file.read_text(encoding="utf-8")
    elif args.sample_text is not None:
        sample_content = args.sample_text.replace("\\n", "\n")
    else:
        sample_content = DEFAULT_SAMPLE_BY_FORMAT.get(args.format, DEFAULT_SAMPLE)
    if args.sample_file is not None or args.sample_text is not None or args.format or not sample_path.is_file():
        sample_path.write_text(sample_content, encoding="utf-8", newline="\n")
        logger.log(f"SAMPLE_WRITTEN: {sample_path}")
    runner.push(sample_path, args.remote_sample)
    logger.log("adb push OK")

    if args.skip_trigger:
        logger.log("SkipTrigger set: 跳过广播与日志验证。")
        logger.close()
        return 0

    logger.log(f"=== e) adb broadcast {broadcast_action} ===")
    extras = format_extras(args.format, args.format_version)
    runner.run(
        [
            "shell",
            "am",
            "broadcast",
            "-a",
            broadcast_action,
            "--es",
            "path",
            args.remote_sample,
            *extras,
        ],
        allow_failure=True,
    )

    logger.log("=== f) logcat -c; force-stop; start SettingsActivity; poll filtered logcat ===")
    runner.run(["logcat", "-c"], allow_failure=True)
    runner.shell(f"am force-stop {shlex.quote(target_package)}")
    runner.shell(f"am start -n {shlex.quote(settings_activity)}")
    filtered = collect_filtered_logcat(
        runner,
        wait_seconds=args.log_wait_seconds,
        pattern=args.log_pattern,
        tags=args.logcat_tags,
    )
    logger.log(f"--- logcat filter: {args.log_pattern} ---")
    for line in filtered:
        logger.log("LOG> " + line)
    logger.log("流水线执行完毕。")
    logger.close()
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        sys.exit(1)
