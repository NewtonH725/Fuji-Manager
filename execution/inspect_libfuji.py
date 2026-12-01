#!/usr/bin/env python3
"""Ispezione deterministica di petabyt/libfuji (e libpict) per FujiManager.

Scansiona app/src/main/cpp/third_party/libfuji, classifica i sorgenti C/H
per il build Android NDK (arm64-v8a), estrae le firme C rilevanti per
PTP/IP (Wi-Fi) e USB PTP (Android), le callback app.h/libpict.h, tutti gli
UUID GATT BLE 128-bit e i codici proprieta'/opcode Fujifilm.

Salva i report intermedi rigenerabili in:
  - .tmp/libfuji_analysis.json
  - .tmp/libfuji_analysis.md
"""

from __future__ import annotations

import json
import os
import re
import subprocess
import sys
from datetime import datetime, timezone
from pathlib import Path
from typing import Any


ROOT_DIR = Path(__file__).resolve().parent.parent
LIBFUJI_DIR = ROOT_DIR / "app" / "src" / "main" / "cpp" / "third_party" / "libfuji"
TMP_DIR = ROOT_DIR / ".tmp"
OUT_MD = TMP_DIR / "libfuji_analysis.md"
OUT_JSON = TMP_DIR / "libfuji_analysis.json"

UUID_128_RE = re.compile(
    r"\b([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})\b"
)
UUID_32_HEX_RE = re.compile(r"\b([0-9a-fA-F]{32})\b")
DEFINE_UUID_RE = re.compile(
    r'^\s*#define\s+([A-Za-z0-9_]+)\s+"([0-9a-fA-F-]{36})"'
)

# File core previsti dai CMakeLists upstream per Android (escludendo libpak/CLI/desktop USB)
EXCLUDED_LIBFUJI_LIB_C = {
    "cli.c": "Programma CLI / test suite desktop",
    "jank.c": "Utility CLI / dump temporanee",
    "module.c": "Entry point modulo libpak (richiede <runtime.h>/<module.h>)",
    "bluetooth.c": "Driver BLE per libpak (richiede <runtime.h>/<bluetooth.h>; su Android si usa Android BluetoothGatt)",
    "discovery.c": "Discovery SSDP/UDP desktop non usata su Android (handover via BLE GATT + IP fisso 192.168.0.1)",
}

EXCLUDED_FP_C = {
    "cli.c": "Programma CLI test profili FP",
}

EXCLUDED_LIBPICT_C = {
    "cli.c": "Programma CLI ptp (richiede libpcap)",
    "dec.c": "Decoder pcap per CLI",
    "libusb.c": "Backend USB desktop libusb-1.0 (sostituito su Android da USB Host fd + USBDEVFS_BULK)",
    "libwpd.c": "Backend MTP/WPD Windows",
    "wpd.cpp": "Backend MTP/WPD Windows C++",
    "no_usb.c": "Stub disabilitazione USB (non usato: abilitiamo USB-C OTG)",
    "no_ip.c": "Stub disabilitazione TCP/IP (non usato: abilitiamo Wi-Fi PTP/IP)",
    "log.c": "Logger default stdout/abort (sostituito da logger Android __android_log_print in fujijni)",
    "nikon.c": "Operazioni vendor Nikon (non incluse in PICT_CORE di camlib/CMakeLists.txt)",
    "error.c": "File legacy non incluso in PICT_CORE di camlib/CMakeLists.txt",
    "canon.c": "Operazioni vendor Canon EOS inutilizzate da FujiManager",
    "liveview.c": "Streaming LiveView inutilizzato da FujiManager",
    "ml.c": "Estensioni Magic Lantern inutilizzate da FujiManager",
    "bind.c": "Binding JSON desktop inutilizzato da FujiManager",
    "generic.c": "Wrapper generici/EOS inutilizzati da FujiManager",
}


def run_git(repo_dir: Path, *args: str) -> str:
    try:
        res = subprocess.run(
            ["git", "-C", str(repo_dir), *args],
            capture_output=True,
            text=True,
            check=True,
        )
        return res.stdout.strip()
    except (subprocess.CalledProcessError, FileNotFoundError):
        return "unknown"


