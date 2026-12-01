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

from _doe_env import ROOT_DIR, TMP_DIR, build_android_env


LOG_FILE = TMP_DIR / "last_build.log"
APK_DEBUG_PATH = ROOT_DIR / "app" / "build" / "outputs" / "apk" / "debug" / "app-debug.apk"

ERROR_LINE_RE = re.compile(
    r"(^e:\s|error:|FAILURE:|\* What went wrong:|CMake Error|ld\.lld:|clang:|FATAL:|Execution failed for task)",
    re.IGNORECASE,
)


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
    env = build_android_env()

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
