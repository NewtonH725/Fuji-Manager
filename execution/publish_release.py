#!/usr/bin/env python3
"""Script deterministico DOE per bump versione, build APK release firmata e pubblicazione su GitHub."""

from __future__ import annotations

import argparse
import os
import re
import shutil
import subprocess
import sys
from pathlib import Path


ROOT_DIR = Path(__file__).resolve().parent.parent
APP_GRADLE = ROOT_DIR / "app" / "build.gradle.kts"
TMP_DIR = ROOT_DIR / ".tmp"
RELEASE_APK = ROOT_DIR / "app" / "build" / "outputs" / "apk" / "release" / "app-release.apk"
UNSIGNED_APK = ROOT_DIR / "app" / "build" / "outputs" / "apk" / "release" / "app-release-unsigned.apk"

VERSION_CODE_RE = re.compile(r"(versionCode\s*=\s*)(\d+)")
VERSION_NAME_RE = re.compile(r'(versionName\s*=\s*")([^"]+)(")')
SEMVER_RE = re.compile(r"^\d+\.\d+\.\d+(?:-[0-9A-Za-z.-]+)?$")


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


def build_env() -> dict[str, str]:
    env = os.environ.copy()
    env.update(load_dotenv(ROOT_DIR / ".env"))
    default_sdk = Path.home() / "Android" / "Sdk"
    if "ANDROID_HOME" not in env and "ANDROID_SDK_ROOT" not in env and default_sdk.exists():
        env["ANDROID_HOME"] = str(default_sdk)
        env["ANDROID_SDK_ROOT"] = str(default_sdk)
    return env


def run_cmd(cmd: list[str], env: dict[str, str], check: bool = True) -> subprocess.CompletedProcess[str]:
    print(f"$ {' '.join(cmd)}")
    proc = subprocess.run(cmd, cwd=str(ROOT_DIR), env=env, text=True)
    if check and proc.returncode != 0:
        raise RuntimeError(f"Comando fallito (exit={proc.returncode}): {' '.join(cmd)}")
    return proc


def read_gradle_version(gradle_text: str) -> tuple[int, str]:
    code_m = VERSION_CODE_RE.search(gradle_text)
    name_m = VERSION_NAME_RE.search(gradle_text)
    if not code_m or not name_m:
        raise RuntimeError("Impossibile trovare versionCode / versionName in app/build.gradle.kts")
    return int(code_m.group(2)), name_m.group(2)


def update_gradle_version(target_version: str, env: dict[str, str]) -> bool:
    content = APP_GRADLE.read_text(encoding="utf-8")
    current_code, current_name = read_gradle_version(content)
    if current_name == target_version:
        print(f"[INFO] Versione già allineata in Gradle: {current_name} (versionCode={current_code})")
        return False

    new_code = current_code + 1
    updated = VERSION_CODE_RE.sub(rf"\g<1>{new_code}", content, count=1)
    updated = VERSION_NAME_RE.sub(rf'\g<1>{target_version}\g<3>', updated, count=1)
    APP_GRADLE.write_text(updated, encoding="utf-8")
    print(f"[INFO] Bump versione: {current_name} ({current_code}) -> {target_version} ({new_code})")

    run_cmd(["git", "add", str(APP_GRADLE.relative_to(ROOT_DIR))], env=env)
    run_cmd(["git", "commit", "-m", f"chore: bump version to v{target_version}"], env=env)
    return True


def main() -> int:
    parser = argparse.ArgumentParser(description="Build e pubblicazione GitHub Release FujiManager")
    parser.add_argument("--version", required=True, help="Versione release SemVer (es. 0.1.0 o v0.2.0)")
    parser.add_argument("--notes", default="", help="Note di rilascio testuali")
    parser.add_argument("--notes-file", type=Path, default=None, help="File Markdown con note di rilascio")
    parser.add_argument("--allow-dirty", action="store_true", help="Consente esecuzione con file locali non committati")
    parser.add_argument("--skip-push", action="store_true", help="Costruisce APK ma non effettua push/release")
    args = parser.parse_args()

    clean_version = args.version.strip().lstrip("vV")
    if not SEMVER_RE.match(clean_version):
        print(f"[ERRORE] Versione non valida: '{args.version}' (attesa X.Y.Z)", file=sys.stderr)
        return 1
    tag_name = f"v{clean_version}"

    env = build_env()

    if not args.allow_dirty and not args.skip_push:
        status_proc = subprocess.run(
            ["git", "status", "--porcelain"],
            cwd=str(ROOT_DIR),
            env=env,
            stdout=subprocess.PIPE,
            text=True,
            check=True,
        )
        dirty_lines = [line for line in status_proc.stdout.splitlines() if line.strip()]
        if dirty_lines:
            print("[ERRORE] Working tree non pulito. Committa prima o usa --allow-dirty:", file=sys.stderr)
            for line in dirty_lines[:20]:
                print(f"  {line}", file=sys.stderr)
            return 1

    try:
        update_gradle_version(clean_version, env=env)
        run_cmd(["./gradlew", "testDebugUnitTest", "assembleRelease", "--console=plain"], env=env)

        if not RELEASE_APK.is_file():
            if UNSIGNED_APK.is_file():
                raise RuntimeError(
                    "Gradle ha generato app-release-unsigned.apk invece di app-release.apk: "
                    "verifica le variabili SIGNING_* in .env"
                )
            raise RuntimeError(f"APK release non trovato in {RELEASE_APK}")

        TMP_DIR.mkdir(parents=True, exist_ok=True)
        staged_apk = TMP_DIR / f"FujiManager-{tag_name}.apk"
        shutil.copy2(RELEASE_APK, staged_apk)
        size_mb = staged_apk.stat().st_size / (1024 * 1024)
        print(f"[OK] APK release pronto: {staged_apk.relative_to(ROOT_DIR)} ({size_mb:.2f} MiB)")

        if args.skip_push:
            return 0

        # Push branch corrente
        run_cmd(["git", "push", "origin", "HEAD"], env=env)

        # Crea tag se non esiste localmente
        tag_check = subprocess.run(
            ["git", "rev-parse", "-q", "--verify", f"refs/tags/{tag_name}"],
            cwd=str(ROOT_DIR),
            env=env,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        if tag_check.returncode != 0:
            run_cmd(["git", "tag", "-a", tag_name, "-m", f"FujiManager {tag_name}"], env=env)

        run_cmd(["git", "push", "origin", tag_name], env=env)

        # Verifica se la release GitHub esiste già
        rel_check = subprocess.run(
            ["gh", "release", "view", tag_name],
            cwd=str(ROOT_DIR),
            env=env,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        if rel_check.returncode == 0:
            run_cmd(["gh", "release", "upload", tag_name, str(staged_apk), "--clobber"], env=env)
        else:
            cmd = ["gh", "release", "create", tag_name, str(staged_apk), "--title", f"FujiManager {tag_name}"]
            if args.notes_file is not None:
                cmd.extend(["--notes-file", str(args.notes_file)])
            elif args.notes.strip():
                cmd.extend(["--notes", args.notes.strip()])
            else:
                cmd.append("--generate-notes")
            run_cmd(cmd, env=env)

        print(f"[DONE] Release {tag_name} pubblicata con successo!")
        return 0
    except RuntimeError as exc:
        print(f"[ERRORE] {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