def read_text(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="replace")


def list_c_h_files(base_dir: Path, rel_subdir: str) -> tuple[list[str], list[str]]:
    target = base_dir / rel_subdir
    if not target.exists():
        return [], []
    c_files = sorted(
        p.relative_to(LIBFUJI_DIR).as_posix()
        for p in target.iterdir()
        if p.is_file() and p.suffix in {".c", ".cpp"}
    )
    h_files = sorted(
        p.relative_to(LIBFUJI_DIR).as_posix()
        for p in target.iterdir()
        if p.is_file() and p.suffix == ".h"
    )
    return c_files, h_files


def classify_sources() -> dict[str, Any]:
    lib_c, lib_h = list_c_h_files(LIBFUJI_DIR, "lib")
    fp_c, fp_h = list_c_h_files(LIBFUJI_DIR, "fp/src")
    pict_c, pict_h = list_c_h_files(LIBFUJI_DIR, "libpict/src")

    core_c: list[str] = []
    excluded: list[dict[str, str]] = []

    for rel in lib_c:
        name = Path(rel).name
        if name in EXCLUDED_LIBFUJI_LIB_C:
            excluded.append({"path": rel, "reason": EXCLUDED_LIBFUJI_LIB_C[name]})
        else:
            core_c.append(rel)

    for rel in fp_c:
        name = Path(rel).name
        if name in EXCLUDED_FP_C:
            excluded.append({"path": rel, "reason": EXCLUDED_FP_C[name]})
        else:
            core_c.append(rel)

    for rel in pict_c:
        name = Path(rel).name
        if name in EXCLUDED_LIBPICT_C:
            excluded.append({"path": rel, "reason": EXCLUDED_LIBPICT_C[name]})
        else:
            core_c.append(rel)

    include_dirs = [
        "third_party/libfuji/lib",
        "third_party/libfuji/fp/src",
        "third_party/libfuji/libpict/src",
    ]

    return {
        "include_dirs": include_dirs,
        "core_c_files": core_c,
        "excluded_files": excluded,
        "headers": {
            "lib": lib_h,
            "fp": fp_h,
            "libpict": pict_h,
        },
    }


def extract_c_declarations(header_path: Path) -> list[dict[str, Any]]:
    """Estrae dichiarazioni di funzioni C (singola o multi-riga fino a ';') da un header."""
    lines = read_text(header_path).splitlines()
    decls: list[dict[str, Any]] = []
    rel = header_path.relative_to(LIBFUJI_DIR).as_posix()

    i = 0
    pending_comments: list[str] = []
    in_block_comment = False

    while i < len(lines):
        raw = lines[i]
        stripped = raw.strip()

        if in_block_comment:
            if "*/" in stripped:
                in_block_comment = False
            i += 1
            continue

        if stripped.startswith("/*"):
            if "*/" not in stripped:
                in_block_comment = True
            i += 1
            continue

        if stripped.startswith("//"):
            comment_clean = stripped.lstrip("/").strip()
            if comment_clean.startswith("@brief") or comment_clean.startswith("@note"):
                pending_comments.append(comment_clean)
            elif comment_clean and not comment_clean.startswith("\\file"):
                pending_comments.append(comment_clean)
            i += 1
            continue

        if not stripped or stripped.startswith("#"):
            if not stripped:
                pending_comments = []
            i += 1
            continue

        # Ignora typedef / struct / enum blocks
        if re.match(r"^(typedef\s+)?(struct|enum|union)\b", stripped):
            if "{" in stripped and "}" not in stripped:
                depth = stripped.count("{") - stripped.count("}")
                i += 1
                while i < len(lines) and depth > 0:
                    depth += lines[i].count("{") - lines[i].count("}")
                    i += 1
                pending_comments = []
                continue
            pending_comments = []
            i += 1
            continue

        # Ignora inline static implementations nei header
        if "static" in stripped and "{" in stripped:
            depth = stripped.count("{") - stripped.count("}")
            i += 1
            while i < len(lines) and depth > 0:
                depth += lines[i].count("{") - lines[i].count("}")
                i += 1
            pending_comments = []
            continue

        # Rileva potenziale prototipo C con '('
        if "(" in stripped and not stripped.startswith("typedef") and "{" not in stripped:
            start_line = i + 1
            buf = [stripped]
            while ";" not in buf[-1] and "{" not in buf[-1] and i + 1 < len(lines):
                i += 1
                buf.append(lines[i].strip())
            full_stmt = re.sub(r"\s+", " ", " ".join(buf)).strip()
            if full_stmt.endswith(";") and "{" not in full_stmt and "(" in full_stmt:
                # Esclude puntatori a funzione struct fields o macro
                m = re.search(r"([A-Za-z_][A-Za-z0-9_]*)\s*\(", full_stmt.split("(")[0] + "(")
                if m:
                    fn_name = m.group(1)
                    decls.append(
                        {
                            "name": fn_name,
                            "signature": full_stmt,
                            "file": rel,
                            "line": start_line,
                            "doc": " ".join(pending_comments[-2:]),
                        }
                    )
            pending_comments = []
        else:
            pending_comments = []

        i += 1

    return decls


