#!/usr/bin/env python3
"""Deploy deterministico APK debug e cattura logcat filtrato per FujiManager.

Carica le preferenze opzionali da `.env` (`ADB_SERIAL`, `ANDROID_SDK_ROOT`),
installa `app/build/outputs/apk/debug/app-debug.apk`, lancia `com.fujimanager/.MainActivity`
e registra in `.tmp/logcat_session.txt` i tag socket/PTP/BLE/USB/sistema rilevanti.
"""

from __future__ import annotations

import argparse
import os
import shutil
import signal
import subprocess
import sys
import time
from pathlib import Path


ROOT_DIR = Path(__file__).resolve().parent.parent
TMP_DIR = ROOT_DIR / ".tmp"
DEFAULT_APK = ROOT_DIR / "app" / "build" / "outputs" / "apk" / "debug" / "app-debug.apk"
DEFAULT_LOG_PATH = TMP_DIR / "logcat_session.txt"
COMPONENT_NAME = "com.fujimanager/.MainActivity"

LOGCAT_FILTER_SPECS = [
    "FujiSocket:V",
    "FujiBoundSocket:V",
    "FujiManager:V",
    "FujiJNI:V",
    "FujiUsbTransport:V",
    "CameraSessionController:V",
    "BleWakeManager:V",
    "CameraWifiManager:V",
    "CameraUsbManager:V",
    "CameraSessionService:V",
    "BluetoothGatt:V",
    "UsbManager:V",
    "AndroidRuntime:E",
    "*:S",
]


def load_dotenv(env_path: Path) -> dict[str, str]:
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


def resolve_env() -> dict[str, str]:
    env = os.environ.copy()
    env.update(load_dotenv(ROOT_DIR / ".env"))
    return env


def resolve_adb_binary(env: dict[str, str]) -> str:
    in_path = shutil.which("adb", path=env.get("PATH"))
    if in_path:
        return in_path

    candidates: list[Path] = []
    for var in ("ANDROID_SDK_ROOT", "ANDROID_HOME"):
        val = env.get(var)
        if val:
            candidates.append(Path(val) / "platform-tools" / "adb")
    candidates.append(Path.home() / "Android" / "Sdk" / "platform-tools" / "adb")

    for candidate in candidates:
        if candidate.is_file() and os.access(candidate, os.X_OK):
            return str(candidate)

    raise FileNotFoundError(
        "Binario 'adb' non trovato nel PATH né in ANDROID_SDK_ROOT/platform-tools"
    )


def build_adb_cmd(adb_bin: str, serial: str | None, *args: str) -> list[str]:
    cmd = [adb_bin]
    if serial:
        cmd.extend(["-s", serial])
    cmd.extend(args)
    return cmd


def run_step(cmd: list[str], env: dict[str, str], label: str) -> None:
    print(f"[ADB] {label}: {' '.join(cmd)}")
    proc = subprocess.run(cmd, cwd=str(ROOT_DIR), env=env, check=False)
    if proc.returncode != 0:
        raise RuntimeError(f"Comando fallito ({label}, exit={proc.returncode})")


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Deploy APK debug FujiManager su Android e cattura logcat in .tmp/logcat_session.txt"
    )
    parser.add_argument("--serial", default=None, help="Seriale ADB (sovrascrive ADB_SERIAL di .env)")
    parser.add_argument("--apk", type=Path, default=DEFAULT_APK, help="Percorso APK debug da installare")
    parser.add_argument("--output", type=Path, default=DEFAULT_LOG_PATH, help="File output logcat")
    parser.add_argument("--duration", type=int, default=0, help="Durata cattura in secondi (0 = fino a Ctrl+C)")
    parser.add_argument("--build", action="store_true", help="Compila prima ./gradlew assembleDebug")
    parser.add_argument("--skip-install", action="store_true", help="Salta adb install -r")
    parser.add_argument("--skip-launch", action="store_true", help="Salta am start MainActivity")
    args = parser.parse_args()

    env = resolve_env()
    serial = args.serial or env.get("ADB_SERIAL") or None

    try:
        adb_bin = resolve_adb_binary(env)
    except FileNotFoundError as exc:
        print(f"[ERRORE] {exc}", file=sys.stderr)
        return 1

    if args.build:
        build_script = ROOT_DIR / "execution" / "verify_android_build.py"
        run_step(
            [sys.executable, str(build_script), "--assemble"],
            env=env,
            label="Build APK Debug",
        )

    if not args.skip_install and not args.apk.exists():
        print(f"[ERRORE] APK non trovato: {args.apk} (esegui prima --build)", file=sys.stderr)
        return 1

    try:
        run_step(build_adb_cmd(adb_bin, serial, "wait-for-device"), env, "Attesa dispositivo")
        run_step(build_adb_cmd(adb_bin, serial, "logcat", "-c"), env, "Pulizia buffer logcat")

        if not args.skip_install:
            run_step(
                build_adb_cmd(adb_bin, serial, "install", "-r", str(args.apk)),
                env,
                "Installazione APK debug",
            )

        if not args.skip_launch:
            run_step(
                build_adb_cmd(adb_bin, serial, "shell", "am", "start", "-n", COMPONENT_NAME),
                env,
                "Avvio FujiManager",
            )
    except RuntimeError as exc:
        print(f"[ERRORE] {exc}", file=sys.stderr)
        return 1

    args.output.parent.mkdir(parents=True, exist_ok=True)
    log_cmd = build_adb_cmd(adb_bin, serial, "logcat", "-v", "threadtime", *LOGCAT_FILTER_SPECS)
    print(f"[ADB] Cattura logcat avviata -> {args.output}")
    if args.duration > 0:
        print(f"[ADB] Arresto automatico tra {args.duration} secondi (oppure Ctrl+C)...")
    else:
        print("[ADB] Premi Ctrl+C al termine del test per salvare e chiudere.")

    stop_requested = False

    def _on_sigint(_signum: int, _frame) -> None:
        nonlocal stop_requested
        stop_requested = True

    prev_sigint = signal.signal(signal.SIGINT, _on_sigint)
    deadline = (time.monotonic() + args.duration) if args.duration > 0 else None

    line_count = 0
    try:
        with args.output.open("w", encoding="utf-8", errors="replace") as out_f:
            proc = subprocess.Popen(
                log_cmd,
                cwd=str(ROOT_DIR),
                env=env,
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                text=True,
                errors="replace",
                bufsize=1,
            )
            assert proc.stdout is not None
            try:
                while not stop_requested:
                    if deadline is not None and time.monotonic() >= deadline:
                        break
                    line = proc.stdout.readline()
                    if not line:
                        if proc.poll() is not None:
                            break
                        time.sleep(0.05)
                        continue
                    out_f.write(line)
                    out_f.flush()
                    line_count += 1
                    print(line, end="")
            finally:
                if proc.poll() is None:
                    proc.terminate()
                    try:
                        proc.wait(timeout=3)
                    except subprocess.TimeoutExpired:
                        proc.kill()
    finally:
        signal.signal(signal.SIGINT, prev_sigint)

    print(f"\n[ADB] Cattura terminata: {line_count} righe salvate in {args.output}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
