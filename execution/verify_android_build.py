#!/usr/bin/env python3
"""Verifica deterministica di build, unit test e lint Android per FujiManager.

Esegue in modo ripetibile:
  - ./gradlew assembleDebug
  - ./gradlew testDebugUnitTest (salvo --skip-tests)
  - ./gradlew lintDebug (se --with-lint)

Salva l'output completo in .tmp/last_build.log e stampa un riepilogo sintetico.
"""

from __future__ import annotations

import argparse
import os
import re
import subprocess
import sys
import time
from pathlib import Path


ROOT_DIR = Path(__file__).resolve().parent.parent
TMP_DIR = ROOT_DIR / ".tmp"
LOG_FILE = TMP_DIR / "last_build.log"
APK_DEBUG_PATH = ROOT_DIR / "app" / "build" / "outputs" / "apk" / "debug" / "app-debug.apk"

ERROR_LINE_RE = re.compile(
    r"(^e:\s|error:|FAILURE:|\* What went wrong:|CMake Error|ld\.lld:|clang:|FATAL:|Execution failed for task)",
    re.IGNORECASE,
)


def load_dotenv(env_path: Path) -> dict[str, str]:
    """Legge variabili KEY=VALUE da .env senza sovrascrivere l'ambiente gia' impostato."""
    loaded: dict[str, str] = {}
    if not env_path.exists():
        return loaded
    for raw_line in env_path.read_text(encoding="utf-8", errors="replace").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, val = line.split("=", 1)
        key = key.strip()
        val = val.strip().strip('"').strip("'")
        if key and key not in os.environ and val:
            loaded[key] = val
    return loaded


def build_env() -> dict[str, str]:
    env = os.environ.copy()
    env.update(load_dotenv(ROOT_DIR / ".env"))

    default_sdk = Path.home() / "Android" / "Sdk"
    if "ANDROID_HOME" not in env and "ANDROID_SDK_ROOT" not in env and default_sdk.exists():
        env["ANDROID_HOME"] = str(default_sdk)
        env["ANDROID_SDK_ROOT"] = str(default_sdk)
    elif "ANDROID_SDK_ROOT" in env and "ANDROID_HOME" not in env:
        env["ANDROID_HOME"] = env["ANDROID_SDK_ROOT"]
    elif "ANDROID_HOME" in env and "ANDROID_SDK_ROOT" not in env:
        env["ANDROID_SDK_ROOT"] = env["ANDROID_HOME"]

    return env


def run_gradle_task(task: str, env: dict[str, str], log_handle) -> tuple[bool, float, list[str]]:
    cmd = ["./gradlew", task, "--console=plain"]
    header = f"\n==================== TASK: {' '.join(cmd)} ====================\n"
    log_handle.write(header)
    log_handle.flush()

    start = time.monotonic()
    proc = subprocess.run(
        cmd,
        cwd=str(ROOT_DIR),
        env=env,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        errors="replace",
    )
    elapsed = time.monotonic() - start
    output = proc.stdout or ""
    log_handle.write(output)
    log_handle.flush()

    error_lines = [line.strip() for line in output.splitlines() if ERROR_LINE_RE.search(line)]
    return proc.returncode == 0, elapsed, error_lines


def main() -> int:
    parser = argparse.ArgumentParser(description="Verifica deterministica build Android FujiManager")
    parser.add_argument(
        "--assemble",
        action="store_true",
        help="Esegue ./gradlew assembleDebug",
    )
    parser.add_argument(
        "--test",
        action="store_true",
        help="Esegue ./gradlew testDebugUnitTest",
    )
    parser.add_argument(
        "--lint",
        "--with-lint",
        dest="with_lint",
        action="store_true",
        help="Esegue anche ./gradlew lintDebug",
    )
    parser.add_argument("--skip-tests", action="store_true", help="Salta ./gradlew testDebugUnitTest")
    parser.add_argument("--clean", action="store_true", help="Esegue ./gradlew clean prima della build")
    args = parser.parse_args()

    gradlew = ROOT_DIR / "gradlew"
    if not gradlew.exists():
        print(f"[ERRORE] gradlew non trovato in {ROOT_DIR}", file=sys.stderr)
        return 1

    TMP_DIR.mkdir(parents=True, exist_ok=True)
    env = build_env()

    tasks: list[str] = []
    if args.clean:
        tasks.append("clean")

    if not args.assemble and not args.test:
        tasks.append("assembleDebug")
        if not args.skip_tests:
            tasks.append("testDebugUnitTest")
    else:
        if args.assemble:
            tasks.append("assembleDebug")
        if args.test and not args.skip_tests:
            tasks.append("testDebugUnitTest")

    if args.with_lint:
        tasks.append("lintDebug")

    results: list[tuple[str, bool, float, list[str]]] = []
    all_ok = True

    with LOG_FILE.open("w", encoding="utf-8") as lf:
        for task in tasks:
            ok, elapsed, err_lines = run_gradle_task(task, env, lf)
            results.append((task, ok, elapsed, err_lines))
            if not ok:
                all_ok = False
                break

    print("=== Riepilogo Build Android (FujiManager) ===")
    for task, ok, elapsed, err_lines in results:
        status = "PASS" if ok else "FAIL"
        print(f"  [{status}] {task} ({elapsed:.2f}s)")
        if not ok and err_lines:
            print("  Prime righe di errore rilevate:")
            for el in err_lines[:20]:
                print(f"    > {el}")

    if APK_DEBUG_PATH.exists():
        size_mb = APK_DEBUG_PATH.stat().st_size / (1024 * 1024)
        print(f"  APK Debug: {APK_DEBUG_PATH.relative_to(ROOT_DIR)} ({size_mb:.2f} MiB)")
    else:
        print("  APK Debug: non presente")

    print(f"  Log completo: {LOG_FILE.relative_to(ROOT_DIR)}")
    return 0 if all_ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