def categorize_symbols() -> dict[str, list[dict[str, Any]]]:
    headers_to_scan = [
        LIBFUJI_DIR / "lib" / "fuji.h",
        LIBFUJI_DIR / "lib" / "app.h",
        LIBFUJI_DIR / "libpict" / "src" / "libpict.h",
        LIBFUJI_DIR / "libpict" / "src" / "cl_backend.h",
        LIBFUJI_DIR / "libpict" / "src" / "cl_ops.h",
        LIBFUJI_DIR / "libpict" / "src" / "cl_data.h",
    ]

    all_decls: list[dict[str, Any]] = []
    for hp in headers_to_scan:
        if hp.exists():
            all_decls.extend(extract_c_declarations(hp))

    ptpip_wifi: list[dict[str, Any]] = []
    usb_ptp: list[dict[str, Any]] = []
    core_ptp_ops: list[dict[str, Any]] = []
    frontend_callbacks: list[dict[str, Any]] = []

    wifi_prefixes = ("ptpip_", "fuji_setup", "fuji_discover", "fuji_config_", "fuji_get_events")
    usb_prefixes = ("fujiusb_", "fujitether_", "ptpusb_", "ptp_device_", "ptp_cmd_", "ptp_read_int", "ptp_comm_")
    callback_names = {
        "app_send_cam_name",
        "app_update_storage_info",
        "plat_dbg",
        "app_print",
        "app_report_download_speed",
        "app_check_thread_cancel",
        "plat_update_object_info",
        "app_ptp_download_file",
        "app_queue_file_for_download",
        "ptp_verbose_log",
        "ptp_error_log",
        "ptp_panic",
        "fuji_discovery_check_cancel",
    }
    fuji_core_names = {
        "fuji_ptp_new",
        "fuji_reset_ptp",
        "fuji_get",
        "fuji_get_card",
        "fuji_to_oh",
        "fuji_from_oh",
        "fuji_get_thumb",
        "fuji_download_file",
        "fuji_download_file_ex",
        "ptp_fuji_get_object_handles",
        "fuji_switch_card",
        "fuji_register_device_info",
        "ptp_fuji_parse_init_struct",
        "ptp_report_error",
    }
    iso_ptp_interesting = {
        "ptp_new",
        "ptp_init",
        "ptp_reset",
        "ptp_close",
        "ptp_open_session",
        "ptp_close_session",
        "ptp_get_device_info",
        "ptp_get_storage_ids",
        "ptp_get_storage_info",
        "ptp_get_object_handles",
        "ptp_get_object_info",
        "ptp_get_thumb",
        "ptp_get_object",
        "ptp_get_partial_object",
        "ptp_get_prop_value",
        "ptp_set_prop_value",
        "ptp_set_prop_value16",
        "ptp_set_prop_value_data",
        "ptp_parse_prop_value",
        "ptp_send",
        "ptp_send_data",
        "ptp_get_payload",
        "ptp_get_payload_length",
        "ptp_get_return_code",
        "ptp_mutex_lock",
        "ptp_mutex_unlock",
        "ptp_mutex_unlock_thread",
    }

    for d in all_decls:
        name = d["name"]
        if name in callback_names or d["file"] == "lib/app.h":
            frontend_callbacks.append(d)
        elif name.startswith(wifi_prefixes):
            ptpip_wifi.append(d)
        elif name.startswith(usb_prefixes):
            usb_ptp.append(d)
        elif name in fuji_core_names or name in iso_ptp_interesting:
            core_ptp_ops.append(d)

    return {
        "ptpip_wifi": ptpip_wifi,
        "usb_ptp": usb_ptp,
        "core_ptp_ops": core_ptp_ops,
        "frontend_callbacks": frontend_callbacks,
    }


