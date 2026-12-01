"""Helper condiviso per caricamento `.env` e configurazione ambiente Android SDK."""

from __future__ import annotations

import os
from pathlib import Path


ROOT_DIR = Path(__file__).resolve().parent.parent
TMP_DIR = ROOT_DIR / ".tmp"


def load_dotenv(env_path: Path | None = None) -> dict[str, str]:
    """Legge variabili KEY=VALUE da `.env` senza sovrascrivere `os.environ`."""
    target = env_path or (ROOT_DIR / ".env")
    loaded: dict[str, str] = {}
    if not target.exists():
        return loaded
    for raw_line in target.read_text(encoding="utf-8", errors="replace").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, val = line.split("=", 1)
        key = key.strip()
        val = val.strip().strip('"').strip("'")
        if key and key not in os.environ and val:
            loaded[key] = val
    return loaded


def build_android_env() -> dict[str, str]:
    """Restituisce `os.environ` arricchito da `.env` e `ANDROID_HOME`/`ANDROID_SDK_ROOT`."""
    env = os.environ.copy()
    env.update(load_dotenv())

    default_sdk = Path.home() / "Android" / "Sdk"
    if "ANDROID_HOME" not in env and "ANDROID_SDK_ROOT" not in env and default_sdk.exists():
        env["ANDROID_HOME"] = str(default_sdk)
        env["ANDROID_SDK_ROOT"] = str(default_sdk)
    elif "ANDROID_SDK_ROOT" in env and "ANDROID_HOME" not in env:
        env["ANDROID_HOME"] = env["ANDROID_SDK_ROOT"]
    elif "ANDROID_HOME" in env and "ANDROID_SDK_ROOT" not in env:
        env["ANDROID_SDK_ROOT"] = env["ANDROID_HOME"]

    return env