def extract_ble_uuids() -> dict[str, Any]:
    bt_file = LIBFUJI_DIR / "lib" / "bluetooth.c"
    defined: list[dict[str, Any]] = []
    compact_32: list[dict[str, Any]] = []
    other_matches: list[dict[str, Any]] = []

    if not bt_file.exists():
        return {"defined": defined, "compact_32": compact_32, "other": other_matches}

    lines = read_text(bt_file).splitlines()
    for idx, line in enumerate(lines, start=1):
        prev_comment = lines[idx - 2].strip() if idx >= 2 else ""
        m = DEFINE_UUID_RE.match(line)
        if m:
            defined.append(
                {
                    "macro": m.group(1),
                    "uuid": m.group(2).lower(),
                    "line": idx,
                    "context": prev_comment if prev_comment.startswith("//") else "",
                }
            )
            continue

        for um in UUID_128_RE.finditer(line):
            other_matches.append(
                {
                    "uuid": um.group(1).lower(),
                    "line": idx,
                    "snippet": line.strip(),
                }
            )
        for cm in UUID_32_HEX_RE.finditer(line):
            raw_hex = cm.group(1).lower()
            formatted = f"{raw_hex[0:8]}-{raw_hex[8:12]}-{raw_hex[12:16]}-{raw_hex[16:20]}-{raw_hex[20:32]}"
            compact_32.append(
                {
                    "uuid": formatted,
                    "raw_32": raw_hex,
                    "line": idx,
                    "snippet": line.strip(),
                }
            )

    # Cerca anche eventuali altri UUID 128-bit in lib/ e libpict/src/
    for scan_dir in [LIBFUJI_DIR / "lib", LIBFUJI_DIR / "libpict" / "src"]:
        if not scan_dir.exists():
            continue
        for p in sorted(scan_dir.iterdir()):
            if not p.is_file() or p.suffix not in {".c", ".h"} or p.name == "bluetooth.c":
                continue
            for idx, line in enumerate(read_text(p).splitlines(), start=1):
                for um in UUID_128_RE.finditer(line):
                    other_matches.append(
                        {
                            "uuid": um.group(1).lower(),
                            "file": p.relative_to(LIBFUJI_DIR).as_posix(),
                            "line": idx,
                            "snippet": line.strip(),
                        }
                    )

    return {
        "defined_in_bluetooth_c": defined,
        "compact_32_in_comments": compact_32,
        "other_occurrences": other_matches,
    }


def extract_fuji_constants() -> dict[str, Any]:
    fujiptp_h = LIBFUJI_DIR / "lib" / "fujiptp.h"
    if not fujiptp_h.exists():
        return {"properties": [], "opcodes": [], "client_states": [], "camera_states": [], "usb_modes": []}

    lines = read_text(fujiptp_h).splitlines()
    properties: list[dict[str, Any]] = []
    opcodes: list[dict[str, Any]] = []
    client_states: list[dict[str, Any]] = []
    camera_states: list[dict[str, Any]] = []
    usb_modes: list[dict[str, Any]] = []

    current_enum: str | None = None
    define_re = re.compile(r"^\s*#define\s+(PTP_DPC_FUJI_[A-Za-z0-9_]+)\s+(0x[0-9A-Fa-f]+)")
    enum_item_re = re.compile(r"^\s*([A-Za-z0-9_]+)\s*=\s*(0x[0-9A-Fa-f]+|\d+)\s*,?(.*)$")

    for idx, line in enumerate(lines, start=1):
        s = line.strip()
        if s.startswith("enum FujiDevicePropertyCode"):
            current_enum = "prop"
            continue
        if s.startswith("enum ClientStates"):
            current_enum = "client"
            continue
        if s.startswith("enum CameraStates"):
            current_enum = "camera"
            continue
        if s.startswith("enum FujiUSBModes"):
            current_enum = "usb"
            continue
        if s.startswith("enum FujiVendorOpcodes"):
            current_enum = "opcode"
            continue
        if current_enum and s.startswith("};"):
            current_enum = None
            continue

        dm = define_re.match(line)
        if dm:
            properties.append(
                {
                    "name": dm.group(1),
                    "value": dm.group(2).lower(),
                    "line": idx,
                    "note": "",
                }
            )
            continue

        if current_enum:
            em = enum_item_re.match(line)
            if em:
                entry = {
                    "name": em.group(1),
                    "value": em.group(2).lower(),
                    "line": idx,
                    "note": em.group(3).strip(),
                }
                if current_enum == "prop":
                    properties.append(entry)
                elif current_enum == "opcode":
                    opcodes.append(entry)
                elif current_enum == "client":
                    client_states.append(entry)
                elif current_enum == "camera":
                    camera_states.append(entry)
                elif current_enum == "usb":
                    usb_modes.append(entry)

    # Identifica i codici chiave richiesti da AGENTS.md e dall'analisi X-T5
    key_codes = {
        "0xdf00",
        "0xdf01",
        "0xdf21",
        "0xdf22",
        "0xdf23",
        "0xdf24",
        "0xdf25",
        "0xdf28",
        "0xd220",
        "0xd222",
        "0xd226",
        "0xd227",
        "0xd235",
        "0xd244",
        "0xd16e",
        "0xd604",
        "0xd620",
        "0xd621",
    }
    key_properties = [p for p in properties if p["value"] in key_codes]

    return {
        "key_properties": key_properties,
        "all_properties_count": len(properties),
        "opcodes": opcodes,
        "client_states": client_states,
        "camera_states": camera_states,
        "usb_modes": usb_modes,
    }


def extract_fuji_c_patterns() -> dict[str, Any]:
    """Estrae occorrenze chiave di D226, DF01, DF24, D227 e PTP_USB in lib/fuji.c e lib/fuji_usb.c."""
    hits: dict[str, list[str]] = {}
    targets = [
        LIBFUJI_DIR / "lib" / "fuji.c",
        LIBFUJI_DIR / "lib" / "fuji_usb.c",
        LIBFUJI_DIR / "lib" / "discovery.c",
    ]
    pattern = re.compile(r"(CompressSmall|EnableCorrectFileSize|DF01|DF24|D226|D227|D235|0x101B|FUJI_MAX_PARTIAL_OBJECT|FUJI_CMD_IP_PORT|set_extra_socket_settings|PTP_USB|PTP_IP_USB)")
    for tf in targets:
        if not tf.exists():
            continue
        rel = tf.relative_to(LIBFUJI_DIR).as_posix()
        matched_lines: list[str] = []
        for idx, line in enumerate(read_text(tf).splitlines(), start=1):
            if pattern.search(line):
                matched_lines.append(f"L{idx}: {line.strip()}")
        hits[rel] = matched_lines
    return hits


def render_markdown(data: dict[str, Any]) -> str:
    lines: list[str] = []
    meta = data["meta"]
    src = data["sources"]
    syms = data["symbols"]
    ble = data["ble_uuids"]
    consts = data["constants"]

    lines.append("# Analisi Deterministica `libfuji` & `libpict`")
    lines.append("")
    lines.append(f"- **Generato il (UTC):** `{meta['generated_at']}`")
    lines.append(f"- **Commit `libfuji`:** `{meta['libfuji_commit']}` (`{meta['libfuji_branch']}`)")
    lines.append(f"- **Commit `libpict` (`camlib`):** `{meta['libpict_commit']}`")
    lines.append("")

    lines.append("## 1. File `.c` / `.h` e Directory Include per `CMakeLists.txt` (Android `arm64-v8a`)")
    lines.append("")
    lines.append("### Directory Include (`target_include_directories`)")
    for inc in src["include_dirs"]:
        lines.append(f"- `{inc}`")
    lines.append("")

    lines.append(f"### File `.c` Core da Compilare ({len(src['core_c_files'])})")
    for cf in src["core_c_files"]:
        lines.append(f"- `{cf}`")
    lines.append("")

    lines.append(f"### File Esclusi dal Build Android ({len(src['excluded_files'])})")
    lines.append("| File | Motivazione |")
    lines.append("|---|---|")
    for ex in src["excluded_files"]:
        lines.append(f"| `{ex['path']}` | {ex['reason']} |")
    lines.append("")

    def add_sym_section(title: str, items: list[dict[str, Any]]) -> None:
        lines.append(f"### {title} ({len(items)})")
        lines.append("| Funzione | Posizione | Firma C |")
        lines.append("|---|---|---|")
        for it in items:
            sig = it["signature"].replace("|", "\\|")
            lines.append(f"| `{it['name']}` | `{it['file']}:{it['line']}` | `{sig}` |")
        lines.append("")

    lines.append("## 2. Simboli & Firme C Rilevanti")
    lines.append("")
    add_sym_section("PTP/IP (Wi-Fi) & Setup Sessione Fuji", syms["ptpip_wifi"])
    add_sym_section("USB PTP & Interfaccia Backend (`cl_backend.h`)", syms["usb_ptp"])
    add_sym_section("Operazioni Core PTP & Download/Thumbnail", syms["core_ptp_ops"])
    add_sym_section("Callback Frontend Obbligatorie (`app.h` & Logging)", syms["frontend_callbacks"])

    lines.append("## 3. UUID GATT BLE 128-bit Estratti da `libfuji`")
    lines.append("")
    lines.append(f"### `#define` in `lib/bluetooth.c` ({len(ble['defined_in_bluetooth_c'])})")
    lines.append("| Macro | UUID 128-bit | Riga | Contesto / Note nel Sorgente |")
    lines.append("|---|---|---|---|")
    for u in ble["defined_in_bluetooth_c"]:
        ctx = u["context"].replace("|", "\\|")
        lines.append(f"| `{u['macro']}` | `{u['uuid']}` | `L{u['line']}` | {ctx} |")
    lines.append("")

    if ble["compact_32_in_comments"]:
        lines.append("### UUID 32-hex nei Commenti di `lib/bluetooth.c`")
        lines.append("| UUID Normalizzato | Riga | Snippet |")
        lines.append("|---|---|---|")
        for c in ble["compact_32_in_comments"]:
            snip = c["snippet"].replace("|", "\\|")
            lines.append(f"| `{c['uuid']}` | `L{c['line']}` | `{snip}` |")
        lines.append("")

    lines.append("## 4. Proprietà Fujifilm & Vendor Opcode (`lib/fujiptp.h`)")
    lines.append("")
    lines.append(f"Totale proprietà `PTP_DPC_FUJI_*` censite: **{consts['all_properties_count']}**")
    lines.append("")
    lines.append("### Proprietà Chiave per Sessione, Stato, Resize 3M & USB")
    lines.append("| Nome | Codice | Riga | Note |")
    lines.append("|---|---|---|---|")
    for p in consts["key_properties"]:
        note = p["note"].replace("|", "\\|")
        lines.append(f"| `{p['name']}` | `{p['value']}` | `L{p['line']}` | {note} |")
    lines.append("")

    lines.append("### `enum ClientStates` (`0xDF01`)")
    lines.append("| Nome | Valore | Riga |")
    lines.append("|---|---|---|")
    for cs in consts["client_states"]:
        lines.append(f"| `{cs['name']}` | `{cs['value']}` | `L{cs['line']}` |")
    lines.append("")

    lines.append("### `enum CameraStates` (`0xDF00`)")
    lines.append("| Nome | Valore | Riga |")
    lines.append("|---|---|---|")
    for cs in consts["camera_states"]:
        lines.append(f"| `{cs['name']}` | `{cs['value']}` | `L{cs['line']}` |")
    lines.append("")

    lines.append("### `enum FujiUSBModes` (`0xD16E`)")
    lines.append("| Nome | Valore | Riga |")
    lines.append("|---|---|---|")
    for um in consts["usb_modes"]:
        lines.append(f"| `{um['name']}` | `{um['value']}` | `L{um['line']}` |")
    lines.append("")

    lines.append("### `enum FujiVendorOpcodes`")
    lines.append("| Nome | Opcode | Riga | Note |")
    lines.append("|---|---|---|---|")
    for op in consts["opcodes"]:
        note = op["note"].replace("|", "\\|")
        lines.append(f"| `{op['name']}` | `{op['value']}` | `L{op['line']}` | {note} |")
    lines.append("")

    lines.append("## 5. Riferimenti Critici nei Sorgenti (`fuji.c`, `fuji_usb.c`, `discovery.c`)")
    lines.append("")
    for rel, matched in data["patterns"].items():
        lines.append(f"### `{rel}` ({len(matched)} righe rilevanti)")
        lines.append("```c")
        lines.extend(matched[:60])
        lines.append("```")
        lines.append("")

    return "\n".join(lines)


def main() -> int:
    if not (LIBFUJI_DIR / "lib" / "fuji.h").exists():
        print(
            f"[ERRORE] Sorgenti libfuji non trovati in: {LIBFUJI_DIR}",
            file=sys.stderr,
        )
        return 1

    if not (LIBFUJI_DIR / "libpict" / "src" / "libpict.h").exists():
        print(
            "[ERRORE] Submodule interno libpict non inizializzato.\n"
            "Esegui:\n"
            "  git -C app/src/main/cpp/third_party/libfuji submodule init\n"
            "  git -C app/src/main/cpp/third_party/libfuji config submodule.\"lib/camlib\".url https://github.com/petabyt/camlib.git\n"
            "  git -C app/src/main/cpp/third_party/libfuji submodule update --init --recursive",
            file=sys.stderr,
        )
        return 2

    TMP_DIR.mkdir(parents=True, exist_ok=True)

    data: dict[str, Any] = {
        "meta": {
            "generated_at": datetime.now(timezone.utc).isoformat(),
            "libfuji_commit": run_git(LIBFUJI_DIR, "rev-parse", "HEAD"),
            "libfuji_branch": run_git(LIBFUJI_DIR, "rev-parse", "--abbrev-ref", "HEAD"),
            "libpict_commit": run_git(LIBFUJI_DIR / "libpict", "rev-parse", "HEAD"),
        },
        "sources": classify_sources(),
        "symbols": categorize_symbols(),
        "ble_uuids": extract_ble_uuids(),
        "constants": extract_fuji_constants(),
        "patterns": extract_fuji_c_patterns(),
    }

    OUT_JSON.write_text(json.dumps(data, indent=2), encoding="utf-8")
    OUT_MD.write_text(render_markdown(data), encoding="utf-8")

    print(f"OK: analisi completata")
    print(f"  - Core C files: {len(data['sources']['core_c_files'])}")
    print(f"  - Excluded files: {len(data['sources']['excluded_files'])}")
    print(f"  - BLE #define UUIDs: {len(data['ble_uuids']['defined_in_bluetooth_c'])}")
    print(f"  - Fuji DPC properties: {data['constants']['all_properties_count']}")
    print(f"  - Report Markdown: {OUT_MD.relative_to(ROOT_DIR)}")
    print(f"  - Report JSON: {OUT_JSON.relative_to(ROOT_DIR)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
